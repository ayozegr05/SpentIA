package com.spentia.app.data.gmail

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * GMAIL-01b: incremental Gmail sync engine in OBSERVATION MODE.
 *
 * What it does (GMAIL-01 §5.1/§5.1.1):
 *  - **Bootstrap without gaps**: `users.getProfile` supplies H0
 *    BEFORE the first listing; a bounded `messages.list` query
 *    (known financial senders, last 30 days) is fully paged; the
 *    cursor persisted afterwards is H0 — the [H0, now] overlap is
 *    re-read by the next incremental (replays are trivial, gaps
 *    impossible).
 *  - **Incremental**: `history.list(startHistoryId,
 *    historyTypes=messageAdded&labelRemoved)` fully paged; the cursor
 *    only advances to the LAST page's `historyId` after every
 *    candidate was durably processed. A crash mid-run leaves the
 *    cursor behind → next run re-reads and dedupe by event identity
 *    makes replays free (§5.1.5).
 *  - **404 / expired cursor** → bounded bootstrap again, never a full
 *    mailbox re-read.
 *  - `labelRemoved` of SPAM/TRASH re-fetches the message and checks
 *    its CURRENT labels; archived messages (no INBOX) stay eligible;
 *    messages still in SPAM/TRASH are ignored as a scope filter.
 *
 * What it never does: create expenses, links, installments,
 * reconciliation effects or proposals; fetch or store message
 * bodies; log subjects, sender text, amounts or tokens (§5.2 logging
 * rule). Durable output is `capture_events` via [GmailCapture] only.
 *
 * Cursor and bootstrap state are isolated PER ACCOUNT via an opaque
 * account key — an account switch can never mix cursors.
 */
class GmailSync(
    private val api: GmailApi,
    private val connection: GmailConnectionSource,
    private val store: GmailSyncStore,
    private val capture: GmailCapture,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {

    sealed interface Outcome {
        /** Nothing to do — no connected account. */
        data object NotConnected : Outcome

        /** Run finished; [processed] new observations, [replayed]
         *  idempotent re-reads. */
        data class Synced(val processed: Int, val replayed: Int) : Outcome

        /** Disconnect or account change detected mid-run — cursor NOT
         *  advanced; the next run under the new state re-reads. */
        data object Aborted : Outcome

        /** Transient failure — caller should apply WorkManager backoff. */
        data object Retry : Outcome

        /** Auth failure already reflected in connection state —
         *  REVOKED → disconnected, NEEDS_INTERACTION → AUTH_REQUIRED.
         *  Zero retries. */
        data class AuthFailed(val kind: GmailAuthFailure) : Outcome
    }

    private class RetryExit : Exception()
    private class AbortExit : Exception()
    private class AuthExit(val kind: GmailAuthFailure) : Exception()

    private var processed = 0
    private var replayed = 0
    private var account: String = ""
    private var accountKey: String = ""
    private var session: String = ""

    suspend fun run(): Outcome {
        val acc = connection.account
        val sess = connection.session
        if (acc == null || sess == null || !connection.connected) {
            return Outcome.NotConnected
        }
        account = acc
        session = sess
        accountKey = GmailSyncStore.accountKey(acc)
        processed = 0
        replayed = 0
        return try {
            val cursor = store.cursor(accountKey)
            if (cursor == null) bootstrap() else incremental(cursor)
            reprocessObserved()
            Outcome.Synced(processed, replayed)
        } catch (e: RetryExit) {
            Outcome.Retry
        } catch (e: AbortExit) {
            Outcome.Aborted
        } catch (e: AuthExit) {
            // REST-level failures (e.g. persistent 401 after renewal)
            // never reached ensureToken — move the connection state
            // here (§5.2: revoked → disconnected, zero retries). The
            // manager only honours it while THIS run's session still
            // owns the connection — a replaced session is never
            // touched, even if it belongs to the same account.
            connection.reflectAuthFailure(e.kind, account, session)
            Outcome.AuthFailed(e.kind)
        }
    }

    /** Ownership check paired with a durable write under the session
     *  lock: between an in-flight HTTP response and the write, a
     *  disconnect or account switch may have landed — the write only
     *  happens if this run still owns the connection. */
    private suspend fun owned(block: suspend () -> Unit) {
        GmailSessionLock.mutex.withLock {
            ensureStillConnected()
            block()
        }
    }

    // ---------- Bootstrap (§5.1.1) ----------

    private suspend fun bootstrap() {
        var h0 = store.bootstrapH0(accountKey)
        var pageToken = store.bootstrapPage(accountKey)
        if (h0 == null) {
            // H0 BEFORE listing — anything arriving after it is covered
            // by the next incremental.
            h0 = call { api.getProfile(it) }.historyId
            store.setBootstrapH0(accountKey, h0)
        }
        var pages = 0
        do {
            val page = call {
                api.listMessages(it, BOOTSTRAP_QUERY, pageToken)
            }
            page.messages.orEmpty().forEach { ref -> observe(ref.id) }
            pageToken = page.nextPageToken
            // Persist listing progress so a page-capped run resumes
            // instead of restarting (still with the same H0).
            store.setBootstrapPage(accountKey, pageToken)
        } while (pageToken != null && ++pages < MAX_PAGES_PER_RUN)
        if (pageToken == null) {
            owned {
                store.clearBootstrap(accountKey)
                store.setCursor(accountKey, h0)
            }
            Log.i(TAG, "bootstrap done account=$accountKey cursor=H0")
        }
    }

    private fun bootstrapQuery(): String {
        val after = DateTimeFormatter.ofPattern("yyyy/MM/dd")
            .withZone(ZoneOffset.UTC)
            .format(Instant.ofEpochMilli(nowMs() - WINDOW_MS))
        return MailSender.KNOWN_DOMAINS.joinToString(" OR ") {
            "from:$it"
        } + " after:$after"
    }

    private val BOOTSTRAP_QUERY: String get() = bootstrapQuery()

    // ---------- Incremental (§5.1.3-5) ----------

    private suspend fun incremental(cursor: String) {
        var pageToken: String? = null
        var newCursor = cursor
        val candidates = LinkedHashSet<String>()
        do {
            val page = try {
                call { api.listHistory(it, cursor, pageToken) }
            } catch (e: GmailApiException) {
                // 404 = cursor expired (~1 week validity): bounded
                // bootstrap, never a full mailbox re-read (§3.7).
                if (e.httpCode == 404) return bootstrap()
                throw e
            }
            page.history.orEmpty().forEach { rec ->
                rec.messagesAdded.orEmpty().forEach { candidates += it.message.id }
                rec.labelsRemoved.orEmpty().forEach { lr ->
                    // Restoring SPAM/TRASH re-admits the message; its
                    // CURRENT labels are checked at fetch time (§5.1.4).
                    if (lr.labelIds.orEmpty().any { it in FILTERED_LABELS }) {
                        candidates += lr.message.id
                    }
                }
            }
            newCursor = page.historyId
            pageToken = page.nextPageToken
        } while (pageToken != null)

        candidates.forEach { observe(it) }

        // Conservative cursor: only after durable processing, and only
        // if this run still owns the connection (§5.1.5 + race guard).
        owned { store.setCursor(accountKey, newCursor) }
    }

    // ---------- Per-message observation ----------

    private suspend fun observe(messageId: String) {
        ensureStillConnected()
        val msg = try {
            call { api.getMessage(it, messageId) }
        } catch (e: GmailApiException) {
            if (e.httpCode == 404) return // deleted between list and get
            throw e
        }
        val postTime = msg.internalDate?.toLongOrNull() ?: nowMs()
        // Scope filter first: SPAM/TRASH labels are checked on the
        // CURRENT message state — the same path covers messagesAdded
        // arriving in spam and labelRemoved messages still filtered.
        if (msg.labelIds.orEmpty().any { it in FILTERED_LABELS }) {
            if (MailSender.isKnownSender(
                    MailSender.fromDomain(msg.header("From").firstOrNull())
                )
            ) {
                record(messageId, postTime, observed = false,
                    reason = GmailCapture.REASON_FILTERED_LABEL)
            }
            return
        }
        when (MailSender.verdict(msg)) {
            MailSender.Verdict.OUT_OF_SCOPE -> Unit // not ours: no row
            MailSender.Verdict.UNVERIFIED ->
                record(messageId, postTime, observed = false,
                    reason = GmailCapture.REASON_UNVERIFIED)
            // GMAIL-01c: a consistent sender only authorises the FULL
            // fetch and the review/proposal pipeline — never any
            // financial effect (§4.5: the heuristic is not proof of
            // transaction identity).
            MailSender.Verdict.CONSISTENT -> processFull(messageId)
        }
    }

    /** GMAIL-01c: FULL fetch + parse + durable review/proposal
     *  persistence — zero financial effects, all writes inside the
     *  session-ownership guard. */
    private suspend fun processFull(messageId: String) {
        ensureStillConnected()
        val full = try {
            call { api.getMessageFull(it, messageId) }
        } catch (e: GmailApiException) {
            if (e.httpCode == 404) return // deleted between list and get
            throw e
        }
        var outcome: GmailCapture.Result? = null
        owned {
            outcome = capture.process(accountKey, full)
        }
        when (outcome) {
            GmailCapture.Result.Replayed -> replayed++
            else -> processed++
        }
        // §5.2 logging: outcome + opaque id only — never content.
        Log.d(TAG, "event processed account=$accountKey msg=$messageId " +
                "result=${outcome?.javaClass?.simpleName}")
    }

    /**
     * GMAIL-01c upgrade path (§7): messages recorded in 01b
     * observation mode (`outcome=observed`) were never parsed. On
     * every sync they are re-evaluated through the FULL pipeline —
     * dedupe inside `process` makes it idempotent, and keys that
     * already carry a PROCESSED row are skipped here so the API cost
     * is paid at most once per message.
     */
    private suspend fun reprocessObserved() {
        capture.observedPendingReprocess(accountKey).forEach { messageId ->
            ensureStillConnected()
            observe(messageId)
        }
    }

    private suspend fun record(
        messageId: String,
        postTime: Long,
        observed: Boolean,
        reason: String
    ) {
        var replay = false
        // Session-lock: a disconnect/switch landing during the in-flight
        // fetch must not let this stale run write afterwards.
        owned {
            replay = capture.record(
                accountKey, messageId, postTime, observed, reason
            ) == GmailCapture.Result.Replayed
        }
        if (replay) replayed++ else processed++
        // §5.2 logging: outcome + opaque id only — never content.
        Log.d(TAG, "event ${if (observed) "observed" else "discarded"} " +
                "account=$accountKey msg=$messageId reason=$reason")
    }

    // ---------- Auth + race plumbing ----------

    private fun ensureStillConnected() {
        // Session identity — not the email — owns the connection:
        // disconnect → reconnect of the SAME account mints a new
        // session, and this run must abort exactly like a switch.
        if (!connection.connected || connection.account != account ||
            connection.session != session
        ) {
            throw AbortExit()
        }
    }

    /** Fresh access token via Play Services (renews transparently).
     *  State transitions for revoked/needs-consent already happened
     *  inside `accessToken()` — scoped to this run's account. */
    private suspend fun token(): String {
        // Cheap pre-check before touching Play Services: a stale run
        // must not even authorize for — let alone mark — a session
        // that replaced it.
        ensureStillConnected()
        return when (val r = tokenResult()) {
            is GmailTokenResult.Ok -> r.token
            is GmailTokenResult.Failure -> when (r.kind) {
                GmailAuthFailure.TRANSIENT,
                GmailAuthFailure.TOKEN_EXPIRED -> throw RetryExit()
                GmailAuthFailure.REVOKED,
                GmailAuthFailure.NEEDS_INTERACTION,
                GmailAuthFailure.UNKNOWN -> throw AuthExit(r.kind)
            }
        }
    }

    private suspend fun tokenResult(): GmailTokenResult = try {
        connection.accessToken(account, session)
    } catch (ce: kotlinx.coroutines.CancellationException) {
        // Never swallowed: the worker's cancellation must propagate so
        // the run actually stops instead of retrying a dead coroutine.
        throw ce
    } catch (e: Exception) {
        GmailTokenResult.Failure(GmailAuthFailure.TRANSIENT)
    }

    /** Executes an API call with the §5.2 401 policy: on TOKEN_EXPIRED
     *  drop the cached token, renew once and retry; a second 401 means
     *  the grant is dead → REVOKED → disconnected, zero retries. */
    private suspend fun <T> call(block: suspend (String) -> T): T {
        var token = token()
        try {
            return block(token)
        } catch (e: GmailApiException) {
            if (e.httpCode != 401) throw mapApi(e)
        }
        connection.invalidateToken(token)
        token = token()
        try {
            return block(token)
        } catch (e: GmailApiException) {
            throw if (e.httpCode == 401) AuthExit(GmailAuthFailure.REVOKED)
            else mapApi(e)
        }
    }

    private fun mapApi(e: GmailApiException): Exception {
        Log.w(TAG, "api error code=${e.httpCode ?: "net"}")
        return when {
            e.httpCode == null -> RetryExit() // IOException transport
            e.httpCode == 429 || e.httpCode >= 500 -> RetryExit()
            e.httpCode == 404 -> e // callers special-case it
            // Other 4xx (400/403): not retryable — surface as UNKNOWN.
            else -> AuthExit(GmailAuthFailure.UNKNOWN)
        }
    }

    companion object {
        private const val TAG = "GmailSync"
        private const val WINDOW_MS = 30L * 86_400_000L
        private const val MAX_PAGES_PER_RUN = 10
        private val FILTERED_LABELS = setOf("SPAM", "TRASH")
    }
}

/**
 * Process-wide session lock: pairs an ownership check with its durable
 * write so a disconnect or account switch can never interleave between
 * them. Lock order is always `GmailSessionLock` → `captureMutex`;
 * the connection manager takes it for local disconnect/revoke/auth
 * mutations, the sync engine around every record and cursor write.
 */
internal object GmailSessionLock {
    val mutex = Mutex()
}

/** What the sync engine needs from the connection owner — implemented
 *  by [GmailConnectionManager], trivially fakeable in tests. */
interface GmailConnectionSource {
    val account: String?
    val connected: Boolean

    /** Durable identity of the current connection session — a fresh
     *  random id per connect (even for the same account), null while
     *  disconnected. The session — not the email — is what a sync run
     *  belongs to. */
    val session: String?

    /** Token for the session owned by [forAccount]+[forSession].
     *  Implementations must refuse to authorize and refuse state moves
     *  when the stored session no longer matches — a stale run can
     *  never mark AUTH_REQUIRED or revoked for a session that replaced
     *  it, even if the account is the same. */
    suspend fun accessToken(forAccount: String, forSession: String): GmailTokenResult
    suspend fun invalidateToken(token: String)

    /** Reflects a terminal auth failure detected by the REST layer
     *  (persistent 401 → REVOKED, consent required → NEEDS_INTERACTION)
     *  into the durable connection state — only while the
     *  [forAccount]+[forSession] pair still owns the session.
     *  Idempotent. */
    suspend fun reflectAuthFailure(
        kind: GmailAuthFailure,
        forAccount: String,
        forSession: String
    )
}

/**
 * Per-account cursor + bootstrap resume state. Keys are namespaced by
 * an opaque hash of the account identifier — the email itself never
 * lands in the key space and two accounts can never share a cursor.
 */
class GmailSyncStore(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    )

    fun cursor(accKey: String): String? =
        prefs.getString("history_cursor:$accKey", null)

    fun setCursor(accKey: String, v: String) {
        prefs.edit().putString("history_cursor:$accKey", v).apply()
    }

    fun bootstrapH0(accKey: String): String? =
        prefs.getString("bootstrap_h0:$accKey", null)

    fun setBootstrapH0(accKey: String, v: String) {
        prefs.edit().putString("bootstrap_h0:$accKey", v).apply()
    }

    fun bootstrapPage(accKey: String): String? =
        prefs.getString("bootstrap_page:$accKey", null)

    fun setBootstrapPage(accKey: String, v: String?) {
        if (v == null) {
            prefs.edit().remove("bootstrap_page:$accKey").apply()
        } else {
            prefs.edit().putString("bootstrap_page:$accKey", v).apply()
        }
    }

    fun clearBootstrap(accKey: String) {
        prefs.edit()
            .remove("bootstrap_h0:$accKey")
            .remove("bootstrap_page:$accKey")
            .apply()
    }

    /** Drops every sync key owned by [accKey] — called on
     *  disconnect/revoke for THAT account only. */
    fun clearAccount(accKey: String) {
        prefs.edit()
            .remove("history_cursor:$accKey")
            .apply()
        clearBootstrap(accKey)
    }

    companion object {
        const val PREFS = "gmail_sync"

        /** Opaque per-account key (`{idCuenta}` in the design): a
         *  truncated SHA-256 of the account identifier. Stable per
         *  account, never the email in clear. */
        fun accountKey(account: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(account.lowercase().toByteArray())
            return digest.joinToString("") { "%02x".format(it) }.take(16)
        }
    }
}
