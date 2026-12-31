package com.spentia.app.data.gmail

import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * GMAIL-01a: owns the Gmail API connection lifecycle.
 *
 * Scope of this phase: authorization state only. No mailbox sync, no
 * WorkManager, no message reads — a successful authorization must not
 * start anything (GMAIL-01 §10) and never touches notification
 * capture or the `payment_packages` preference.
 *
 * Persisted keys (SharedPreferences `gmail_connection`):
 *  - `account`         the authorized account identifier (email)
 *  - `connected`       consent flag — true only after a real grant
 *  - `last_error`      last machine error code (diagnostics)
 *  - `history_cursor`  reserved for GMAIL-01b `historyId` — cleared on
 *                      disconnect, never read by 01a
 *  - `notif_resume`    reserved for §4.5.1: the user's explicit consent
 *                      to resume automatic Gmail-notification capture
 *                      after disconnect. Survives disconnect (it is a
 *                      standing decision, not a credential).
 *
 * Tokens are NEVER stored here — Play Services owns them.
 */
@Singleton
class GmailConnectionManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gateway: GmailGateway
) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(loadState())
    val state: StateFlow<GmailConnectionState> = _state.asStateFlow()

    val account: String? get() = prefs.getString(KEY_ACCOUNT, null)

    // ---------- Connect ----------

    /** Intent for the interactive account picker + gmail.readonly
     *  consent. Launched from Settings only — incremental consent,
     *  never onboarding (GMAIL-01 §3.1). */
    fun newConnectIntent(): Intent = gateway.newConnectIntent(context)

    /** Handles the connect intent result: persists account+flag on a
     *  real grant, returns to DISCONNECTED on cancel, records an error
     *  code on failure. Never fabricates a connection. */
    fun onConnectResult(data: Intent?) {
        when (val result = gateway.resolveConnectIntent(data)) {
            is GmailConnectResult.Connected -> {
                prefs.edit()
                    .putString(KEY_ACCOUNT, result.account)
                    .putBoolean(KEY_CONNECTED, true)
                    .remove(KEY_LAST_ERROR)
                    .apply()
                _state.value = GmailConnectionState(
                    GmailStatus.CONNECTED, account = result.account
                )
            }
            GmailConnectResult.Cancelled -> {
                // Cancel is not an error: keep whatever state existed.
                _state.value = loadState()
            }
            is GmailConnectResult.Failed -> {
                prefs.edit().putString(KEY_LAST_ERROR, result.code).apply()
                _state.value = GmailConnectionState(
                    GmailStatus.ERROR,
                    account = account,
                    errorCode = result.code
                )
            }
        }
    }

    // ---------- Disconnect ----------

    /** Clears connection state and best-effort invalidates the cached
     *  token. NEVER deletes expenses, decisions, mail identities or
     *  notification settings — only this prefs file's connection keys
     *  (GMAIL-01 §5.2). */
    fun disconnect() {
        val acc = account
        if (acc != null) gateway.invalidateToken(context, acc)
        prefs.edit()
            .remove(KEY_ACCOUNT)
            .remove(KEY_CONNECTED)
            .remove(KEY_LAST_ERROR)
            .remove(KEY_HISTORY_CURSOR)
            .apply()
        _state.value = GmailConnectionState.Disconnected
    }

    // ---------- Token ops (validation today, worker gate in 01b) ----------

    /**
     * Probes an access token for the stored account, applying the
     * §5.2 recovery taxonomy:
     *  - TOKEN_EXPIRED      → invalidate cache, retry once transparently
     *  - REVOKED            → go DISCONNECTED (keeps data; interactive
     *                         re-consent is the only way back)
     *  - NEEDS_INTERACTION  → AUTH_REQUIRED (banner in Settings)
     *  - TRANSIENT          → state untouched — caller retries later
     * The returned token is handed to the caller and never stored.
     */
    fun ensureToken(): GmailTokenResult {
        val acc = account ?: return GmailTokenResult.Failure(
            GmailAuthFailure.NEEDS_INTERACTION
        )
        return try {
            GmailTokenResult.Ok(gateway.obtainToken(context, acc))
        } catch (e: Exception) {
            when (val kind = gateway.classifyFailure(e)) {
                GmailAuthFailure.TOKEN_EXPIRED -> retryOnceAfterExpiry(acc)
                GmailAuthFailure.REVOKED -> {
                    markRevoked()
                    GmailTokenResult.Failure(kind)
                }
                GmailAuthFailure.NEEDS_INTERACTION -> {
                    markAuthRequired()
                    GmailTokenResult.Failure(kind)
                }
                else -> GmailTokenResult.Failure(kind)
            }
        }
    }

    /**
     * Restart/panel-open recovery: re-checks a CONNECTED session
     * against Play Services. Transparent on success; REVOKED and
     * NEEDS_INTERACTION move the state; TRANSIENT leaves CONNECTED —
     * a flaky network must not disconnect the account.
     */
    fun revalidate() {
        if (_state.value.status != GmailStatus.CONNECTED) return
        when (val r = ensureToken()) {
            is GmailTokenResult.Ok -> _state.value = loadState()
            is GmailTokenResult.Failure -> when (r.kind) {
                GmailAuthFailure.REVOKED -> Unit // markRevoked ran
                GmailAuthFailure.NEEDS_INTERACTION -> Unit // markAuthRequired ran
                else -> Unit // TRANSIENT/UNKNOWN: keep CONNECTED
            }
        }
    }

    /** One transparent renewal after a rejected cached token:
     *  invalidate → single retry. If the retry also fails the failure
     *  is classified again (e.g. an invalid_grant hiding behind a
     *  stale cache) and the state moves accordingly. */
    private fun retryOnceAfterExpiry(account: String): GmailTokenResult {
        gateway.invalidateToken(context, account)
        return try {
            GmailTokenResult.Ok(gateway.obtainToken(context, account))
        } catch (e: Exception) {
            val kind = gateway.classifyFailure(e)
            when (kind) {
                GmailAuthFailure.REVOKED -> markRevoked()
                GmailAuthFailure.NEEDS_INTERACTION -> markAuthRequired()
                else -> Unit
            }
            GmailTokenResult.Failure(kind)
        }
    }

    private fun markRevoked() {
        // Revocation is durable: clear the grant locally so the worker
        // cannot retry, but keep mail identities and decisions intact.
        prefs.edit()
            .remove(KEY_CONNECTED)
            .remove(KEY_HISTORY_CURSOR)
            .putString(KEY_LAST_ERROR, "revoked")
            .apply()
        _state.value = GmailConnectionState(
            GmailStatus.DISCONNECTED, errorCode = "revoked"
        )
    }

    private fun markAuthRequired() {
        prefs.edit().putString(KEY_LAST_ERROR, "auth_required").apply()
        _state.value = GmailConnectionState(
            GmailStatus.AUTH_REQUIRED,
            account = account,
            errorCode = "auth_required"
        )
    }

    private fun loadState(): GmailConnectionState {
        val acc = prefs.getString(KEY_ACCOUNT, null)
        val connected = prefs.getBoolean(KEY_CONNECTED, false) && acc != null
        val error = prefs.getString(KEY_LAST_ERROR, null)
        return when {
            connected -> GmailConnectionState(GmailStatus.CONNECTED, acc)
            error == "auth_required" && acc != null ->
                GmailConnectionState(GmailStatus.AUTH_REQUIRED, acc, error)
            // A revoked grant reads as plain disconnected after a
            // restart — the neutral text, not an alarm (GMAIL-01 §5.2).
            error == "revoked" ->
                GmailConnectionState(GmailStatus.DISCONNECTED, errorCode = error)
            error != null -> GmailConnectionState(GmailStatus.ERROR, acc, error)
            else -> GmailConnectionState.Disconnected
        }
    }

    companion object {
        private const val PREFS = "gmail_connection"
        private const val KEY_ACCOUNT = "account"
        private const val KEY_CONNECTED = "connected"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_HISTORY_CURSOR = "history_cursor"
        private const val KEY_NOTIF_RESUME = "notif_resume" // §4.5.1, reserved
    }
}
