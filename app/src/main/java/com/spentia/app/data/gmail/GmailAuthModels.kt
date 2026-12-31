package com.spentia.app.data.gmail

/**
 * GMAIL-01a: connection state machine for the Gmail API channel.
 *
 * Mirrors the design in GMAIL-01 (§3.1, §5.2): the app only stores an
 * account identifier and a consent flag — never tokens. Access tokens
 * live and renew inside Google Play Services.
 */

enum class GmailStatus {
    /** No Gmail identity stored. Notification capture is untouched. */
    DISCONNECTED,

    /** Account authorized with `gmail.readonly`; token ops work. */
    CONNECTED,

    /** A grant exists but Play Services demands interactive consent
     *  (revocation surfaced as a recoverable auth error). The user must
     *  re-authorize from Settings — no automatic retry loop. */
    AUTH_REQUIRED,

    /** Last operation failed with a non-transient code. */
    ERROR
}

data class GmailConnectionState(
    val status: GmailStatus,
    /** Opaque account identifier (the email the user picked). Never a
     *  token, never synced off-device. */
    val account: String? = null,
    /** Short machine code for the last failure — no messages, no
     *  payloads (GMAIL-01 §5.2 logging rule). */
    val errorCode: String? = null
) {
    companion object {
        val Disconnected = GmailConnectionState(GmailStatus.DISCONNECTED)
    }
}

/** Result of the interactive connect flow (sign-in + scope consent). */
sealed interface GmailConnectResult {
    data class Connected(val account: String) : GmailConnectResult
    data object Cancelled : GmailConnectResult
    data class Failed(val code: String) : GmailConnectResult
}

/**
 * OAuth failure taxonomy — the three documented classes (GMAIL-01
 * §5.2) plus the recoverable-interaction branch. Never collapsed:
 * a revoked grant must not retry, a transient network error must
 * never mark the account disconnected.
 */
enum class GmailAuthFailure {
    /** Cached access token rejected (401 / invalid_token): clear the
     *  Play Services cache and retry once — transparent to the user. */
    TOKEN_EXPIRED,

    /** Grant revoked (`invalid_grant`): go DISCONNECTED, interactive
     *  re-consent only. Zero retries. */
    REVOKED,

    /** IOException / 5xx / 429 style: keep state, let the caller
     *  apply its own backoff. Never a disconnect. */
    TRANSIENT,

    /** Play Services reports the grant needs interactive consent
     *  (e.g. scope revoked from myaccount.google.com). */
    NEEDS_INTERACTION,

    UNKNOWN
}

/** Result of a token probe — shared by Settings validation and the
 *  future sync worker (GMAIL-01b). The token itself is never stored. */
sealed interface GmailTokenResult {
    data class Ok(val token: String) : GmailTokenResult
    data class Failure(val kind: GmailAuthFailure) : GmailTokenResult
}
