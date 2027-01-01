package com.spentia.app.data.gmail

import android.app.Activity
import android.content.Context
import androidx.room.Room
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CaptureEventEntity
import com.spentia.app.data.local.entity.CaptureOutcome
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * GMAIL-01b: deterministic sync tests — fake Gmail API, fake Play
 * Services gateway, in-memory Room. No real mailbox, no network.
 * Observation mode: durable output is `capture_events` only.
 */
@RunWith(RobolectricTestRunner::class)
class GmailSyncTest {

    private lateinit var context: Context
    private lateinit var activity: Activity
    private lateinit var db: SpentIADatabase
    private lateinit var gateway: FakeGateway
    private lateinit var scheduler: CountingScheduler
    private lateinit var manager: GmailConnectionManager
    private lateinit var store: GmailSyncStore
    private lateinit var capture: GmailCapture
    private lateinit var api: FakeApi

    private val account = "user@example.com"
    private val accKey get() = GmailSyncStore.accountKey(account)

    // ---------- fakes ----------

    private class FakeGateway : GmailGateway {
        private val real = PlayServicesGmailGateway()
        override var configured = true
        var authorizeResult: GmailAuthorizeResult =
            GmailAuthorizeResult.Granted(setOf(GmailGateway.GMAIL_SCOPE), "tok")
        var authorizeError: Exception? = null
        var authorizeCalls = 0
        var invalidateCalls = 0
        var onAuthorize: (suspend (String) -> Unit)? = null
        var onRevoke: (suspend (String) -> Unit)? = null
        var onPickAccount: (suspend () -> Unit)? = null
        var revokeError: Exception? = null
        /** Strict call order across authorize/revokeAccess — lets tests
         *  assert grant operations are serialized. */
        val callsLog = mutableListOf<String>()

        override suspend fun pickAccount(activity: Activity): String? {
            onPickAccount?.invoke()
            return "user@example.com"
        }

        override suspend fun authorize(
            context: Context,
            account: String
        ): GmailAuthorizeResult {
            authorizeCalls++
            callsLog += "authorize"
            onAuthorize?.invoke(account)
            return authorizeError?.let { throw it } ?: authorizeResult
        }

        override fun consentResult(
            activity: Activity,
            data: android.content.Intent?
        ): GmailAuthorizeResult =
            GmailAuthorizeResult.Granted(setOf(GmailGateway.GMAIL_SCOPE), "tok")

        override suspend fun revokeAccess(activity: Activity, account: String) {
            callsLog += "revoke"
            onRevoke?.invoke(account)
            revokeError?.let { throw it }
        }

        override suspend fun invalidateToken(context: Context, token: String) {
            invalidateCalls++
        }

        override fun classifyFailure(t: Throwable): GmailAuthFailure =
            real.classifyFailure(t)
    }

    private class CountingScheduler : GmailSyncScheduler {
        var scheduled = 0
        var cancelled = 0
        override fun schedule() { scheduled++ }
        override fun cancel() { cancelled++ }
    }

    /** Scripted REST boundary: per-endpoint page queues, a message
     *  store and failure hooks. Every call is counted. */
    private class FakeApi : GmailApi {
        var profile = GmailProfile("1000")
        val messagePages = ArrayDeque<GmailMessagePage>()
        val historyPages = ArrayDeque<GmailHistoryPage>()
        val msgs = mutableMapOf<String, GmailMessage>()
        var getProfileCalls = 0
        var listMessagesCalls = 0
        var listHistoryCalls = 0
        val getCalls = mutableListOf<String>()
        var failProfile: GmailApiException? = null
        var failListMessages: GmailApiException? = null
        var failHistory: GmailApiException? = null
        val failGet = mutableMapOf<String, GmailApiException>()
        var failGetOnce: GmailApiException? = null
        var onGet: (suspend (String) -> Unit)? = null
        var onListHistory: (suspend () -> Unit)? = null

        private fun <T> failWith(e: GmailApiException?): T? =
            if (e != null) throw e else null

        override suspend fun getProfile(accessToken: String): GmailProfile {
            getProfileCalls++
            failWith<GmailProfile>(failProfile)
            return profile
        }

        override suspend fun listMessages(
            accessToken: String,
            query: String,
            pageToken: String?
        ): GmailMessagePage {
            listMessagesCalls++
            failWith<GmailMessagePage>(failListMessages)
            return messagePages.removeFirst()
        }

        override suspend fun listHistory(
            accessToken: String,
            startHistoryId: String,
            pageToken: String?
        ): GmailHistoryPage {
            listHistoryCalls++
            onListHistory?.invoke()
            failWith<GmailHistoryPage>(failHistory)
            return historyPages.removeFirst()
        }

        override suspend fun getMessage(
            accessToken: String,
            messageId: String
        ): GmailMessage {
            getCalls += messageId
            onGet?.invoke(messageId)
            failGet[messageId]?.let { throw it }
            failGetOnce?.let { failGetOnce = null; throw it }
            return msgs.getValue(messageId)
        }

        val getFullCalls = mutableListOf<String>()

        override suspend fun getMessageFull(
            accessToken: String,
            messageId: String
        ): GmailMessage {
            getFullCalls += messageId
            failGet[messageId]?.let { throw it }
            failGetOnce?.let { failGetOnce = null; throw it }
            return msgs.getValue(messageId)
        }
    }

    /** Base64url without padding — the Gmail REST encoding. */
    internal fun b64url(text: String): String =
        java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(text.toByteArray(Charsets.UTF_8))

    /** Synthetic plain-text body part for FULL processing fixtures. */
    internal fun plainPart(text: String) = GmailPayload(
        mimeType = "text/plain",
        body = GmailPartBody(data = b64url(text))
    )

    // ---------- fixtures ----------

    private val goodAr =
        "mx.google.com; spf=pass smtp.mailfrom=paypal.com; " +
            "dkim=pass header.i=@paypal.com; dmarc=pass header.from=paypal.com"

    private fun mail(
        id: String,
        labels: List<String> = listOf("INBOX"),
        from: String = "service@paypal.com",
        ar: String? = goodAr,
        date: String = "1700000000000",
        extraHeaders: List<GmailHeader> = emptyList(),
        body: String? = DEFAULT_BODY
    ) = GmailMessage(
        id = id,
        labelIds = labels,
        internalDate = date,
        payload = GmailPayload(
            headers = buildList {
                add(GmailHeader("From", "PayPal <$from>"))
                if (ar != null) add(GmailHeader("Authentication-Results", ar))
                addAll(extraHeaders)
            },
            mimeType = if (body != null) "text/plain" else null,
            body = body?.let { GmailPartBody(data = b64url(it)) }
        )
    )

    companion object {
        /** Synthetic direct-payment body (fixtures only — never a
         *  real mail): consistent PERFORMED mails produce review
         *  items in the 01c pipeline. */
        const val DEFAULT_BODY =
            "Has realizado un pago de 10,00 EUR a COMERCIO PRUEBA. " +
                "ID de transacción: 8AB12345CD678901E"
    }

    private fun historyPage(
        vararg records: GmailHistoryRecord,
        next: String? = null,
        historyId: String = "2000"
    ) = GmailHistoryPage(records.toList(), next, historyId)

    private fun added(id: String) = GmailHistoryRecord(
        messagesAdded = listOf(GmailHistoryAdded(GmailMessageRef(id)))
    )

    private fun removed(id: String, labels: List<String>) = GmailHistoryRecord(
        labelsRemoved = listOf(
            GmailHistoryLabelsRemoved(GmailMessageRef(id), labels)
        )
    )

    private fun events() = runBlocking { db.captureEventDao().getAll() }

    private fun eventKeys() = events().map { it.sbnKey }.toSet()

    private fun sync() = GmailSync(api, manager, store, capture)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("gmail_connection", Context.MODE_PRIVATE)
            .edit().clear().apply()
        context.getSharedPreferences("gmail_sync", Context.MODE_PRIVATE)
            .edit().clear().apply()
        db = Room.inMemoryDatabaseBuilder(context, SpentIADatabase::class.java)
            .allowMainThreadQueries().build()
        activity = Robolectric.buildActivity(Activity::class.java).get()
        gateway = FakeGateway()
        scheduler = CountingScheduler()
        manager = GmailConnectionManager(context, gateway, scheduler)
        store = GmailSyncStore(context)
        capture = GmailCapture(db)
        api = FakeApi()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun connect() =
        (manager.startConnect(activity) as GmailConnectStep.Done).result

    // ---------- tests ----------

    @Test
    fun `bootstrap captures H0 before listing and stores it as cursor`() =
        runBlocking {
            connect()
            api.msgs["m1"] = mail("m1")
            api.msgs["m2"] = mail("m2")
            api.msgs["m3"] = mail("m3")
            api.messagePages += GmailMessagePage(
                listOf(GmailMessageRef("m1"), GmailMessageRef("m2")), "pt2"
            )
            api.messagePages += GmailMessagePage(listOf(GmailMessageRef("m3")))

            val r = sync().run()

            assertEquals(GmailSync.Outcome.Synced(3, 0), r)
            assertEquals("1000", store.cursor(accKey))
            // H0 captured BEFORE the first listing (§5.1.1.1).
            assertEquals(1, api.getProfileCalls)
            assertEquals(2, api.listMessagesCalls)
            assertEquals(setOf("$accKey:m1", "$accKey:m2", "$accKey:m3"),
                eventKeys())
            assertTrue(events().all { it.outcome == "review" })
        }

    @Test
    fun `message arriving during bootstrap is covered by incremental`() =
        runBlocking {
            connect()
            api.msgs["m1"] = mail("m1")
            api.messagePages += GmailMessagePage(listOf(GmailMessageRef("m1")))
            assertTrue(sync().run() is GmailSync.Outcome.Synced)

            // m2 landed after H0 — the incremental from cursor=H0 sees it.
            api.msgs["m2"] = mail("m2")
            api.historyPages += historyPage(
                added("m1"), added("m2"), historyId = "1500"
            )
            val r = sync().run()

            assertEquals(GmailSync.Outcome.Synced(1, 1), r) // m2 new, m1 replayed
            assertEquals("1500", store.cursor(accKey))
            assertEquals(2, events().size)
        }

    @Test
    fun `incremental paginates fully and persists last page historyId`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            api.msgs["m1"] = mail("m1")
            api.msgs["m2"] = mail("m2")
            api.historyPages += historyPage(added("m1"), next = "pt2")
            api.historyPages += historyPage(added("m2"), historyId = "1800")

            val r = sync().run()

            assertEquals(GmailSync.Outcome.Synced(2, 0), r)
            assertEquals(2, api.listHistoryCalls)
            assertEquals("1800", store.cursor(accKey))
        }

    @Test
    fun `interruption before cursor save keeps cursor and preserves events`() =
        runBlocking {
            connect()
            api.msgs["m1"] = mail("m1")
            api.msgs["m2"] = mail("m2")
            api.messagePages += GmailMessagePage(
                listOf(GmailMessageRef("m1")), "pt2"
            )
            api.messagePages += GmailMessagePage(listOf(GmailMessageRef("m2")))
            api.failGet["m2"] = GmailApiException(null, "net")

            assertEquals(GmailSync.Outcome.Retry, sync().run())
            assertNull(store.cursor(accKey)) // cursor never advanced
            assertEquals(setOf("$accKey:m1"), eventKeys()) // page 1 durable

            // Resume: same H0 reused (no new profile probe), listing
            // continues from the persisted page token — the API
            // returns that same page again for `pt2`.
            api.failGet.clear()
            api.messagePages += GmailMessagePage(listOf(GmailMessageRef("m2")))
            val r = sync().run()
            assertEquals(GmailSync.Outcome.Synced(1, 0), r)
            assertEquals("1000", store.cursor(accKey))
            assertEquals(1, api.getProfileCalls)
            assertEquals(2, events().size)
        }

    @Test
    fun `idempotent re-read replays without duplicating events`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            api.msgs["m1"] = mail("m1")
            api.historyPages += historyPage(added("m1"), historyId = "1500")
            assertTrue(sync().run() is GmailSync.Outcome.Synced)

            api.historyPages += historyPage(added("m1"), historyId = "1600")
            val r = sync().run()

            assertEquals(GmailSync.Outcome.Synced(0, 1), r)
            assertEquals(1, events().size)
        }

    @Test
    fun `expired history cursor falls back to bounded bootstrap`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "999")
            api.failHistory = GmailApiException(404, "history_expired")
            api.profile = GmailProfile("3000")
            api.msgs["m1"] = mail("m1")
            api.messagePages += GmailMessagePage(listOf(GmailMessageRef("m1")))

            val r = sync().run()

            assertEquals(GmailSync.Outcome.Synced(1, 0), r)
            assertEquals(1, api.getProfileCalls)
            assertEquals(1, api.listMessagesCalls)
            assertEquals("3000", store.cursor(accKey)) // fresh H0
        }

    @Test
    fun `messageAdded and labelRemoved both enqueue candidates`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            api.msgs["m1"] = mail("m1")
            api.msgs["m2"] = mail("m2", labels = listOf("INBOX"))
            api.historyPages += historyPage(
                added("m1"), removed("m2", listOf("SPAM"))
            )

            val r = sync().run()

            assertEquals(GmailSync.Outcome.Synced(2, 0), r)
            assertEquals(setOf("$accKey:m1", "$accKey:m2"), eventKeys())
        }

    @Test
    fun `spam trash filtering and restored message handling`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            // m1: labelRemoved SPAM but message still in TRASH → ignored
            //     (DISCARDED row: known sender, filtered scope).
            api.msgs["m1"] = mail("m1", labels = listOf("TRASH"))
            // m2: labelRemoved TRASH, now clean → processed.
            api.msgs["m2"] = mail("m2", labels = listOf("INBOX"))
            // m3: messageAdded already in SPAM → filtered, not read.
            api.msgs["m3"] = mail("m3", labels = listOf("SPAM"))
            api.historyPages += historyPage(
                removed("m1", listOf("SPAM")),
                removed("m2", listOf("TRASH")),
                added("m3")
            )

            val r = sync().run()

            assertEquals(GmailSync.Outcome.Synced(3, 0), r)
            val byId = events().associateBy { it.sbnKey }
            assertEquals("discarded", byId["$accKey:m1"]?.outcome)
            assertEquals(GmailCapture.REASON_FILTERED_LABEL,
                byId["$accKey:m1"]?.reason)
            assertEquals("discarded", byId["$accKey:m3"]?.outcome)
            assertEquals("review", byId["$accKey:m2"]?.outcome)
        }

    @Test
    fun `archived message without inbox stays eligible`() = runBlocking {
        connect()
        store.setCursor(accKey, "1000")
        api.msgs["m1"] = mail("m1", labels = emptyList()) // archived
        api.historyPages += historyPage(added("m1"))

        val r = sync().run()

        assertEquals(GmailSync.Outcome.Synced(1, 0), r)
        assertEquals("review", events().single().outcome)
    }

    @Test
    fun `http 401 renews token once then succeeds`() = runBlocking {
        connect()
        store.setCursor(accKey, "1000")
        api.msgs["m1"] = mail("m1")
        api.historyPages += historyPage(added("m1"))
        api.failGetOnce = GmailApiException(401, "unauthorized")
        val authBefore = gateway.authorizeCalls

        val r = sync().run()

        assertEquals(GmailSync.Outcome.Synced(1, 0), r)
        assertEquals(1, gateway.invalidateCalls)
        // One fresh token per API call (listHistory, metadata get,
        // FULL get) plus exactly one renewal for the retry — not a
        // retry loop.
        assertEquals(authBefore + 4, gateway.authorizeCalls)
        assertEquals(2, api.getCalls.size)
        assertTrue(manager.connected)
    }

    @Test
    fun `persistent 401 revokes without retries`() = runBlocking {
        connect()
        store.setCursor(accKey, "1000")
        api.msgs["m1"] = mail("m1")
        api.historyPages += historyPage(added("m1"))
        api.failGet["m1"] = GmailApiException(401, "unauthorized")

        val r = sync().run()

        assertEquals(
            GmailSync.Outcome.AuthFailed(GmailAuthFailure.REVOKED), r
        )
        assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
        assertEquals("revoked", manager.state.value.errorCode)
        // One retry only — no unbounded re-attempts.
        assertEquals(2, api.getCalls.size)
    }

    @Test
    fun `transient failure returns retry keeping connection`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            api.failHistory = GmailApiException(null, "io")

            val r = sync().run()

            assertEquals(GmailSync.Outcome.Retry, r)
            assertTrue(manager.connected)
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
        }

    @Test
    fun `needs interaction marks auth required without retries`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            gateway.authorizeError = ApiException(
                Status(CommonStatusCodes.SIGN_IN_REQUIRED)
            )

            val r = sync().run()

            assertEquals(
                GmailSync.Outcome.AuthFailed(
                    GmailAuthFailure.NEEDS_INTERACTION
                ), r
            )
            assertEquals(GmailStatus.AUTH_REQUIRED,
                manager.state.value.status)
        }

    @Test
    fun `disconnect mid sync aborts without advancing cursor`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            api.msgs["m1"] = mail("m1")
            api.msgs["m2"] = mail("m2")
            api.historyPages += historyPage(added("m1"), added("m2"))
            api.onGet = { id ->
                if (id == "m1") {
                    // Disconnect lands while the fetch is in flight —
                    // the pending record for m1 must NOT be written.
                    manager.disconnect(activity)
                }
            }

            val r = sync().run()

            assertEquals(GmailSync.Outcome.Aborted, r)
            assertNull(store.cursor(accKey))
            assertTrue(events().isEmpty()) // no post-disconnect write
        }

    @Test
    fun `disconnect during in-flight fetch blocks the pending write`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            api.msgs["m1"] = mail("m1")
            api.msgs["m2"] = mail("m2")
            // First message processed normally; the disconnect lands
            // INSIDE m2's HTTP window — its record must be refused.
            api.historyPages += historyPage(added("m1"), added("m2"))
            api.onGet = { id ->
                if (id == "m2") manager.disconnect(activity)
            }

            val r = sync().run()

            assertEquals(GmailSync.Outcome.Aborted, r)
            assertEquals(setOf("$accKey:m1"), eventKeys())
        }

    @Test
    fun `account switch during in-flight list aborts cleanly`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            api.msgs["m1"] = mail("m1")
            api.historyPages += historyPage(added("m1"), historyId = "1500")
            api.onListHistory = {
                // Session B replaces A while the list call is in flight.
                context.getSharedPreferences(
                    "gmail_connection", Context.MODE_PRIVATE
                ).edit()
                    .putString("account", "other@example.com")
                    .putString("session_id", "sessB")
                    .putBoolean("connected", true)
                    .apply()
            }

            val r = sync().run()

            assertEquals(GmailSync.Outcome.Aborted, r)
            // A's cursor untouched, no events written for the stale run.
            assertEquals("1000", store.cursor(accKey))
            assertTrue(events().isEmpty())
        }

    @Test
    fun `stale session cannot revoke or mark a replaced session`() =
        runBlocking {
            connect()
            val sessA = manager.session!!
            // Session B is now the owner.
            context.getSharedPreferences("gmail_connection", Context.MODE_PRIVATE)
                .edit()
                .putString("account", "other@example.com")
                .putString("session_id", "sessB")
                .putBoolean("connected", true)
                .apply()
            val authCalls = gateway.authorizeCalls
            val cancels = scheduler.cancelled

            // A dead run reporting REVOKED for A must not touch B:
            // no revoke, no AUTH_REQUIRED, no cancel of B's work.
            manager.reflectAuthFailure(GmailAuthFailure.REVOKED, account, sessA)
            manager.reflectAuthFailure(
                GmailAuthFailure.NEEDS_INTERACTION, account, sessA
            )
            // A freshly rebuilt manager reads B's session intact.
            val fresh = GmailConnectionManager(context, gateway, scheduler)
            assertEquals(GmailStatus.CONNECTED, fresh.state.value.status)
            assertEquals("other@example.com", fresh.state.value.account)
            assertTrue(manager.connected)
            assertEquals(cancels, scheduler.cancelled)

            // Nor may it even authorize: accessToken is session-scoped.
            val r = manager.accessToken(account, sessA)
            assertTrue(r is GmailTokenResult.Failure)
            assertEquals(authCalls, gateway.authorizeCalls)
            assertTrue(manager.connected)
        }

    @Test
    fun `disconnect during authorize cannot resurrect the session`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            api.msgs["m1"] = mail("m1")
            api.historyPages += historyPage(added("m1"))
            gateway.authorizeError = ApiException(
                Status(CommonStatusCodes.SIGN_IN_REQUIRED)
            )
            gateway.onAuthorize = {
                // Disconnect lands while the token call is in flight;
                // the failure must not resurrect A as AUTH_REQUIRED.
                manager.disconnect(activity)
            }

            val r = sync().run()

            assertEquals(
                GmailSync.Outcome.AuthFailed(
                    GmailAuthFailure.NEEDS_INTERACTION
                ), r
            )
            assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
            assertNull(manager.state.value.account)
        }

    @Test
    fun `reconnect of same account mints a new session id`() = runBlocking {
        connect()
        val sess1 = manager.session!!
        manager.disconnect(activity)
        assertNull(manager.session)
        connect()
        assertTrue(manager.session != null)
        assertNotEquals(sess1, manager.session)
    }

    @Test
    fun `same-account reconnect during in-flight fetch blocks the stale write`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            api.msgs["m1"] = mail("m1")
            api.historyPages += historyPage(added("m1"))
            api.onGet = {
                // A → disconnect → A: the SAME account disconnects and
                // reconnects while the fetch is in flight. A brand-new
                // session now owns the account and this run is stale.
                manager.disconnect(activity)
                connect()
            }

            val r = sync().run()

            assertEquals(GmailSync.Outcome.Aborted, r)
            assertTrue(events().isEmpty()) // no post-reconnect write
            // The stale run must not have re-created a cursor under
            // the new session either.
            assertNull(store.cursor(accKey))
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
        }

    @Test
    fun `stale authorize failure cannot mark the reconnected same-account session`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            api.msgs["m1"] = mail("m1")
            api.historyPages += historyPage(added("m1"))
            val signInRequired = ApiException(
                Status(CommonStatusCodes.SIGN_IN_REQUIRED)
            )
            gateway.authorizeError = signInRequired
            var flipped = false
            gateway.onAuthorize = {
                if (!flipped) {
                    flipped = true
                    // A → disconnect → A while the token call is still
                    // in flight. The reconnect must succeed (clear the
                    // error), then restore it so the ORIGINAL stale
                    // call still fails.
                    manager.disconnect(activity)
                    gateway.authorizeError = null
                    connect()
                    gateway.authorizeError = signInRequired
                }
            }

            val r = sync().run()

            assertEquals(
                GmailSync.Outcome.AuthFailed(
                    GmailAuthFailure.NEEDS_INTERACTION
                ), r
            )
            // The new session of the SAME account must be untouched:
            // still CONNECTED, never AUTH_REQUIRED, never revoked.
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertTrue(manager.connected)
        }

    @Test
    fun `in-flight revokeAccess is ordered before a re-authorize of the same account`() =
        runBlocking {
            connect()
            val sess1 = manager.session!!
            gateway.callsLog.clear()
            var step: GmailConnectStep? = null
            var job: Job? = null
            val outer = this
            gateway.onRevoke = {
                // A re-authorization of the SAME account starts while
                // the revoke is still in flight. Google revokes by
                // (account, scopes) — not by grant — so unless the two
                // operations are serialized, the revoke can land AFTER
                // the new grant and silently kill it. The session lock
                // must order the new authorize strictly after.
                job = outer.launch { step = manager.startConnect(activity) }
            }

            manager.disconnect(activity)
            job!!.join()

            assertEquals(listOf("revoke", "authorize"), gateway.callsLog)
            assertTrue(step is GmailConnectStep.Done)
            assertTrue(
                (step as GmailConnectStep.Done).result is
                    GmailConnectResult.Connected
            )
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertNotEquals(sess1, manager.session)
        }

    @Test
    fun `late consent result after disconnect does not reconnect`() =
        runBlocking {
            connect()
            // A re-auth consent is pending (baseline = live session).
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            val step = manager.startConnect(activity)
            assertTrue(step is GmailConnectStep.LaunchConsent)
            val requestId = (step as GmailConnectStep.LaunchConsent).requestId
            // The user disconnects before the consent answer arrives.
            manager.disconnect(activity)

            // Late positive answer — even carrying its original
            // request id, the dropped consent must discard it.
            manager.onConsentResult(
                activity, android.content.Intent(), requestId
            )

            assertEquals(GmailStatus.DISCONNECTED, manager.state.value.status)
            assertNull(manager.session)
            assertTrue(!manager.connected)
            assertNull(manager.account)
        }

    @Test
    fun `late consent result after session replacement does not overwrite`() =
        runBlocking {
            connect()
            gateway.authorizeResult = GmailAuthorizeResult.NeedsConsent(null)
            val step = manager.startConnect(activity)
            assertTrue(step is GmailConnectStep.LaunchConsent)
            val requestId = (step as GmailConnectStep.LaunchConsent).requestId
            // The session is replaced while the consent UI is in flight
            // (a newer connection of the same account).
            context.getSharedPreferences("gmail_connection", Context.MODE_PRIVATE)
                .edit().putString("session_id", "sessX").apply()
            val scheduledBefore = scheduler.scheduled

            manager.onConsentResult(
                activity, android.content.Intent(), requestId
            )

            // Discarded: the replacing session is never overwritten —
            // no new session minted, no extra schedule, account intact.
            assertEquals("sessX", manager.session)
            assertEquals(scheduledBefore, scheduler.scheduled)
            assertEquals(account, manager.account)
        }

    @Test
    fun `revocation pending set during picker blocks the connect`() =
        runBlocking {
            connect()
            val authBefore = gateway.authorizeCalls
            gateway.onPickAccount = {
                // While the picker is interactive, a disconnect runs
                // and its remote revoke FAILS — revocation_pending is
                // now set with the identity retained. The connect must
                // not steamroll it once it finally gets the lock.
                gateway.revokeError = IOException("net")
                manager.disconnect(activity)
            }

            val step = manager.startConnect(activity)

            assertEquals(
                GmailConnectStep.Done(
                    GmailConnectResult.Failed("revocation_pending")
                ), step
            )
            // authorize never ran, no session minted, pending intact.
            assertEquals(authBefore, gateway.authorizeCalls)
            assertNull(manager.session)
            assertTrue(
                context.getSharedPreferences(
                    "gmail_connection", Context.MODE_PRIVATE
                ).getBoolean("revocation_pending", false)
            )
            assertTrue(manager.state.value.revocationPending)
        }

    @Test
    fun `cancellation during revokeAccess propagates and leaves pending state`() =
        runBlocking {
            connect()
            gateway.revokeError = kotlinx.coroutines.CancellationException("test")

            var thrown = false
            try {
                manager.disconnect(activity)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                thrown = true
            }

            assertTrue(thrown) // never swallowed as a plain failure
            // Unknown revoke outcome → safest state: identity retained,
            // pending set, local session cleared.
            assertNull(manager.session)
            assertTrue(!manager.connected)
            assertEquals(account, manager.account)
            assertTrue(manager.state.value.revocationPending)
        }

    @Test
    fun `cancellation during token fetch propagates out of the sync run`() =
        runBlocking {
            connect()
            store.setCursor(accKey, "1000")
            api.msgs["m1"] = mail("m1")
            api.historyPages += historyPage(added("m1"))
            gateway.authorizeError =
                kotlinx.coroutines.CancellationException("test")

            var thrown = false
            try {
                sync().run()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                thrown = true
            }

            assertTrue(thrown) // never degraded to a Retry loop
            // No mis-reflection: the connection was never touched.
            assertTrue(manager.connected)
            assertEquals(GmailStatus.CONNECTED, manager.state.value.status)
            assertTrue(events().isEmpty())
        }

    @Test
    fun `account change does not mix cursors`() = runBlocking {
        connect()
        api.profile = GmailProfile("1000")
        api.msgs["m1"] = mail("m1")
        api.messagePages += GmailMessagePage(listOf(GmailMessageRef("m1")))
        sync().run()
        val keyA = GmailSyncStore.accountKey(account)
        assertEquals("1000", store.cursor(keyA))

        // Simulate a switch preserving A's cursor row (the raw switch
        // path — disconnect cleanup is covered separately).
        val accountB = "other@example.com"
        val keyB = GmailSyncStore.accountKey(accountB)
        assertNotEquals(keyA, keyB)
        context.getSharedPreferences("gmail_connection", Context.MODE_PRIVATE)
            .edit().putString("account", accountB)
            .putString("session_id", "sessB")
            .putBoolean("connected", true).apply()

        api.profile = GmailProfile("5000")
        api.msgs["m9"] = mail("m9")
        api.messagePages += GmailMessagePage(listOf(GmailMessageRef("m9")))
        val r = sync().run()

        assertEquals(GmailSync.Outcome.Synced(1, 0), r)
        assertEquals("5000", store.cursor(keyB))
        assertEquals("1000", store.cursor(keyA)) // A's cursor intact
        assertTrue(events().all { it.sbnKey?.startsWith(keyB) == true ||
            it.sbnKey?.startsWith(keyA) == true })
        assertTrue(eventKeys().contains("$keyB:m9"))
    }

    @Test
    fun `observation mode writes no financial rows`() = runBlocking {
        connect()
        api.msgs["m1"] = mail("m1")
        api.messagePages += GmailMessagePage(listOf(GmailMessageRef("m1")))

        sync().run()

        assertTrue(db.expenseDao().getAll().isEmpty())
        assertTrue(db.installmentDao().getPending().isEmpty())
        assertTrue(events().isNotEmpty())
        assertTrue(events().all { it.expenseId == null })
        assertTrue(events().all { it.sourcePackage == "gmail-api" })
    }

    @Test
    fun `capture rows carry no sensitive content`() = runBlocking {
        connect()
        store.setCursor(accKey, "1000")
        // Even if a subject/body-looking header were present, only the
        // outcome + machine reason + opaque event key are recorded.
        api.msgs["m1"] = mail(
            "m1",
            extraHeaders = listOf(
                GmailHeader("Subject", "Your payment of 999.99 EUR")
            )
        )
        api.historyPages += historyPage(added("m1"))

        sync().run()

        val e = events().single()
        listOfNotNull(e.sbnKey, e.outcome, e.reason).forEach {
            assertTrue("sensitive content leaked: $it",
                !it.contains("999") && !it.contains("payment of"))
        }
        assertEquals("$accKey:m1", e.sbnKey)
        assertEquals("review", e.outcome)
        assertEquals(GmailCapture.REASON_REVIEW_ITEM, e.reason)
    }

    @Test
    fun `connect schedules and disconnect cancels the unique work`() =
        runBlocking {
            connect()
            assertEquals(1, scheduler.scheduled)
            assertEquals(0, scheduler.cancelled)

            manager.disconnect(activity)

            assertEquals(1, scheduler.cancelled)
        }

    @Test
    fun `observed rows from 01b are reprocessed once without duplicates`() =
        runBlocking {
            connect()
            // 01b-era ledger exactly as observation mode wrote it.
            db.captureEventDao().insert(
                CaptureEventEntity(
                    sourcePackage = GmailCapture.SOURCE_PACKAGE,
                    sbnKey = "$accKey:m9",
                    postTime = 1700000000000L,
                    contentHash = 0L,
                    outcome = CaptureOutcome.OBSERVED,
                    reason = GmailCapture.REASON_CONSISTENT
                )
            )
            api.msgs["m9"] = mail("m9")
            // No new history at all — the reprocessing pass alone
            // must pick the observed message up.
            store.setCursor(accKey, "1000")
            api.historyPages += historyPage()

            val r = sync().run()

            assertTrue(r is GmailSync.Outcome.Synced)
            // The message is FULL-processed: exactly one durable
            // identity, review outcome — the OBSERVED row never
            // blocked it.
            assertEquals(1, db.mailDao().allIdentities().size)
            assertEquals(
                "gmail:" + GmailSyncStore.accountKey(account) + ":m9",
                db.mailDao().allIdentities().single().messageKey
            )
            // A second run is a proper replay: no second identity,
            // no duplicate financial or review effects.
            api.historyPages += historyPage()
            sync().run()
            assertEquals(1, db.mailDao().allIdentities().size)
            assertTrue(db.expenseDao().getAll().isEmpty())
        }

    @Test
    fun `stale session worker never writes during reprocessing`() =
        runBlocking {
            connect()
            db.captureEventDao().insert(
                CaptureEventEntity(
                    sourcePackage = GmailCapture.SOURCE_PACKAGE,
                    sbnKey = "$accKey:m8",
                    postTime = 1700000000000L,
                    contentHash = 0L,
                    outcome = CaptureOutcome.OBSERVED,
                    reason = GmailCapture.REASON_CONSISTENT
                )
            )
            api.msgs["m8"] = mail("m8")
            store.setCursor(accKey, "1000")
            api.historyPages += historyPage()
            // The connection is replaced mid-run: once the worker
            // loses ownership it must abort without durable writes.
            api.onGet = { manager.disconnect(activity) }

            val r = sync().run()

            assertTrue(
                r is GmailSync.Outcome.Aborted ||
                    r is GmailSync.Outcome.AuthFailed
            )
            assertTrue(db.mailDao().allIdentities().isEmpty())
            assertTrue(db.expenseDao().getAll().isEmpty())
        }
}
