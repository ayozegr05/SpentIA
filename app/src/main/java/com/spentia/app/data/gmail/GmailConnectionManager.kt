package com.spentia.app.data.gmail

import android.app.Activity
import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
 *  - `session_id`       durable session identity — a fresh random id
 *                       minted on every connect, cleared on every
 *                       disconnect/revoke/auth-required. Reconnecting
 *                       the SAME account produces a NEW id, so a stale
 *                       sync run can never be confused with the new
 *                       session (GMAIL-01b audit).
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

    init {
        // Heal pre-session-id sessions (created by GMAIL-01a): a live
        // connection without a durable session identity gets one now —
        // the sync engine's ownership checks always have a session to
        // compare against.
        if (connected && session == null) {
            prefs.edit()
                .putString(KEY_SESSION_ID, newSessionId())
                .apply()
        }
    }

    private val _state = MutableStateFlow(loadState())
    val state: StateFlow<GmailConnectionState> = _state.asStateFlow()

    override val account: String? get() = prefs.getString(KEY_ACCOUNT, null)

    /** Raw grant flag — GMAIL-01b worker gate (`connected` is the
     *  durable fact; `state` only mirrors it for the UI). */
    override val connected: Boolean
        get() = prefs.getBoolean(KEY_CONNECTED, false) && account != null

    /** [GmailConnectionSource] — durable identity of the current
     *  session. Changes on EVERY connect (even for the same account);
     *  null while disconnected. */
    override val session: String? get() = prefs.getString(KEY_SESSION_ID, null)

    /** Account chosen in the identity step and awaiting the consent
     *  PendingIntent's result. Memory only — a dead process simply
     *  loses an incomplete flow, never grants anything. */
    private var pendingAccount: String? = null

    /** Session id captured when the pending consent was launched. A
     *  late consent response is only honoured while the session is
     *  unchanged — a disconnect or a newer connection in between must
     *  never be overwritten by a stale answer. */
    private var pendingBaseline: String? = null

    /** Identity of the pending consent request, minted per launch and
     *  carried through the Android flow as the activity-result request
     *  code. A response is only consumed when its request id matches —
     *  a late answer to a superseded request is discarded WITHOUT
     *  touching the newer pending one. -1 = nothing pending. */
    private var pendingRequestId: Int = -1

    /** Drops any pending interactive consent — called whenever the
     *  session is disconnected, revoked or replaced, so a late
     *  response cannot resurrect or overwrite it. Caller holds the
     *  session lock. */
    private fun dropPendingConsentLocked() {
        pendingAccount = null
        pendingBaseline = null
        pendingRequestId = -1
    }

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

        // authorize() + persist under the session lock: this is the
        // grant-issuing point and it must be strictly ordered against
        // an in-flight revokeAccess — otherwise a stale revoke could
        // land AFTER the new grant and silently kill it.
        return GmailSessionLock.mutex.withLock {
            // Re-validated INSIDE the lock: the picker step is slow and
            // interactive — a revocation retry may have failed while we
            // waited, and its retained identity must never be
            // overwritten by this connect.
            if (prefs.getBoolean(KEY_REVOCATION_PENDING, false)) {
                return@withLock GmailConnectStep.Done(
                    GmailConnectResult.Failed("revocation_pending")
                )
            }
            val result = try {
                gateway.authorize(activity, email)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                // Classify through the same §5.2 taxonomy the token path
                // uses — an ApiException from Play Services is NOT a
                // generic "authorize_failed". The classified code then
                // flows through applyGrantResult so NEEDS_INTERACTION
                // lands on AUTH_REQUIRED exactly like every other path.
                GmailAuthorizeResult.Failed(
                    failureCode(gateway.classifyFailure(e))
                )
            }
            when (result) {
                is GmailAuthorizeResult.NeedsConsent -> {
                    when (val reservation = reserveConsentRequestLocked()) {
                        is ConsentReservation.Reserved -> {
                            pendingAccount = email
                            pendingBaseline = session
                            pendingRequestId = reservation.requestId
                            GmailConnectStep.LaunchConsent(
                                result.intentSender, reservation.requestId
                            )
                        }
                        // Band exhausted: failing safe beats risking a
                        // stale response being attributed to this new
                        // request — never reuse a code that may still
                        // receive late results.
                        ConsentReservation.Exhausted ->
                            return@withLock GmailConnectStep.Done(
                                connectFailureLocked(email, "consent_exhausted")
                            )
                        // The reservation could not be made durable —
                        // a launch must NOT happen: a zombie response
                        // could later arrive for a code the restarted
                        // process may reissue.
                        ConsentReservation.PersistFailed ->
                            return@withLock GmailConnectStep.Done(
                                connectFailureLocked(
                                    email, "consent_persist_failed"
                                )
                            )
                    }
                }
                else -> GmailConnectStep.Done(
                    applyGrantResultLocked(email, result)
                )
            }
        }
    }

    /** Handles the consent PendingIntent's result. [requestId] is the
     *  activity-result request code the response arrived with — it
     *  identifies WHICH launch is being answered. A response whose id
     *  does not match the pending request is a stale answer to a
     *  superseded flow: it is discarded WITHOUT consuming or modifying
     *  the newer pending request. Responses are consumed only on an
     *  exact match, and additionally verified against the session
     *  baseline captured at launch. consentResult() finalizes the
     *  grant — same lock discipline as authorize(). */
    suspend fun onConsentResult(activity: Activity, data: Intent?, requestId: Int) =
        GmailSessionLock.mutex.withLock {
            val email = pendingAccount
            val baseline = pendingBaseline
            if (email == null || requestId != pendingRequestId ||
                session != baseline
            ) {
                _state.value = loadState()
                return@withLock
            }
            // Exact match: this response answers the pending request —
            // consume it before finalizing the grant.
            pendingAccount = null
            pendingBaseline = null
            pendingRequestId = -1
            val result = try {
                gateway.consentResult(activity, data)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                GmailAuthorizeResult.Failed(
                    failureCode(gateway.classifyFailure(e))
                )
            }
            applyGrantResultLocked(email, result)
        }

    /** True when [requestCode] belongs to the Gmail consent band —
     *  lets the activity pre-filter before forwarding results here. */
    fun isConsentRequestCode(requestCode: Int): Boolean =
        requestCode in CONSENT_REQUEST_BASE until
            CONSENT_REQUEST_BASE + CONSENT_REQUEST_BAND

    /** Outcome of reserving a consent request identity. */
    private sealed interface ConsentReservation {
        data class Reserved(val requestId: Int) : ConsentReservation
        data object Exhausted : ConsentReservation
        data object PersistFailed : ConsentReservation
    }

    /** Reserves the next consent request identity. The sequence is
     *  PERSISTED and strictly monotonic — incremented before the
     *  launch, surviving process death. A code is never reused: a
     *  stale result for an old launch can arrive arbitrarily late
     *  (the framework redelivers activity results even after the
     *  process is recreated), and there is no way to guarantee it
     *  will not — so after the process restarts, a fresh request can
     *  never collide with a zombie response from before the death.
     *
     *  Durability is verified: `commit()` reports disk-write failures
     *  that `apply()` would silently drop. Even though a failed commit
     *  still updates the in-memory copy, the launch is REFUSED — the
     *  reservation is not durable and a restarted process could
     *  reissue the same code to a different request. The disk write
     *  runs on [Dispatchers.IO]: callers may be on the main thread.
     *  Caller holds the session lock. */
    private suspend fun reserveConsentRequestLocked(): ConsentReservation {
        val seq = prefs.getInt(KEY_CONSENT_REQUEST_SEQ, 0)
        if (seq >= CONSENT_REQUEST_BAND) return ConsentReservation.Exhausted
        val persisted = withContext(Dispatchers.IO) {
            consentSeqCommitter(prefs, seq + 1)
        }
        if (!persisted) return ConsentReservation.PersistFailed
        return ConsentReservation.Reserved(CONSENT_REQUEST_BASE + seq)
    }

    /** Durable-write seam for the consent sequence — production writes
     *  with `commit()`; tests substitute a failing writer to prove
     *  the no-launch path. Internal, never UI-facing. */
    internal var consentSeqCommitter: (android.content.SharedPreferences, Int) -> Boolean =
        { p, v -> p.edit().putInt(KEY_CONSENT_REQUEST_SEQ, v).commit() }

    /** Single failure path for every failed connect attempt. Rules:
     *  - a FAILED attempt for one account NEVER clobbers a valid
     *    connection already in place (incl. transient network errors
     *    and re-auth prompts for the new account);
     *  - "auth_required" lands on AUTH_REQUIRED so the UI shows the
     *    re-authorize action, not a dead-end ERROR;
     *  - anything else is a plain ERROR with the machine code. */
    /** [connectFailureLocked] acquiring the session lock itself. */
    private suspend fun connectFailure(
        email: String,
        code: String
    ): GmailConnectResult = GmailSessionLock.mutex.withLock {
        connectFailureLocked(email, code)
    }

    /** Single failure path for every failed connect attempt — session
     *  lock held by the caller. Rules:
     *  - a FAILED attempt for one account NEVER clobbers a valid
     *    connection already in place (incl. transient network errors
     *    and re-auth prompts for the new account);
     *  - "auth_required" lands on AUTH_REQUIRED so the UI shows the
     *    re-authorize action, not a dead-end ERROR;
     *  - anything else is a plain ERROR with the machine code. */
    private fun connectFailureLocked(
        email: String,
        code: String
    ): GmailConnectResult {
        when {
            prefs.getBoolean(KEY_CONNECTED, false) ->
                _state.value = loadState()
            code == "auth_required" -> markAuthRequiredLocked(email)
            else -> setError(code)
        }
        return GmailConnectResult.Failed(code)
    }

    /** [applyGrantResultLocked] acquiring the session lock itself. */
    private suspend fun applyGrantResult(
        email: String,
        result: GmailAuthorizeResult
    ): GmailConnectResult = GmailSessionLock.mutex.withLock {
        applyGrantResultLocked(email, result)
    }

    private fun applyGrantResultLocked(
        email: String,
        result: GmailAuthorizeResult
    ): GmailConnectResult {
        return when (result) {
            is GmailAuthorizeResult.Granted ->
                if (GmailGateway.GMAIL_SCOPE in result.scopes) {
                    persistConnectedLocked(email)
                    GmailConnectResult.Connected(email)
                } else {
                    connectFailureLocked(email, "scope_missing")
                }
            is GmailAuthorizeResult.NeedsConsent ->
                // Authorize said "needs consent" twice — treat as
                // failure, never loop the flow.
                connectFailureLocked(email, "consent_loop")
            GmailAuthorizeResult.Cancelled -> {
                _state.value = loadState()
                GmailConnectResult.Cancelled
            }
            is GmailAuthorizeResult.Failed ->
                connectFailureLocked(email, result.code)
        }
    }

    /** Session lock held by the caller — mints a NEW durable session
     *  identity so a reconnect (even of the same account) can never be
     *  mistaken for a previous run's session. */
    private fun persistConnectedLocked(email: String) {
        prefs.edit()
            .putString(KEY_ACCOUNT, email)
            .putString(KEY_SESSION_ID, newSessionId())
            .putBoolean(KEY_CONNECTED, true)
            .putBoolean(KEY_API_ERA, true)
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
    suspend fun disconnect(activity: Activity): GmailDisconnectOutcome =
        GmailSessionLock.mutex.withLock {
            val acc = account
            val sess = session
            if (acc == null) {
                // No retained identity: nothing to revoke remotely. A
                // stale pending flag without an account is dropped —
                // there is no grant left to retry.
                if (prefs.getBoolean(KEY_REVOCATION_PENDING, false)) {
                    prefs.edit().remove(KEY_REVOCATION_PENDING).apply()
                }
                _state.value = loadState()
                return@withLock GmailDisconnectOutcome.DONE
            }
            // The remote revoke runs INSIDE the session lock on purpose:
            // it must be strictly ordered against every grant-issuing
            // call (authorize/consentResult also hold this lock). A
            // revoke that lands AFTER a newer grant would silently kill
            // it — Google revokes by (account, scopes), not by grant —
            // so serialization is the only deterministic guarantee.
            //
            // Cancellation is NEVER swallowed: it propagates after the
            // local mutation. A cancelled revoke has an UNKNOWN outcome
            // — the grant may be dead or alive server-side — so it is
            // treated exactly like a failed one: the identity is
            // retained and `revocation_pending` set (a later retry of
            // an already-dead grant is harmless).
            var cancel: kotlinx.coroutines.CancellationException? = null
            val remoteOk = try {
                gateway.revokeAccess(activity, acc)
                true
            } catch (ce: kotlinx.coroutines.CancellationException) {
                cancel = ce
                false
            } catch (e: Exception) {
                false
            }
            // Session ownership is checked by the captured (account,
            // session) pair — never by email alone: disconnect →
            // reconnect of the SAME account mints a new session_id, so
            // a stale disconnect sees a different pair and must not
            // touch the new session. A null `sess` (AUTH_REQUIRED /
            // pending state) still matches when nothing newer was
            // persisted.
            val stillOwnsSession = account == acc && session == sess
            // This account's sync state is always cleaned up. But if a
            // NEW session was connected while this disconnect was
            // queued, its account/connected flags and its scheduled
            // work belong to it — a stale disconnect must not touch
            // them.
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
                edit.remove(KEY_CONNECTED)
                    .remove(KEY_SESSION_ID)
                    .remove(KEY_LAST_ERROR)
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
            // Any interactive consent still in flight belonged to the
            // session being torn down — its late answer must never
            // resurrect or replace what comes after.
            dropPendingConsentLocked()
            _state.value = GmailConnectionState(
                GmailStatus.DISCONNECTED, revocationPending = !remoteOk
            )
            cancel?.let { throw it }
            if (remoteOk) {
                GmailDisconnectOutcome.DONE
            } else {
                GmailDisconnectOutcome.REVOCATION_PENDING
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
        forAccount: String? = null,
        forSession: String? = null
    ): GmailTokenResult {
        val acc = account
            ?: return GmailTokenResult.Failure(GmailAuthFailure.NEEDS_INTERACTION)
        // Stale-session guard: a sync run holding a (account, session)
        // pair that was since replaced must neither authorize for nor
        // mark the new session — it just fails its own run. The session
        // check catches disconnect → reconnect of the SAME account.
        if (forAccount != null && acc != forAccount) {
            return GmailTokenResult.Failure(GmailAuthFailure.NEEDS_INTERACTION)
        }
        if (forSession != null && session != forSession) {
            return GmailTokenResult.Failure(GmailAuthFailure.NEEDS_INTERACTION)
        }
        // A caller without an explicit session (revalidate) owns the
        // CURRENT one — capture it so a switch mid-authorize is still
        // detected at reflection time.
        val ownerSession = forSession ?: session
        val r = try {
            gateway.authorize(context, acc)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // Cancellation is not an auth failure — it must propagate
            // so the worker/connect coroutine actually stops.
            throw ce
        } catch (e: Exception) {
            val kind = gateway.classifyFailure(e)
            reflectFor(acc, ownerSession, kind)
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
                reflectFor(acc, ownerSession, GmailAuthFailure.NEEDS_INTERACTION)
                GmailTokenResult.Failure(GmailAuthFailure.NEEDS_INTERACTION)
            }
            GmailAuthorizeResult.Cancelled ->
                GmailTokenResult.Failure(GmailAuthFailure.NEEDS_INTERACTION)
            is GmailAuthorizeResult.Failed ->
                GmailTokenResult.Failure(GmailAuthFailure.UNKNOWN)
        }
    }

    /** [GmailConnectionSource] — the sync engine's token entry point,
     *  scoped to the session that owns the run. */
    override suspend fun accessToken(
        forAccount: String,
        forSession: String
    ): GmailTokenResult = ensureToken(context, forAccount, forSession)

    /**
     * Reflects a failure into durable state ONLY if the captured
     * (account, session) pair still owns the session — check and write
     * under the session lock, so a session switch that landed while
     * the failing call was in flight can never be marked.
     */
    private suspend fun reflectFor(
        failedAccount: String,
        failedSession: String?,
        kind: GmailAuthFailure
    ) {
        GmailSessionLock.mutex.withLock {
            if (account != failedAccount || session != failedSession) {
                return@withLock
            }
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
     *  the reporting run's session still owns the connection. */
    override suspend fun reflectAuthFailure(
        kind: GmailAuthFailure,
        forAccount: String,
        forSession: String
    ) = reflectFor(forAccount, forSession, kind)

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

    /** Session lock held by the caller. */
    private fun markRevokedLocked() {
        // Revocation is durable: clear the grant locally so the worker
        // cannot retry, but keep the account + identities and decisions
        // intact — re-consent is always possible from Settings.
        account?.let { syncStore.clearAccount(GmailSyncStore.accountKey(it)) }
        syncScheduler.cancel()
        prefs.edit()
            .putBoolean(KEY_CONNECTED, false)
            .remove(KEY_SESSION_ID)
            .remove(KEY_HISTORY_CURSOR)
            .putString(KEY_LAST_ERROR, "revoked")
            .apply()
        _state.value = GmailConnectionState(
            GmailStatus.DISCONNECTED, errorCode = "revoked"
        )
    }

    /** Session lock held by the caller. */
    private fun markAuthRequiredLocked(email: String?) {
        // AUTH_REQUIRED must survive restarts: clear `connected` so a
        // rebuilt manager cannot read CONNECTED, persist the marker
        // plus WHICH account needs re-authorization — including the
        // account attempted during a failed connect, so a restart
        // still offers "Re-authorize" for the right identity. The
        // session id is dead with the grant that produced it.
        prefs.edit()
            .putBoolean(KEY_CONNECTED, false)
            .remove(KEY_SESSION_ID)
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
        private const val KEY_SESSION_ID = "session_id"
        private const val KEY_CONNECTED = "connected"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_REVOCATION_PENDING = "revocation_pending"
        private const val KEY_HISTORY_CURSOR = "history_cursor"
        private const val KEY_NOTIF_RESUME = "notif_resume" // §4.5.1, reserved
        /** §4.5.1 audit: durable proof the API channel was once
         *  active — minted at connect, NEVER cleared by disconnect,
         *  so the mandatory transition review survives even when no
         *  mail was ever processed (empty mail_identities). */
        const val KEY_API_ERA = "api_era"

        /** Request-code band reserved for Gmail consent launches. */
        private const val CONSENT_REQUEST_BASE = 0x5000
        private const val CONSENT_REQUEST_BAND = 0x1000

        /** Monotonic allocation sequence inside the band — persisted
         *  so process death can never reset it and recycle codes a
         *  zombie response may still carry. */
        private const val KEY_CONSENT_REQUEST_SEQ = "consent_request_seq"

        /** Opaque, unique per connect — never derived from the email,
         *  so reconnecting the same account yields a fresh identity. */
        private fun newSessionId(): String = java.util.UUID.randomUUID().toString()
    }
}
