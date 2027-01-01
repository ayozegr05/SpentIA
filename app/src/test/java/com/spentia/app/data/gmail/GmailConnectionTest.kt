package com.spentia.app.data.gmail

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import com.google.android.gms.auth.GoogleAuthException
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.auth.UserRecoverableAuthException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * GMAIL-01a regression tests: connection state machine, error
 * taxonomy and disconnect semantics.
 *
 * Fully synthetic — a fake gateway stands in for Google Play Services
 * so no real OAuth grant is exercised (none is possible without the
 * owner's Cloud project). What these tests assert is the LOCAL
 * contract: states, persistence, recovery and the disconnect's
 * data-preservation guarantees. The real interactive flow is covered
 * separately (manual validation, see PR).
 */
@RunWith(RobolectricTestRunner::class)
class GmailConnectionTest {

    private lateinit var context: Context
    private lateinit var activity: Activity
    private lateinit var gateway: FakeGateway
    private lateinit var manager: GmailConnectionManager

    /** Stand-in for Play Services; error classification delegates to
     *  the real mapper so the taxonomy itself is under test. */
    private class FakeGateway : GmailGateway {
        private val real = PlayServicesGmailGateway()

        override var configured = true
        var accountToPick: String? = "user@example.com"
        var pickError: Exception? = null
        var authorizeResult: GmailAuthorizeResult =
            GmailAuthorizeResult.Granted(
                setOf(GmailGateway.GMAIL_SCOPE), "tok"
            )
        var consentOutcome: GmailAuthorizeResult =
            GmailAuthorizeResult.Granted(setOf(GmailGateway.GMAIL_SCOPE))
        var authorizeError: Exception? = null
        var consentError: Exception? = null
        var revokeCalls = 0
        var revokeFails = false

        override suspend fun pickAccount(activity: Activity): String? =
            pickError?.let { throw it } ?: accountToPick

        override suspend fun authorize(
            context: Context,
            account: String
        ): GmailAuthorizeResult = authorizeError?.let { throw it }
            ?: authorizeResult

        override fun consentResult(
            activity: Activity,
            data: Intent?
        ): GmailAuthorizeResult = consentError?.let { throw it }
            ?: consentOutcome

        override suspend fun revokeAccess(activity: Activity, account: String) {
            revokeCalls++
            if (revokeFails) throw IOException("offline")
        }

        override suspend fun invalidateToken(context: Context, token: String) = Unit

        override fun classifyFailure(t: Throwable): GmailAuthFailure =
            real.classifyFailure(t)
    }

    private fun prefs() =
        context.getSharedPreferences("gmail_connection", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs().edit().clear().apply()
        context.getSharedPreferences("gmail_sync", Context.MODE_PRIVATE)
            .edit().clear().apply()
        activity = Robolectric.buildActivity(Activity::class.java).get()
        gateway = FakeGateway()
        manager = GmailConnectionManager(context, gateway, NoopScheduler)
    }

    /** Tests never touch WorkManager — scheduling is observable through
     *  [scheduled]/[cancelled] counters in the sync suite instead. */
    internal object NoopScheduler : GmailSyncScheduler {
        override fun schedule() = Unit
        override fun cancel() = Unit
    }

    private suspend fun connect(): GmailConnectResult =
        (manager.startConnect(activity) as GmailConnectStep.Done).result

    // ---------- Connect ----------

    @Test
    fun `initial state is disconnected`() = kotlinx.coroutines.runBlocking {
        assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
        assertNull(manager.state.value.account)
    }

    @Test
    fun `successful connect persists account and connected flag`() =
        kotlinx.coroutines.runBlocking {
            val r = connect()
            assertEquals(
                GmailConnectResult.Connected("user@example.com"), r
            )
            val s = manager.state.value
            assertEquals(GmailStatus.CONNECTED, s.status)
            assertEquals("user@example.com", s.account)
            assertEquals("user@example.com", prefs().getString("account", null))
            assertTrue(prefs().getBoolean("connected", false))
        }

    @Test
    fun `connected state survives process restart`() =
        kotlinx.coroutines.runBlocking {
            connect()
            val restarted = GmailConnectionManager(context, gateway, NoopScheduler)
            assertEquals(GmailStatus.CONNECTED, restarted.state.value.status)
            assertEquals("user@example.com", restarted.state.value.account)
        }

    @Test
    fun `account picker failure without connection reports error`() =
        kotlinx.coroutines.runBlocking {
            gateway.pickError =
                ApiException(Status(CommonStatusCodes.INTERNAL_ERROR))

            val r = connect()

            assertEquals(
                GmailConnectResult.Failed("pick_account_failed"), r
            )
            assertEquals(GmailStatus.ERROR, manager.state.value.status)
            assertEquals(
                "pick_account_failed", manager.state.value.errorCode
            )
        }

    @Test
    fun `account picker failure preserves valid connection`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.pickError =
                ApiException(Status(CommonStatusCodes.NETWORK_ERROR))

            val r = connect()

            assertEquals(
                GmailConnectResult.Failed("pick_account_failed"), r
            )
            val s = manager.state.value
            assertEquals(GmailStatus.CONNECTED, s.status)
            assertEquals("user@example.com", s.account)

            // Still connected after rebuilding the manager.
            val restarted = GmailConnectionManager(context, gateway, NoopScheduler)
            assertEquals(GmailStatus.CONNECTED, restarted.state.value.status)
            assertEquals("user@example.com", restarted.state.value.account)
        }

    @Test
    fun `cancelled account picker keeps disconnected`() =
        kotlinx.coroutines.runBlocking {
            gateway.accountToPick = null
            val r = connect()
            assertEquals(GmailConnectResult.Cancelled, r)
            assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
            assertNull(prefs().getString("account", null))
        }

    @Test
    fun `grant without gmail scope is never connected`() =
        kotlinx.coroutines.runBlocking {
            // A sign-in that skipped the scope must not mark CONNECTED.
            gateway.authorizeResult =
                GmailAuthorizeResult.Granted(setOf("openid"))
            val r = connect()
            assertEquals(GmailConnectResult.Failed("scope_missing"), r)
            assertEquals(GmailStatus.ERROR, manager.state.value.status)
            assertFalse(prefs().getBoolean("connected", false))
        }

    @Test
    fun `needs consent returns a launchable step then connects`() =
        kotlinx.coroutines.runBlocking {
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)

            val step = manager.startConnect(activity)
            assertTrue(step is GmailConnectStep.LaunchConsent)
            // Consent granted in the launched UI:
            manager.onConsentResult(activity, Intent())
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertEquals("user@example.com", manager.state.value.account)
        }

    @Test
    fun `cancelled consent keeps disconnected without persisting`() =
        kotlinx.coroutines.runBlocking {
            gateway.authorizeResult =
                GmailAuthorizeResult.NeedsConsent(null)
            gateway.consentOutcome = GmailAuthorizeResult.Cancelled

            manager.startConnect(activity)
            manager.onConsentResult(activity, Intent())

            assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
            assertFalse(prefs().getBoolean("connected", false))
        }

    @Test
    fun `consent without gmail scope is rejected`() =
        kotlinx.coroutines.runBlocking {
            gateway.authorizeResult =
                GmailAuthorizeResult.NeedsConsent(null)
            gateway.consentOutcome =
                GmailAuthorizeResult.Granted(setOf("openid"))

            manager.startConnect(activity)
            manager.onConsentResult(activity, Intent())

            assertEquals(GmailStatus.ERROR, manager.state.value.status)
            assertFalse(prefs().getBoolean("connected", false))
        }

    @Test
    fun `not configured gateway reports an error code`() =
        kotlinx.coroutines.runBlocking {
            gateway.configured = false
            val r = connect()
            assertEquals(GmailConnectResult.Failed("not_configured"), r)
            assertEquals(GmailStatus.ERROR, manager.state.value.status)
            assertEquals("not_configured", manager.state.value.errorCode)
        }

    // ---------- Disconnect ----------

    @Test
    fun `disconnect revokes remotely and clears connection keys`() =
        kotlinx.coroutines.runBlocking {
            connect()
            prefs().edit().putLong("history_cursor", 1234L).apply()

            val outcome = manager.disconnect(activity)

            assertEquals(GmailDisconnectOutcome.DONE, outcome)
            assertEquals(1, gateway.revokeCalls)
            assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
            assertNull(prefs().getString("account", null))
            assertFalse(prefs().getBoolean("connected", false))
            assertEquals(0L, prefs().getLong("history_cursor", 0L))
        }

    @Test
    fun `failed revocation still disconnects locally and flags pending`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.revokeFails = true

            val outcome = manager.disconnect(activity)

            assertEquals(GmailDisconnectOutcome.REVOCATION_PENDING, outcome)
            assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
            assertTrue(manager.state.value.revocationPending)
            assertFalse(prefs().getBoolean("connected", false))
        }

    @Test
    fun `pending revocation survives restart and retries`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.revokeFails = true
            manager.disconnect(activity)
            gateway.revokeFails = false

            // Restart keeps the pending marker AND the retained account.
            val restarted = GmailConnectionManager(context, gateway, NoopScheduler)
            assertTrue(restarted.state.value.revocationPending)
            assertEquals(
                GmailStatus.DISCONNECTED, restarted.state.value.status
            )
            assertEquals("user@example.com", restarted.state.value.account)

            // A later disconnect retries and clears everything.
            val outcome = restarted.disconnect(activity)
            assertEquals(GmailDisconnectOutcome.DONE, outcome)
            assertNull(prefs().getString("account", null))
            assertFalse(prefs().getBoolean("revocation_pending", false))
        }

    @Test
    fun `pending revocation blocks connecting a different account`() =
        kotlinx.coroutines.runBlocking {
            // Account A connected; its remote revocation fails.
            connect()
            gateway.revokeFails = true
            manager.disconnect(activity)
            assertTrue(manager.state.value.revocationPending)

            // Trying to connect account B must NOT overwrite A.
            gateway.accountToPick = "other@example.com"
            val step = manager.startConnect(activity)
            assertEquals(
                GmailConnectResult.Failed("revocation_pending"),
                (step as GmailConnectStep.Done).result
            )
            assertEquals("user@example.com", prefs().getString("account", null))
            assertTrue(prefs().getBoolean("revocation_pending", false))
            assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
        }

    @Test
    fun `explicit retry revokes the retained account`() =
        kotlinx.coroutines.runBlocking {
            // The full audited flow: A fails to revoke -> connecting B is
            // blocked -> explicit retry on A -> remote revoke succeeds.
            connect()
            gateway.revokeFails = true
            manager.disconnect(activity)
            gateway.accountToPick = "other@example.com"
            manager.startConnect(activity) // blocked
            assertEquals("user@example.com", prefs().getString("account", null))

            gateway.revokeFails = false
            val outcome = manager.retryRevocation(activity)

            assertEquals(GmailDisconnectOutcome.DONE, outcome)
            assertEquals(2, gateway.revokeCalls)
            assertNull(prefs().getString("account", null))
            assertFalse(prefs().getBoolean("revocation_pending", false))
            assertFalse(manager.state.value.revocationPending)
        }

    @Test
    fun `disconnect preserves unrelated user data`() =
        kotlinx.coroutines.runBlocking {
            connect()
            context.getSharedPreferences("spentia_settings", Context.MODE_PRIVATE)
                .edit().putStringSet("payment_packages", setOf("x.y.z")).apply()

            manager.disconnect(activity)

            assertEquals(
                setOf("x.y.z"),
                context.getSharedPreferences("spentia_settings", Context.MODE_PRIVATE)
                    .getStringSet("payment_packages", null)
            )
        }

    @Test
    fun `disconnect keeps the notification-resume standing consent`() =
        kotlinx.coroutines.runBlocking {
            connect()
            prefs().edit().putBoolean("notif_resume", true).apply()

            manager.disconnect(activity)

            assertTrue(prefs().getBoolean("notif_resume", false))
        }

    // ---------- Token taxonomy (§5.2) ----------

    @Test
    fun `recoverable auth error moves to auth required keeping account`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.authorizeResult =
                GmailAuthorizeResult.NeedsConsent(null)

            val r = manager.ensureToken(activity)

            assertEquals(
                GmailAuthFailure.NEEDS_INTERACTION,
                (r as GmailTokenResult.Failure).kind
            )
            val s = manager.state.value
            assertEquals(GmailStatus.AUTH_REQUIRED, s.status)
            assertEquals("user@example.com", s.account)
        }

    @Test
    fun `auth required survives restart`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.authorizeResult =
                GmailAuthorizeResult.NeedsConsent(null)
            manager.ensureToken(activity)

            val restarted = GmailConnectionManager(context, gateway, NoopScheduler)
            assertEquals(GmailStatus.AUTH_REQUIRED, restarted.state.value.status)
            assertEquals("user@example.com", restarted.state.value.account)
        }

    @Test
    fun `transient authorize failure keeps the connection`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.authorizeError = IOException("timeout")

            val r = manager.ensureToken(activity)

            assertEquals(
                GmailAuthFailure.TRANSIENT,
                (r as GmailTokenResult.Failure).kind
            )
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
        }

    // The tests below throw the same ApiException the real
    // AuthorizationClient produces; the fake only transports it — the
    // classification itself runs through the REAL
    // PlayServicesGmailGateway.classifyFailure inside the fake.

    @Test
    fun `api sign-in-required moves connected to auth required`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.authorizeError =
                ApiException(Status(CommonStatusCodes.SIGN_IN_REQUIRED))

            val r = manager.ensureToken(activity)

            assertEquals(
                GmailAuthFailure.NEEDS_INTERACTION,
                (r as GmailTokenResult.Failure).kind
            )
            // An authorization required must NOT keep showing CONNECTED.
            assertEquals(GmailStatus.AUTH_REQUIRED, manager.state.value.status)
            assertEquals("user@example.com", manager.state.value.account)
        }

    @Test
    fun `api resolution-required also moves to auth required`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.authorizeError =
                ApiException(Status(CommonStatusCodes.RESOLUTION_REQUIRED))

            manager.ensureToken(activity)

            assertEquals(GmailStatus.AUTH_REQUIRED, manager.state.value.status)
        }

    @Test
    fun `api network error does not disconnect the user`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.authorizeError =
                ApiException(Status(CommonStatusCodes.NETWORK_ERROR))

            val r = manager.ensureToken(activity)

            assertEquals(
                GmailAuthFailure.TRANSIENT,
                (r as GmailTokenResult.Failure).kind
            )
            // A network failure must never disconnect the account.
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertEquals("user@example.com", manager.state.value.account)
        }

    @Test
    fun `api sign-in-required during connect lands on auth required`() =
        kotlinx.coroutines.runBlocking {
            gateway.authorizeError =
                ApiException(Status(CommonStatusCodes.SIGN_IN_REQUIRED))

            val r = connect()

            assertEquals(GmailConnectResult.Failed("auth_required"), r)
            val s = manager.state.value
            // Re-auth action must be offered — not a dead-end ERROR.
            assertEquals(GmailStatus.AUTH_REQUIRED, s.status)
            assertEquals("user@example.com", s.account)
            assertEquals("auth_required", s.errorCode)
        }

    @Test
    fun `api sign-in-required after consent lands on auth required`() =
        kotlinx.coroutines.runBlocking {
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            gateway.consentError =
                ApiException(Status(CommonStatusCodes.SIGN_IN_REQUIRED))

            manager.startConnect(activity)
            manager.onConsentResult(activity, Intent())

            val s = manager.state.value
            assertEquals(GmailStatus.AUTH_REQUIRED, s.status)
            assertEquals("user@example.com", s.account)
            assertEquals("auth_required", s.errorCode)
            assertFalse(prefs().getBoolean("connected", false))
        }

    @Test
    fun `auth required from failed consent survives restart`() =
        kotlinx.coroutines.runBlocking {
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            gateway.consentError =
                ApiException(Status(CommonStatusCodes.SIGN_IN_REQUIRED))
            manager.startConnect(activity)
            manager.onConsentResult(activity, Intent())

            val restarted = GmailConnectionManager(context, gateway, NoopScheduler)
            val s = restarted.state.value
            assertEquals(GmailStatus.AUTH_REQUIRED, s.status)
            assertEquals("user@example.com", s.account)
        }

    @Test
    fun `failed connect for another account preserves valid connection`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.accountToPick = "other@example.com"
            gateway.authorizeError =
                ApiException(Status(CommonStatusCodes.SIGN_IN_REQUIRED))

            val r = connect()

            assertEquals(GmailConnectResult.Failed("auth_required"), r)
            val s = manager.state.value
            // The existing grant is untouched — still CONNECTED as A.
            assertEquals(GmailStatus.CONNECTED, s.status)
            assertEquals("user@example.com", s.account)
            assertEquals("user@example.com", prefs().getString("account", null))
            assertTrue(prefs().getBoolean("connected", false))
        }

    @Test
    fun `network error during connect preserves valid connection`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.accountToPick = "other@example.com"
            gateway.authorizeError =
                ApiException(Status(CommonStatusCodes.NETWORK_ERROR))

            val r = connect()

            assertEquals(GmailConnectResult.Failed("transient"), r)
            // A transient error must never disconnect a valid account.
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertEquals("user@example.com", manager.state.value.account)
        }

    @Test
    fun `revoked grant maps from invalid_grant`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.authorizeError = GoogleAuthException("invalid_grant")

            val r = manager.ensureToken(activity)

            assertEquals(
                GmailAuthFailure.REVOKED,
                (r as GmailTokenResult.Failure).kind
            )
        }

    @Test
    fun `revalidate without connection does nothing`() =
        kotlinx.coroutines.runBlocking {
            manager.revalidate(activity)
            assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
        }

    // ---------- Failure classifier ----------

    @Test
    fun `classifier maps the documented cases`() {
        val real = PlayServicesGmailGateway()
        assertEquals(
            GmailAuthFailure.TRANSIENT,
            real.classifyFailure(IOException("io"))
        )
        assertEquals(
            GmailAuthFailure.REVOKED,
            real.classifyFailure(GoogleAuthException("invalid_grant"))
        )
        assertEquals(
            GmailAuthFailure.NEEDS_INTERACTION,
            real.classifyFailure(UserRecoverableAuthException("consent", null))
        )
        assertEquals(
            GmailAuthFailure.TOKEN_EXPIRED,
            real.classifyFailure(GoogleAuthException("INVALID_TOKEN"))
        )
        assertEquals(
            GmailAuthFailure.UNKNOWN,
            real.classifyFailure(IllegalStateException("oops"))
        )
        // Real ApiException statuses (the exception AuthorizationClient
        // actually throws — verified against the AAR).
        assertEquals(
            GmailAuthFailure.NEEDS_INTERACTION,
            real.classifyFailure(
                ApiException(Status(CommonStatusCodes.SIGN_IN_REQUIRED))
            )
        )
        assertEquals(
            GmailAuthFailure.NEEDS_INTERACTION,
            real.classifyFailure(
                ApiException(Status(CommonStatusCodes.RESOLUTION_REQUIRED))
            )
        )
        assertEquals(
            GmailAuthFailure.TRANSIENT,
            real.classifyFailure(
                ApiException(Status(CommonStatusCodes.NETWORK_ERROR))
            )
        )
        assertEquals(
            GmailAuthFailure.TRANSIENT,
            real.classifyFailure(
                ApiException(Status(CommonStatusCodes.TIMEOUT))
            )
        )
        assertEquals(
            GmailAuthFailure.UNKNOWN,
            real.classifyFailure(
                ApiException(Status(CommonStatusCodes.ERROR))
            )
        )
    }
}
