package com.spentia.app.data.gmail

import android.app.Activity
import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock

/**
 * GMAIL-01a: owns the Gmail API connection lifecycle.
 *
 * Scope of this phase: authorization state only. No mailbox sync, no
 * WorkManager, no message reads — a successful authorization must not
 * start anything (GMAIL-01 §10) and never touches notification
 * capture or the `payment_packages` preference.
 *
 * Persisted keys (SharedPreferences `gmail_connection`):
 *  - `account`          the authorized account identifier (email)
 *  - `connected`        consent flag — true only after a verified
 *                       `gmail.readonly` grant
 *  - `last_error`       last machine error code (diagnostics); carries
 *                       the `auth_required`/`revoked` markers that let
 *                       AUTH_REQUIRED and revocation survive restarts
 *  - `revocation_pending`  a disconnect cleared local state but the
 *                       remote `revokeAccess` failed — retried on the
 *                       next disconnect, reported to the user
 *  - `history_cursor`   reserved for GMAIL-01b `historyId` — cleared on
 *                       disconnect, never read by 01a
 *  - `notif_resume`     reserved for §4.5.1: the user's explicit consent
 *                       to resume automatic Gmail-notification capture
 *                       after disconnect. Survives disconnect (it is a
 *                       standing decision, not a credential).
 *
 * Tokens are NEVER stored here — Play Services owns them.
 */
@Singleton
class GmailConnectionManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gateway: GmailGateway,
    private val syncScheduler: GmailSyncScheduler
) : GmailConnectionSource {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val syncStore = GmailSyncStore(context)

    private val _state = MutableStateFlow(loadState())
    val state: StateFlow<GmailConnectionState> = _state.asStateFlow()

    override val account: String? get() = prefs.getString(KEY_ACCOUNT, null)

    /** Raw grant flag — GMAIL-01b worker gate (`connected` is the
     *  durable fact; `state` only mirrors it for the UI). */
    override val connected: Boolean
        get() = prefs.getBoolean(KEY_CONNECTED, false) && account != null

    /** Account chosen in the identity step and awaiting the consent
     *  PendingIntent's result. Memory only — a dead process simply
     *  loses an incomplete flow, never grants anything. */
    private var pendingAccount: String? = null

    // ---------- Connect ----------

    /**
     * Runs identity + `gmail.readonly` authorization:
     * Credential Manager account picker → `AuthorizationClient.authorize()`.
     * Returns [GmailConnectStep.LaunchConsent] when a consent UI must
     * be shown, or a terminal [GmailConnectStep.Done]. CONNECTED is
     * only ever set after the `gmail.readonly` scope is verified in
     * the granted scopes — a sign-in without the scope is not a grant.
     */
    suspend fun startConnect(activity: Activity): GmailConnectStep {
        if (!gateway.configured) {
            setError("not_configured")
            return GmailConnectStep.Done(GmailConnectResult.Failed("not_configured"))
        }
        // A remote revocation still pending must not be overwritten:
        // `account` is retained precisely so it can be retried — letting
        // a connect persist a NEW account over it would orphan the
        // pending grant. Retry the revocation (or disconnect) first.
        if (prefs.getBoolean(KEY_REVOCATION_PENDING, false)) {
            return GmailConnectStep.Done(
                GmailConnectResult.Failed("revocation_pending")
            )
        }
        val email = try {
            gateway.pickAccount(activity)
        } catch (e: Exception) {
            // Same failure policy as the grant step: a picker failure
            // must not destroy a valid connection already in place.
            return GmailConnectStep.Done(
                connectFailure(account ?: "", "pick_account_failed")
            )
        } ?: return GmailConnectStep.Done(GmailConnectResult.Cancelled)

        val result = try {
            gateway.authorize(activity, email)
        } catch (e: Exception) {
            // Classify through the same §5.2 taxonomy the token path
            // uses — an ApiException from Play Services is NOT a generic
            // "authorize_failed". The classified code then flows through
            // applyGrantResult so NEEDS_INTERACTION lands on
            // AUTH_REQUIRED exactly like every other path.
            GmailAuthorizeResult.Failed(failureCode(gateway.classifyFailure(e)))
        }
        return when (result) {
            is GmailAuthorizeResult.NeedsConsent -> {
                pendingAccount = email
                GmailConnectStep.LaunchConsent(result.intentSender)
            }
            else -> GmailConnectStep.Done(applyGrantResult(email, result))
        }
    }

    /** Handles the consent PendingIntent's result using the account
     *  captured before it was launched. */
    suspend fun onConsentResult(activity: Activity, data: Intent?) {
        val email = pendingAccount
        pendingAccount = null
        if (email == null) {
            _state.value = loadState()
            return
        }
        val result = try {
            gateway.consentResult(activity, data)
        } catch (e: Exception) {
            GmailAuthorizeResult.Failed(failureCode(gateway.classifyFailure(e)))
        }
        applyGrantResult(email, result)
    }

    /** Single failure path for every failed connect attempt. Rules:
     *  - a FAILED attempt for one account NEVER clobbers a valid
     *    connection already in place (incl. transient network errors
     *    and re-auth prompts for the new account);
     *  - "auth_required" lands on AUTH_REQUIRED so the UI shows the
     *    re-authorize action, not a dead-end ERROR;
     *  - anything else is a plain ERROR with the machine code. */
    private suspend fun connectFailure(
        email: String,
        code: String
    ): GmailConnectResult {
        when {
            prefs.getBoolean(KEY_CONNECTED, false) ->
                _state.value = loadState()
            code == "auth_required" -> markAuthRequired(email)
            else -> setError(code)
        }
        return GmailConnectResult.Failed(code)
    }

    private suspend fun applyGrantResult(
        email: String,
        result: GmailAuthorizeResult
    ): GmailConnectResult {
        return when (result) {
            is GmailAuthorizeResult.Granted ->
                if (GmailGateway.GMAIL_SCOPE in result.scopes) {
                    persistConnected(email)
                    GmailConnectResult.Connected(email)
                } else {
                    connectFailure(email, "scope_missing")
                }
            is GmailAuthorizeResult.NeedsConsent ->
                // Authorize said "needs consent" twice — treat as
                // failure, never loop the flow.
                connectFailure(email, "consent_loop")
            GmailAuthorizeResult.Cancelled -> {
                _state.value = loadState()
                GmailConnectResult.Cancelled
            }
            is GmailAuthorizeResult.Failed -> connectFailure(email, result.code)
        }
    }

    private suspend fun persistConnected(email: String) =
        // Under the session lock so a stale sync run's owned write
        // (check + write) can never interleave with the session switch.
        GmailSessionLock.mutex.withLock {
            prefs.edit()
                .putString(KEY_ACCOUNT, email)
                .putBoolean(KEY_CONNECTED, true)
                .remove(KEY_LAST_ERROR)
                .apply()
            _state.value =
                GmailConnectionState(GmailStatus.CONNECTED, account = email)
            // GMAIL-01b: a verified grant starts the unique periodic
            // sync (KEEP — reconnecting never stacks workers).
            syncScheduler.schedule()
        }

    // ---------- Disconnect ----------

    /**
     * Revokes the OAuth grant remotely (real `revokeAccess`, not a
     * cache clear) and clears local connection state. Local state is
     * ALWAYS cleared — a failed revocation leaves `revocation_pending`
     * set and reports [GmailDisconnectOutcome.REVOCATION_PENDING] so
     * the UI can say the remote grant may still be alive. NEVER
     * deletes expenses, decisions, mail identities or notification
     * settings (GMAIL-01 §5.2).
     */
    suspend fun disconnect(activity: Activity): GmailDisconnectOutcome {
        val acc = account ?: run {
            // No retained identity: nothing to revoke remotely. A stale
            // pending flag without an account is dropped — there is no
            // grant left to retry. Under the session lock + loadState
            // so a concurrent connect can never be overwritten.
            return GmailSessionLock.mutex.withLock {
                if (account == null &&
                    prefs.getBoolean(KEY_REVOCATION_PENDING, false)
                ) {
                    prefs.edit().remove(KEY_REVOCATION_PENDING).apply()
                }
                _state.value = loadState()
                GmailDisconnectOutcome.DONE
            }
        }
        val remoteOk = runCatching {
            gateway.revokeAccess(activity, acc)
        }.isSuccess
        // The local mutation runs under the session lock, atomically
        // against any in-flight sync write for this account: an event
        // or cursor is either fully durable before the disconnect or
        // aborted — never written after it.
        return GmailSessionLock.mutex.withLock {
            // This account's sync state is always cleaned up. But if a
            // NEW session was connected while the remote revoke was in
            // flight, its account/connected flags and its scheduled
            // work belong to it — a stale disconnect must not touch
            // them.
            val stillOwnsSession = account == acc
            syncStore.clearAccount(GmailSyncStore.accountKey(acc))
            if (stillOwnsSession) {
                // A disconnect stops the periodic sync immediately — a
                // worker already running aborts at its next connection
                // check and can never advance this account's cursor.
                syncScheduler.cancel()
            }
            // When the remote revocation fails the account stays
            // persisted so a later disconnect can retry it — clearing
            // it would make the pending grant unrecoverable.
            val edit = prefs.edit().remove(KEY_HISTORY_CURSOR)
            if (stillOwnsSession) {
                edit.remove(KEY_CONNECTED).remove(KEY_LAST_ERROR)
                if (remoteOk) {
                    edit.remove(KEY_ACCOUNT).remove(KEY_REVOCATION_PENDING)
                } else {
                    edit.putString(KEY_ACCOUNT, acc)
                        .putBoolean(KEY_REVOCATION_PENDING, true)
                }
            } else {
                // Session moved on: the pending flag is a single
                // account-scoped marker — keeping it would block the
                // NEW account's connects, so it is dropped (same rule
                // as a pending flag without a retained identity).
                edit.remove(KEY_REVOCATION_PENDING)
            }
            edit.apply()
            _state.value = GmailConnectionState(
                GmailStatus.DISCONNECTED, revocationPending = !remoteOk
            )
            if (remoteOk) {
                GmailDisconnectOutcome.DONE
            } else {
                GmailDisconnectOutcome.REVOCATION_PENDING
            }
        }
    }

    /**
     * Explicit retry of a pending remote revocation (user action in
     * Settings). The retained `account` is what makes the retry
     * possible; success clears it together with `revocation_pending`.
     * No-op when nothing is pending.
     */
    suspend fun retryRevocation(activity: Activity): GmailDisconnectOutcome =
        disconnect(activity)

    // ---------- Token ops (validation + GMAIL-01b worker gate) ----------

    /**
     * Probes authorization for the stored account — `authorize()`
     * renews tokens transparently inside Play Services. Applies the
     * §5.2 taxonomy: needs-consent → AUTH_REQUIRED; classified failures
     * move state only when they are REVOKED.
     *
     * Takes any [Context]: the silent path needs no Activity, so the
     * sync worker calls this same entry point. The returned token is
     * the live access token — used in memory for the REST call and
     * never persisted.
     */
    suspend fun ensureToken(
        context: Context,
        forAccount: String? = null
    ): GmailTokenResult {
        val acc = account
            ?: return GmailTokenResult.Failure(GmailAuthFailure.NEEDS_INTERACTION)
        // Stale-session guard: a sync run holding an account that was
        // since replaced must neither authorize for nor mark the new
        // session — it just fails its own run.
        if (forAccount != null && acc != forAccount) {
            return GmailTokenResult.Failure(GmailAuthFailure.NEEDS_INTERACTION)
        }
        val r = try {
            gateway.authorize(context, acc)
        } catch (e: Exception) {
            val kind = gateway.classifyFailure(e)
            reflectFor(acc, kind)
            return GmailTokenResult.Failure(kind)
        }
        return when (r) {
            is GmailAuthorizeResult.Granted ->
                if (GmailGateway.GMAIL_SCOPE in r.scopes &&
                    !r.accessToken.isNullOrBlank()
                ) {
                    GmailTokenResult.Ok(r.accessToken)
                } else {
                    GmailTokenResult.Failure(GmailAuthFailure.UNKNOWN)
                }
            is GmailAuthorizeResult.NeedsConsent -> {
                reflectFor(acc, GmailAuthFailure.NEEDS_INTERACTION)
                GmailTokenResult.Failure(GmailAuthFailure.NEEDS_INTERACTION)
            }
            GmailAuthorizeResult.Cancelled ->
                GmailTokenResult.Failure(GmailAuthFailure.NEEDS_INTERACTION)
            is GmailAuthorizeResult.Failed ->
                GmailTokenResult.Failure(GmailAuthFailure.UNKNOWN)
        }
    }

    /** [GmailConnectionSource] — the sync engine's token entry point,
     *  scoped to the account that owns the run. */
    override suspend fun accessToken(forAccount: String): GmailTokenResult =
        ensureToken(context, forAccount)

    /**
     * Reflects a failure into durable state ONLY if [failedAccount]
     * still owns the session — check and write under the session
     * lock, so a session switch that landed while the failing call
     * was in flight can never be marked.
     */
    private suspend fun reflectFor(failedAccount: String, kind: GmailAuthFailure) {
        GmailSessionLock.mutex.withLock {
            if (account != failedAccount) return@withLock
            when (kind) {
                GmailAuthFailure.NEEDS_INTERACTION ->
                    markAuthRequiredLocked(failedAccount)
                GmailAuthFailure.REVOKED -> markRevokedLocked()
                else -> Unit
            }
        }
    }

    /** [GmailConnectionSource] — drops a rejected token from the Play
     *  Services cache (§5.2 TOKEN_EXPIRED → renew once). Best-effort:
     *  a failed invalidate just keeps the cache a little longer. */
    override suspend fun invalidateToken(token: String) {
        runCatching { gateway.invalidateToken(context, token) }
    }

    /** [GmailConnectionSource] — the sync engine reports terminal REST
     *  failures here: a revoked grant goes durable DISCONNECTED (zero
     *  retries, §5.2), a consent demand goes AUTH_REQUIRED — only if
     *  the reporting run's account still owns the session. */
    override suspend fun reflectAuthFailure(
        kind: GmailAuthFailure,
        forAccount: String
    ) = reflectFor(forAccount, kind)

    /**
     * Restart/panel-open recovery: re-checks a CONNECTED session
     * against Play Services. TRANSIENT leaves CONNECTED — a flaky
     * network must not disconnect the account.
     */
    suspend fun revalidate(context: Context) {
        if (_state.value.status != GmailStatus.CONNECTED) return
        when (val r = ensureToken(context)) {
            is GmailTokenResult.Ok -> _state.value = loadState()
            is GmailTokenResult.Failure -> Unit // state already moved
        }
    }

    private suspend fun markRevoked() =
        GmailSessionLock.mutex.withLock { markRevokedLocked() }

    /** [markRevoked] with the session lock already held. */
    private fun markRevokedLocked() {
        // Revocation is durable: clear the grant locally so the worker
        // cannot retry, but keep the account + identities and decisions
        // intact — re-consent is always possible from Settings.
        account?.let { syncStore.clearAccount(GmailSyncStore.accountKey(it)) }
        syncScheduler.cancel()
        prefs.edit()
            .putBoolean(KEY_CONNECTED, false)
            .remove(KEY_HISTORY_CURSOR)
            .putString(KEY_LAST_ERROR, "revoked")
            .apply()
        _state.value = GmailConnectionState(
            GmailStatus.DISCONNECTED, errorCode = "revoked"
        )
    }

    private suspend fun markAuthRequired(email: String? = account) =
        GmailSessionLock.mutex.withLock { markAuthRequiredLocked(email) }

    /** [markAuthRequired] with the session lock already held. */
    private fun markAuthRequiredLocked(email: String?) {
        // AUTH_REQUIRED must survive restarts: clear `connected` so a
        // rebuilt manager cannot read CONNECTED, persist the marker
        // plus WHICH account needs re-authorization — including the
        // account attempted during a failed connect, so a restart
        // still offers "Re-authorize" for the right identity.
        prefs.edit()
            .putBoolean(KEY_CONNECTED, false)
            .putString(KEY_LAST_ERROR, "auth_required")
            .putString(KEY_ACCOUNT, email)
            .apply()
        _state.value = GmailConnectionState(
            GmailStatus.AUTH_REQUIRED,
            account = email,
            errorCode = "auth_required"
        )
    }

    private fun failureCode(kind: GmailAuthFailure) = when (kind) {
        GmailAuthFailure.TOKEN_EXPIRED -> "token_expired"
        GmailAuthFailure.REVOKED -> "revoked"
        GmailAuthFailure.TRANSIENT -> "transient"
        GmailAuthFailure.NEEDS_INTERACTION -> "auth_required"
        GmailAuthFailure.UNKNOWN -> "unknown"
    }

    private fun setError(code: String) {
        prefs.edit().putString(KEY_LAST_ERROR, code).apply()
        _state.value = GmailConnectionState(
            GmailStatus.ERROR, account = account, errorCode = code
        )
    }

    private fun loadState(): GmailConnectionState {
        val acc = prefs.getString(KEY_ACCOUNT, null)
        val error = prefs.getString(KEY_LAST_ERROR, null)
        val connected = prefs.getBoolean(KEY_CONNECTED, false) && acc != null
        val revocationPending = prefs.getBoolean(KEY_REVOCATION_PENDING, false)
        // Persisted markers win over the raw `connected` flag so a
        // restart reconstructs exactly what the UI showed before.
        return when {
            error == "auth_required" && acc != null ->
                GmailConnectionState(GmailStatus.AUTH_REQUIRED, acc, error)
            connected -> GmailConnectionState(GmailStatus.CONNECTED, acc)
            error == "revoked" ->
                GmailConnectionState(GmailStatus.DISCONNECTED, errorCode = error)
            error != null -> GmailConnectionState(GmailStatus.ERROR, acc, error)
            else -> GmailConnectionState(
                GmailStatus.DISCONNECTED,
                account = if (revocationPending) acc else null,
                revocationPending = revocationPending
            )
        }
    }

    companion object {
        private const val PREFS = "gmail_connection"
        private const val KEY_ACCOUNT = "account"
        private const val KEY_CONNECTED = "connected"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_REVOCATION_PENDING = "revocation_pending"
        private const val KEY_HISTORY_CURSOR = "history_cursor"
        private const val KEY_NOTIF_RESUME = "notif_resume" // §4.5.1, reserved
    }
}
