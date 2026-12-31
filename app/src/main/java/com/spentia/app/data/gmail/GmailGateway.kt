package com.spentia.app.data.gmail

import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.GoogleAuthException
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.auth.api.signin.GoogleSignInStatusCodes
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import java.io.IOException

/**
 * GMAIL-01a: boundary over Google Play Services auth calls.
 *
 * The gateway exists so `GmailConnectionManager` — and its state
 * machine — is unit-testable with a fake. The Play Services
 * implementation performs the real OAuth flow only; it never
 * fabricates a successful authorization.
 *
 * Identity + incremental scope consent use the GoogleSignIn flow:
 * `requestScopes(gmail.readonly)` produces a single interactive intent
 * that returns the account email AND the granted scope — no web
 * `serverClientId` required, which matches the Personal-mode Cloud
 * setup (Android OAuth client = package name + SHA-1, see GMAIL-01 §6).
 * Token lifecycle stays with `GoogleAuthUtil` (Play Services owns the
 * access token cache; the app never persists one).
 */
interface GmailGateway {

    /** Intent launching the interactive account picker + consent for
     *  `gmail.readonly`. Incremental: only ever built when the user
     *  taps Connect in Settings — never at onboarding. */
    fun newConnectIntent(context: Context): Intent

    /** Maps the connect intent's result to a neutral outcome. */
    fun resolveConnectIntent(data: Intent?): GmailConnectResult

    /** Blocking access-token fetch for `account`. Throws the raw
     *  Google exception — classification is [classifyFailure]'s job.
     *  Off the main thread only. */
    fun obtainToken(context: Context, account: String): String

    /** Best-effort invalidation of the cached token for `account`:
     *  fetch-then-clear so Play Services drops its cache entry. */
    fun invalidateToken(context: Context, account: String)

    /** The GMAIL-01 §5.2 taxonomy applied to a thrown exception. */
    fun classifyFailure(t: Throwable): GmailAuthFailure

    companion object {
        const val GMAIL_SCOPE = "https://www.googleapis.com/auth/gmail.readonly"
        const val TOKEN_SCOPE = "oauth2:$GMAIL_SCOPE"
    }
}

class PlayServicesGmailGateway : GmailGateway {

    private val gmailScope = Scope(GmailGateway.GMAIL_SCOPE)

    @Suppress("deprecation")
    override fun newConnectIntent(context: Context): Intent {
        val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(gmailScope)
            .build()
        return GoogleSignIn.getClient(context, options).signInIntent
    }

    @Suppress("deprecation")
    override fun resolveConnectIntent(data: Intent?): GmailConnectResult =
        try {
            val account = GoogleSignIn
                .getSignedInAccountFromIntent(data)
                .getResult(ApiException::class.java)
            val email = account?.email
            if (email.isNullOrBlank()) {
                GmailConnectResult.Failed("no_account")
            } else {
                GmailConnectResult.Connected(email)
            }
        } catch (e: ApiException) {
            when (e.statusCode) {
                GoogleSignInStatusCodes.SIGN_IN_CANCELLED -> GmailConnectResult.Cancelled
                else -> GmailConnectResult.Failed("sign_in_${e.statusCode}")
            }
        }

    @Suppress("deprecation")
    override fun obtainToken(context: Context, account: String): String =
        GoogleAuthUtil.getToken(context, account, GmailGateway.TOKEN_SCOPE)

    @Suppress("deprecation")
    override fun invalidateToken(context: Context, account: String) {
        try {
            val token = GoogleAuthUtil.getToken(context, account, GmailGateway.TOKEN_SCOPE)
            GoogleAuthUtil.clearToken(context, token)
        } catch (ignored: Exception) {
            // Best effort: the grant may already be gone. Local state is
            // cleared regardless — a dead token is no reason to keep it.
        }
    }

    override fun classifyFailure(t: Throwable): GmailAuthFailure {
        val msg = (t.message ?: "").lowercase()
        return when {
            t is IOException -> GmailAuthFailure.TRANSIENT
            t is UserRecoverableAuthException -> when {
                "invalid_grant" in msg -> GmailAuthFailure.REVOKED
                else -> GmailAuthFailure.NEEDS_INTERACTION
            }
            t is GoogleAuthException -> when {
                "invalid_grant" in msg || "401" in msg ||
                    "unauthenticated" in msg -> GmailAuthFailure.REVOKED
                "invalid_token" in msg || "invalid token" in msg ||
                    "badusername" in msg -> GmailAuthFailure.TOKEN_EXPIRED
                else -> GmailAuthFailure.UNKNOWN
            }
            else -> GmailAuthFailure.UNKNOWN
        }
    }
}
