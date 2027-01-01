package com.spentia.app.data.gmail

import android.accounts.Account
import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.gms.auth.GoogleAuthException
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.spentia.app.BuildConfig
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * GMAIL-01a: boundary over Google Play Services auth calls — the
 * officially recommended path:
 *
 *  - **Identity**: Credential Manager (`GetGoogleIdOption`) returns the
 *    account the user picked. It requires `GOOGLE_SERVER_CLIENT_ID`
 *    (a Web OAuth client in the same Personal project — see the PR for
 *    the exact Cloud Console steps); without it the flow reports
 *    `not_configured` instead of failing mysteriously.
 *  - **Authorization**: `AuthorizationClient.authorize()` requests the
 *    `gmail.readonly` scope for that account (`setAccount`) — the API
 *    Google recommends for Android authorization. `hasResolution()`
 *    yields a `PendingIntent` for the consent UI.
 *  - **Revocation**: `revokeAccess(RevokeAccessRequest)` actually
 *    revokes the grant server-side and clears cached tokens —
 *    `clearToken` alone never did that.
 *
 * Everything is behind this interface so `GmailConnectionManager` and
 * its state machine are unit-testable with a fake. No deprecated APIs
 * are used.
 */
interface GmailGateway {

    /** False when `GOOGLE_SERVER_CLIENT_ID` is not configured — the
     *  interactive flow cannot run honestly without it. */
    val configured: Boolean

    /** Credential Manager account picker. Returns the chosen account's
     *  email, or null when the user cancels. Throws on real failure. */
    suspend fun pickAccount(activity: Activity): String?

    /** `AuthorizationClient.authorize()` for `gmail.readonly` on
     *  [account]. Non-interactive when already granted — a plain
     *  [Context] is enough for the silent path, so the sync worker
     *  (no Activity) uses the same entry point. */
    suspend fun authorize(context: Context, account: String): GmailAuthorizeResult

    /** Maps the consent PendingIntent's result intent. */
    fun consentResult(activity: Activity, data: Intent?): GmailAuthorizeResult

    /** Real OAuth revocation — revokes the app's grants for [account]
     *  server-side and clears cached tokens. Throws on failure. */
    suspend fun revokeAccess(activity: Activity, account: String)

    /** Drops a rejected access token from the Play Services cache so
     *  the next `authorize()` mints a fresh one (GMAIL-01b: HTTP 401
     *  handling, §5.2 TOKEN_EXPIRED). Best-effort: throws on failure. */
    suspend fun invalidateToken(context: Context, token: String)

    /** The GMAIL-01 §5.2 taxonomy applied to a thrown exception. */
    fun classifyFailure(t: Throwable): GmailAuthFailure

    companion object {
        const val GMAIL_SCOPE = "https://www.googleapis.com/auth/gmail.readonly"
        const val ACCOUNT_TYPE = "com.google"
    }
}

class PlayServicesGmailGateway : GmailGateway {

    private val gmailScope = Scope(GmailGateway.GMAIL_SCOPE)

    override val configured: Boolean
        get() = BuildConfig.GOOGLE_SERVER_CLIENT_ID.isNotBlank()

    override suspend fun pickAccount(activity: Activity): String? {
        val option = GetGoogleIdOption.Builder()
            .setServerClientId(BuildConfig.GOOGLE_SERVER_CLIENT_ID)
            .setFilterByAuthorizedAccounts(false)
            .setAutoSelectEnabled(false)
            .build()
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(option)
            .build()
        return try {
            val response = CredentialManager.create(activity)
                .getCredential(activity, request)
            val credential = response.credential
            if (credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                GoogleIdTokenCredential.createFrom(credential.data).id
            } else {
                null
            }
        } catch (e: GetCredentialCancellationException) {
            null
        }
    }

    override suspend fun authorize(
        context: Context,
        account: String
    ): GmailAuthorizeResult = try {
        val request = AuthorizationRequest.Builder()
            .setRequestedScopes(listOf(gmailScope))
            .setAccount(Account(account, GmailGateway.ACCOUNT_TYPE))
            .build()
        val result = Identity.getAuthorizationClient(context)
            .authorize(request)
            .await()
        val pending = result.pendingIntent
        when {
            result.hasResolution() && pending != null ->
                GmailAuthorizeResult.NeedsConsent(pending.intentSender)
            !result.accessToken.isNullOrBlank() ->
                GmailAuthorizeResult.Granted(
                    result.grantedScopes.orEmpty().toSet(),
                    result.accessToken
                )
            else -> GmailAuthorizeResult.Failed("empty_result")
        }
    } catch (e: ApiException) {
        // Only a user cancel maps to a result; every other ApiException
        // propagates so the caller's classifyFailure() can apply the
        // §5.2 taxonomy (SIGN_IN_REQUIRED/RESOLUTION_REQUIRED ->
        // NEEDS_INTERACTION, NETWORK_ERROR -> TRANSIENT, ...). Folding
        // them into Failed() here would erase that classification.
        if (e.statusCode == CommonStatusCodes.CANCELED) {
            GmailAuthorizeResult.Cancelled
        } else {
            throw e
        }
    }

    override fun consentResult(
        activity: Activity,
        data: Intent?
    ): GmailAuthorizeResult = try {
        val result = Identity.getAuthorizationClient(activity)
            .getAuthorizationResultFromIntent(data)
        if (!result.accessToken.isNullOrBlank()) {
            GmailAuthorizeResult.Granted(
                result.grantedScopes.orEmpty().toSet()
            )
        } else {
            GmailAuthorizeResult.Failed("empty_result")
        }
    } catch (e: ApiException) {
        if (e.statusCode == CommonStatusCodes.CANCELED) {
            GmailAuthorizeResult.Cancelled
        } else {
            throw e
        }
    }

    override suspend fun revokeAccess(activity: Activity, account: String) {
        val request = RevokeAccessRequest.builder()
            .setAccount(Account(account, GmailGateway.ACCOUNT_TYPE))
            .setScopes(listOf(gmailScope))
            .build()
        Identity.getAuthorizationClient(activity).revokeAccess(request).await()
    }

    override suspend fun invalidateToken(context: Context, token: String) {
        withContext(Dispatchers.IO) {
            GoogleAuthUtil.clearToken(context, token)
        }
    }

    override fun classifyFailure(t: Throwable): GmailAuthFailure {
        val msg = (t.message ?: "").lowercase()
        return when {
            t is IOException -> GmailAuthFailure.TRANSIENT
            "invalid_grant" in msg -> GmailAuthFailure.REVOKED
            t is UserRecoverableAuthException -> GmailAuthFailure.NEEDS_INTERACTION
            t is ApiException -> when (t.statusCode) {
                CommonStatusCodes.NETWORK_ERROR,
                CommonStatusCodes.TIMEOUT,
                CommonStatusCodes.INTERRUPTED,
                CommonStatusCodes.INTERNAL_ERROR -> GmailAuthFailure.TRANSIENT
                CommonStatusCodes.RESOLUTION_REQUIRED,
                CommonStatusCodes.SIGN_IN_REQUIRED -> GmailAuthFailure.NEEDS_INTERACTION
                else -> GmailAuthFailure.UNKNOWN
            }
            t is GetCredentialException -> GmailAuthFailure.UNKNOWN
            t is GoogleAuthException -> when {
                "invalid_token" in msg || "invalid token" in msg ->
                    GmailAuthFailure.TOKEN_EXPIRED
                else -> GmailAuthFailure.UNKNOWN
            }
            else -> GmailAuthFailure.UNKNOWN
        }
    }
}
