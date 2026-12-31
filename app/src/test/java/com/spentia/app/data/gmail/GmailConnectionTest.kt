package com.spentia.app.data.gmail

import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.GoogleAuthException
import com.google.android.gms.auth.UserRecoverableAuthException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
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
    private lateinit var gateway: FakeGateway
    private lateinit var manager: GmailConnectionManager

    /** Stand-in for Play Services; error classification delegates to
     *  the real mapper so the taxonomy itself is under test. */
    private class FakeGateway : GmailGateway {
        private val real = PlayServicesGmailGateway()

        var connectOutcome: GmailConnectResult =
            GmailConnectResult.Connected("user@example.com")
        var tokenCalls = 0
        var tokenBehavior: () -> String = { "token-1" }
        var invalidateCalls = 0

        override fun newConnectIntent(context: Context): Intent = Intent()

        override fun resolveConnectIntent(data: Intent?): GmailConnectResult =
            connectOutcome

        override fun obtainToken(context: Context, account: String): String {
            tokenCalls++
            return tokenBehavior()
        }

        override fun invalidateToken(context: Context, account: String) {
            invalidateCalls++
        }

        override fun classifyFailure(t: Throwable): GmailAuthFailure =
            real.classifyFailure(t)
    }

    private fun prefs() =
        context.getSharedPreferences("gmail_connection", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs().edit().clear().apply()
        gateway = FakeGateway()
        manager = GmailConnectionManager(context, gateway)
    }

    // ---------- Connect ----------

    @Test
    fun `initial state is disconnected`() {
        assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
        assertNull(manager.state.value.account)
    }

    @Test
    fun `successful connect persists account and connected flag`() {
        manager.onConnectResult(Intent())

        val s = manager.state.value
        assertEquals(GmailStatus.CONNECTED, s.status)
        assertEquals("user@example.com", s.account)
        assertEquals("user@example.com", prefs().getString("account", null))
        assertTrue(prefs().getBoolean("connected", false))
    }

    @Test
    fun `connected state survives process restart`() {
        manager.onConnectResult(Intent())

        // New instance over the same prefs = app restart.
        val restarted = GmailConnectionManager(context, gateway)
        assertEquals(GmailStatus.CONNECTED, restarted.state.value.status)
        assertEquals("user@example.com", restarted.state.value.account)
    }

    @Test
    fun `cancelled consent keeps previous state and stores nothing`() {
        gateway.connectOutcome = GmailConnectResult.Cancelled
        manager.onConnectResult(Intent())

        assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
        assertNull(prefs().getString("account", null))
        assertTrue(!prefs().getBoolean("connected", false))
    }

    @Test
    fun `failed connect records an error code and no grant`() {
        gateway.connectOutcome = GmailConnectResult.Failed("sign_in_12500")
        manager.onConnectResult(Intent())

        val s = manager.state.value
        assertEquals(GmailStatus.ERROR, s.status)
        assertEquals("sign_in_12500", s.errorCode)
        assertTrue(!prefs().getBoolean("connected", false))
    }

    // ---------- Disconnect ----------

    @Test
    fun `disconnect clears connection keys and invalidates the token`() {
        manager.onConnectResult(Intent())
        prefs().edit().putLong("history_cursor", 1234L).apply()

        manager.disconnect()

        assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
        assertNull(prefs().getString("account", null))
        assertTrue(!prefs().getBoolean("connected", false))
        assertEquals(0L, prefs().getLong("history_cursor", 0L))
        assertEquals(1, gateway.invalidateCalls)
    }

    @Test
    fun `disconnect preserves unrelated user data`() {
        manager.onConnectResult(Intent())
        // Anything outside gmail_connection must survive — simulate a
        // settings preference and a captured-movement marker.
        context.getSharedPreferences("spentia_settings", Context.MODE_PRIVATE)
            .edit().putStringSet("payment_packages", setOf("x.y.z")).apply()

        manager.disconnect()

        assertEquals(
            setOf("x.y.z"),
            context.getSharedPreferences("spentia_settings", Context.MODE_PRIVATE)
                .getStringSet("payment_packages", null)
        )
    }

    @Test
    fun `disconnect keeps the notification-resume standing consent`() {
        manager.onConnectResult(Intent())
        prefs().edit().putBoolean("notif_resume", true).apply()

        manager.disconnect()

        assertTrue(prefs().getBoolean("notif_resume", false))
    }

    // ---------- Token taxonomy (§5.2) ----------

    @Test
    fun `expired cached token renews transparently once`() {
        manager.onConnectResult(Intent())
        var calls = 0
        gateway.tokenBehavior = {
            calls++
            if (calls == 1) throw GoogleAuthException("Invalid token") else "token-2"
        }

        val r = manager.ensureToken()

        assertTrue(r is GmailTokenResult.Ok)
        assertEquals("token-2", (r as GmailTokenResult.Ok).token)
        assertEquals(1, gateway.invalidateCalls)
        assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
    }

    @Test
    fun `revoked grant marks disconnected with zero retries`() {
        manager.onConnectResult(Intent())
        gateway.tokenBehavior = { throw GoogleAuthException("invalid_grant") }

        val r = manager.ensureToken()

        assertTrue(r is GmailTokenResult.Failure)
        assertEquals(
            GmailAuthFailure.REVOKED,
            (r as GmailTokenResult.Failure).kind
        )
        assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
        assertEquals("revoked", manager.state.value.errorCode)
        assertEquals(1, gateway.tokenCalls) // no retry loop
        assertTrue(!prefs().getBoolean("connected", false))
    }

    @Test
    fun `revocation state survives restart as plain disconnected`() {
        manager.onConnectResult(Intent())
        gateway.tokenBehavior = { throw GoogleAuthException("invalid_grant") }
        manager.ensureToken()

        val restarted = GmailConnectionManager(context, gateway)
        assertEquals(GmailStatus.DISCONNECTED, restarted.state.value.status)
    }

    @Test
    fun `recoverable auth error moves to auth required keeping account`() {
        manager.onConnectResult(Intent())
        gateway.tokenBehavior = {
            throw UserRecoverableAuthException("needs user consent", null)
        }

        val r = manager.ensureToken()

        assertTrue(r is GmailTokenResult.Failure)
        assertEquals(
            GmailAuthFailure.NEEDS_INTERACTION,
            (r as GmailTokenResult.Failure).kind
        )
        val s = manager.state.value
        assertEquals(GmailStatus.AUTH_REQUIRED, s.status)
        assertEquals("user@example.com", s.account)
    }

    @Test
    fun `transient network error keeps the connection`() {
        manager.onConnectResult(Intent())
        gateway.tokenBehavior = { throw IOException("timeout") }

        val r = manager.ensureToken()

        assertTrue(r is GmailTokenResult.Failure)
        assertEquals(
            GmailAuthFailure.TRANSIENT,
            (r as GmailTokenResult.Failure).kind
        )
        assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
    }

    @Test
    fun `revalidate keeps connected on transient failure`() {
        manager.onConnectResult(Intent())
        gateway.tokenBehavior = { throw IOException("offline") }

        manager.revalidate()

        assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
    }

    @Test
    fun `revalidate downgrades revoked grant to disconnected`() {
        manager.onConnectResult(Intent())
        gateway.tokenBehavior = { throw GoogleAuthException("invalid_grant") }

        manager.revalidate()

        assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
    }

    @Test
    fun `revalidate without connection does nothing`() {
        manager.revalidate()
        assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
        assertEquals(0, gateway.tokenCalls)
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
            GmailAuthFailure.REVOKED,
            real.classifyFailure(UserRecoverableAuthException("invalid_grant", null))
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
    }
}
