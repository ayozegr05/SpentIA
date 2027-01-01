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
            manager.onConsentResult(
                activity, Intent(),
                (step as GmailConnectStep.LaunchConsent).requestId
            )
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertEquals("user@example.com", manager.state.value.account)
        }

    @Test
    fun `connect mints the durable api era flag and disconnect keeps it`() =
        kotlinx.coroutines.runBlocking {
            assertFalse(
                prefs().getBoolean(GmailConnectionManager.KEY_API_ERA, false)
            )
            connect()
            assertTrue(
                prefs().getBoolean(GmailConnectionManager.KEY_API_ERA, false)
            )
            manager.disconnect(activity)
            // The era fact is history — disconnect NEVER erases it:
            // transition review must survive even with zero mail rows.
            assertTrue(
                prefs().getBoolean(GmailConnectionManager.KEY_API_ERA, false)
            )
        }

    @Test
    fun `cancelled consent keeps disconnected without persisting`() =
        kotlinx.coroutines.runBlocking {
            gateway.authorizeResult =
                GmailAuthorizeResult.NeedsConsent(null)
            gateway.consentOutcome = GmailAuthorizeResult.Cancelled

            val consentStep = manager.startConnect(activity)
            manager.onConsentResult(
                activity, Intent(),
                (consentStep as GmailConnectStep.LaunchConsent).requestId
            )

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

            val consentStep = manager.startConnect(activity)
            manager.onConsentResult(
                activity, Intent(),
                (consentStep as GmailConnectStep.LaunchConsent).requestId
            )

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

            val consentStep = manager.startConnect(activity)
            manager.onConsentResult(
                activity, Intent(),
                (consentStep as GmailConnectStep.LaunchConsent).requestId
            )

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
            val consentStep = manager.startConnect(activity)
            manager.onConsentResult(
                activity, Intent(),
                (consentStep as GmailConnectStep.LaunchConsent).requestId
            )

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

    // ---------- OAuth consent request identity ----------

    /** Launches a consent flow and returns its request identity —
     *  mirroring what the UI reads from LaunchConsent before it
     *  launches the Android flow. */
    private suspend fun startConsent(): Int {
        val step = manager.startConnect(activity)
        assertTrue(step is GmailConnectStep.LaunchConsent)
        return (step as GmailConnectStep.LaunchConsent).requestId
    }

    /** Full audit script: consent A pending → disconnect → consent B
     *  pending. Returns the two request identities. */
    private suspend fun pendingBAfterDroppedA(
        accountA: String,
        accountB: String
    ): Pair<Int, Int> {
        connect()
        gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
        gateway.accountToPick = accountA
        val idA = startConsent()
        manager.disconnect(activity) // drops consent A, clears session
        gateway.accountToPick = accountB
        val idB = startConsent()
        assertTrue("each launch mints a distinct identity", idA != idB)
        return idA to idB
    }

    @Test
    fun `stale consent response never consumes newer request - different accounts`() =
        kotlinx.coroutines.runBlocking {
            val (idA, idB) = pendingBAfterDroppedA("a@example.com", "b@example.com")

            // The LATE answer for A arrives while B is pending:
            // discarded without consuming or modifying B.
            manager.onConsentResult(activity, Intent(), idA)
            assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
            assertTrue(!manager.connected)

            // B's request is intact — its own response still finalizes.
            manager.onConsentResult(activity, Intent(), idB)
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertEquals("b@example.com", manager.state.value.account)
        }

    @Test
    fun `stale consent response never consumes newer request - same account`() =
        kotlinx.coroutines.runBlocking {
            val (idA, idB) = pendingBAfterDroppedA(
                "user@example.com", "user@example.com"
            )
            val sessBeforeB = manager.session

            manager.onConsentResult(activity, Intent(), idA)
            assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
            assertEquals(sessBeforeB, manager.session) // nothing minted

            manager.onConsentResult(activity, Intent(), idB)
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
        }

    @Test
    fun `newer response first finalizes then stale response is inert`() =
        kotlinx.coroutines.runBlocking {
            val (idA, idB) = pendingBAfterDroppedA("a@example.com", "b@example.com")

            // Reverse order: B's own answer arrives first — finalizes.
            manager.onConsentResult(activity, Intent(), idB)
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            val sessB = manager.session

            // A's late answer afterwards: no pending request matches —
            // the established session must remain bit-for-bit intact.
            manager.onConsentResult(activity, Intent(), idA)
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertEquals("b@example.com", manager.state.value.account)
            assertEquals(sessB, manager.session)
        }

    @Test
    fun `consent response resolves through a recreated activity`() =
        kotlinx.coroutines.runBlocking {
            // Activity recreation: the manager is process-scoped, the
            // request identity round-trips through the framework — a
            // response delivered by the NEW activity instance still
            // resolves against the original launch.
            connect()
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            gateway.accountToPick = "b@example.com"
            val idB = startConsent()
            val recreated = Robolectric.buildActivity(Activity::class.java).get()

            manager.onConsentResult(recreated, Intent(), idB)

            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertEquals("b@example.com", manager.state.value.account)
        }

    @Test
    fun `process death never recycles a consent request code`() =
        kotlinx.coroutines.runBlocking {
            // Consent A launched before the process dies.
            connect()
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            val idA = startConsent()

            // PROCESS DEATH: every in-memory consent field is lost —
            // simulated by a fresh manager on the same persisted prefs.
            val reborn = GmailConnectionManager(context, gateway, NoopScheduler)

            // A new connect after the restart must NOT reuse A's code:
            // a zombie result for it can still arrive (the framework
            // redelivers activity results across process death).
            val stepB = reborn.startConnect(activity)
            assertTrue(stepB is GmailConnectStep.LaunchConsent)
            val idB = (stepB as GmailConnectStep.LaunchConsent).requestId
            assertTrue(
                "post-death request must differ from the zombie one",
                idA != idB
            )

            // The zombie response for A: discarded without consuming B
            // and without touching the live session bit-for-bit.
            val sessLive = reborn.session
            reborn.onConsentResult(activity, Intent(), idA)
            assertEquals(GmailStatus.CONNECTED, reborn.state.value.status)
            assertEquals(sessLive, reborn.session)
            // B's own response still finalizes normally.
            reborn.onConsentResult(activity, Intent(), idB)
            assertEquals(GmailStatus.CONNECTED, reborn.state.value.status)
        }

    @Test
    fun `consent request codes are monotonic across launches`() =
        kotlinx.coroutines.runBlocking {
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            val first = startConsent()
            manager.disconnect(activity)
            val second = startConsent()
            manager.disconnect(activity)
            val third = startConsent()
            assertTrue(first < second && second < third)
        }

    @Test
    fun `exhausted consent band fails safe without reusing codes`() =
        kotlinx.coroutines.runBlocking {
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            // Simulate a band fully consumed over the app's lifetime.
            prefs().edit().putInt("consent_request_seq", 0x1000).apply()

            val step = manager.startConnect(activity)

            // Safe terminal failure — never a reuse of an old code.
            assertTrue(step is GmailConnectStep.Done)
            assertEquals(
                GmailConnectResult.Failed("consent_exhausted"),
                (step as GmailConnectStep.Done).result
            )
            assertEquals(
                GmailStatus.ERROR, manager.state.value.status
            )
            assertEquals(
                "consent_exhausted", manager.state.value.errorCode
            )
            assertTrue(!manager.connected)
        }

    @Test
    fun `exhausted consent band preserves a valid connection`() =
        kotlinx.coroutines.runBlocking {
            connect()
            val sess = manager.session
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            prefs().edit().putInt("consent_request_seq", 0x1000).apply()

            val step = manager.startConnect(activity)

            assertEquals(
                GmailConnectStep.Done(
                    GmailConnectResult.Failed("consent_exhausted")
                ), step
            )
            // Same failure policy as every other connect failure: the
            // valid connection already in place is never clobbered.
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertEquals(sess, manager.session)
        }

    @Test
    fun `consent persistence failure produces zero launches and preserves the session`() =
        kotlinx.coroutines.runBlocking {
            connect()
            val sess = manager.session
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            // Disk write fails — commit() reports it, apply() would not.
            manager.consentSeqCommitter = { _, _ -> false }

            val step = manager.startConnect(activity)

            // Zero launches: the step is terminal, never a consent UI.
            assertTrue(step is GmailConnectStep.Done)
            assertEquals(
                GmailConnectResult.Failed("consent_persist_failed"),
                (step as GmailConnectStep.Done).result
            )
            // The valid connection is preserved bit-for-bit.
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertEquals(sess, manager.session)
            assertTrue(manager.connected)
        }

    @Test
    fun `consent persistence failure without connection reports honest error`() =
        kotlinx.coroutines.runBlocking {
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            manager.consentSeqCommitter = { _, _ -> false }

            val step = manager.startConnect(activity)

            assertEquals(
                GmailConnectStep.Done(
                    GmailConnectResult.Failed("consent_persist_failed")
                ), step
            )
            assertEquals(GmailStatus.ERROR, manager.state.value.status)
            assertEquals(
                "consent_persist_failed", manager.state.value.errorCode
            )
            assertTrue(!manager.connected)
        }

    @Test
    fun `consent launch still works when persistence succeeds`() =
        kotlinx.coroutines.runBlocking {
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            var written = -1
            manager.consentSeqCommitter = { p, v ->
                written = v
                p.edit().putInt("consent_request_seq", v).commit()
            }

            val step = manager.startConnect(activity)

            assertTrue(step is GmailConnectStep.LaunchConsent)
            assertTrue(written > 0) // durable reservation happened first
        }

    @Test
    fun `foreign request code never touches a pending consent`() =
        kotlinx.coroutines.runBlocking {
            connect()
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            val idB = startConsent()

            // A response carrying a request code that was never minted
            // (or belongs to another launcher entirely) is inert: the
            // live session is untouched and the pending consent is
            // not consumed.
            val sessBefore = manager.session
            manager.onConsentResult(activity, Intent(), 7)
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertEquals(sessBefore, manager.session)

            manager.onConsentResult(activity, Intent(), idB)
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
        }
}
