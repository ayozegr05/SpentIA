package com.spentia.app.data.repository

import com.spentia.app.data.local.dao.FxRateDao
import com.spentia.app.data.local.entity.FxRateEntity
import com.spentia.app.data.money.AmountConverter
import com.spentia.app.data.money.FxRateMap
import com.spentia.app.data.remote.FrankfurterApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToLong

/**
 * Persistent historical FX cache (FX-01).
 *
 * - Cache-first: every aggregation reads [ratesFor]; only missing
 *   requestDates hit the provider, ONE call per date returning all
 *   quotes, with in-flight coalescing.
 * - Pinning: a row is `pinned` only when the provider response itself
 *   proves the date is settled (`effectiveDate == requestDate` or a
 *   later ECB publication already exists). A calendar day rolling over
 *   NEVER pins a rate.
 * - Provisional rows are re-resolved once per session per key on the
 *   documented triggers (startup, day rollover handled by ViewModels
 *   re-reading, connectivity restore, backup restore) — never polled.
 * - A pinned row is immutable: provider-side revisions can never
 *   overwrite it (insert-if-absent + provisional-only promotion).
 *
 * The HTTP surface is an injectable [Fetcher] seam so unit tests drive
 * the lifecycle deterministically without network.
 */
@Singleton
class FxRateRepository @Inject constructor(
    private val dao: FxRateDao,
    fetcher: Fetcher? = null
) {

    /** One provider call's answer: the ECB observation date and the
     *  quote values for that request. */
    data class FetchResult(
        val effectiveDate: String,
        val rates: Map<String, Double>
    )

    /** HTTP seam — the only place that can be faked in tests. */
    fun interface Fetcher {
        /** [date] null asks for the latest publication. */
        suspend fun fetch(date: String?): FetchResult
    }

    private val fetcher: Fetcher = fetcher ?: Fetcher {
        throw IllegalStateException("No FX fetcher bound")
    }

    /** Bump feed — every aggregation combine() collects this so a
     *  resolved/pinned rate recomposes the surfaces. */
    private val _changes = MutableStateFlow(0L)
    val changes: StateFlow<Long> = _changes

    private val mutex = Mutex()
    private val inFlight = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** requestDates already fetched (or failed) this session — a key is
     *  never retried in a loop inside one session. */
    private val attemptedThisSession = mutableSetOf<String>()
    private val revalidatedThisSession = mutableSetOf<String>()

    /** Bump after any cache mutation — listeners recompose. */
    private fun bump() {
        _changes.value = _changes.value + 1
    }

    /**
     * Rates for the given requestDates. Returns cached rows and
     * resolves missing dates (one provider call per date, all quotes in
     * the same response). A provider failure leaves the date missing —
     * honest `Missing` downstream, retried next session or trigger.
     */
    suspend fun ratesFor(requestDates: Set<String>): FxRateMap {
        if (requestDates.isEmpty()) return emptyMap()
        val cached = dao.ratesForDates(requestDates.toList())
        val missing = incompleteDates(requestDates, cached)
        missing.forEach { date -> fetchOnce(date) }
        val fresh = if (missing.isEmpty()) cached
        else dao.ratesForDates(requestDates.toList())
        return fresh.associateBy { it.requestDate to it.quote }
    }

    /**
     * Cobertura por (fecha, quote): una fecha con USD pero sin GBP
     * está INCOMPLETA — el hueco se recupera refetcheando la fecha
     * (una llamada trae todos los quotes). Las filas pinned ya
     * persistidas nunca se sobrescriben (insert-if-absent).
     */
    private fun incompleteDates(
        requestDates: Set<String>,
        cached: List<FxRateEntity>
    ): List<String> {
        val covered = cached.groupBy({ it.requestDate }, { it.quote })
        return requestDates.filter { d ->
            covered[d]?.containsAll(FxRateEntity.QUOTES) != true
        }
    }

    /** All pending (non-pinned) requestDates, for revalidation. */
    suspend fun pendingRequestDates(): List<String> = dao.pendingRequestDates()

    /**
     * Re-resolves provisional rows: refetches each pending requestDate
     * once (all quotes in one call) and re-checks the pinning predicate
     * against the fresh latest publication. Provider failure keeps the
     * row provisional. Bounded: once per session per key.
     */
    suspend fun revalidateProvisional() {
        val pending = dao.pendingRequestDates()
            .filter { it !in revalidatedThisSession }
        if (pending.isEmpty()) return
        revalidatedThisSession.addAll(pending)
        pending.forEach { fetchOnce(it, revalidation = true) }
    }

    /**
     * External triggers (FX-01 audit r1): connectivity restoration,
     * day rollover and backup restore reset the session bounds and
     * resolve every needed date again — one pass per event, never
     * polled, and still coalesced per key so there are no duplicate
     * requests.
     */
    suspend fun afterExternalEvent(dates: Set<String>) {
        attemptedThisSession.clear()
        revalidatedThisSession.clear()
        prefetch(dates)
    }

    /**
     * Startup prefetch: resolve every fxDate the stored movements need
     * plus revalidation of provisional rows. Called once per process.
     */
    suspend fun prefetch(dates: Set<String>) {
        val missing = incompleteDates(
            dates, dao.ratesForDates(dates.toList())
        )
        missing.forEach { fetchOnce(it) }
        revalidateProvisional()
    }

    // ---------- internals ----------

    /**
     * Fetches a requestDate (both quotes, one call) and persists the
     * result with the pinning predicate applied. Coalesced per key —
     * concurrent callers share one network round trip.
     */
    private suspend fun fetchOnce(requestDate: String, revalidation: Boolean = false) {
        if (!revalidation && requestDate in attemptedThisSession) return
        if (!revalidation) attemptedThisSession += requestDate
        val (deferred, owner) = mutex.withLock {
            val existing = inFlight[requestDate]
            if (existing != null) {
                existing to false
            } else {
                CompletableDeferred<Unit>()
                    .also { inFlight[requestDate] = it } to true
            }
        }
        if (!owner) {
            deferred.await()
            return
        }
        try {
            doFetch(requestDate)
        } finally {
            mutex.withLock {
                if (inFlight[requestDate] === deferred) {
                    inFlight.remove(requestDate)
                }
            }
            deferred.complete(Unit)
        }
    }

    private suspend fun doFetch(requestDate: String) {
        val result = runCatching {
            withContext(Dispatchers.IO) { fetcher.fetch(requestDate) }
        }.getOrNull() ?: return // failure → stays missing/provisional

        val effective = result.effectiveDate
        if (!isIso(effective) || !isIso(requestDate)) return
        // La fecha efectiva nunca puede ser FUTURA respecto a la
        // solicitada — un proveedor que responda eso es incoherente y
        // la fila no se persiste (consistente con BackupValidator:
        // effectiveDate <= requestDate, FX-01 audit r2).
        if (effective > requestDate) return
        val sanitized = result.rates
            .filterKeys { it in FxRateEntity.QUOTES }
            .mapValues { (_, r) ->
                if (r.isFinite() && r > 0) (r * 1_000_000).roundToLong() else null
            }
        val quotes = sanitized.mapNotNull { (q, micros) -> micros?.let { q to it } }
        if (quotes.isEmpty()) return

        // Latest publication: asked once per fetch to decide pinning.
        val latestDate = runCatching {
            withContext(Dispatchers.IO) { fetcher.fetch(null) }.effectiveDate
        }.getOrNull()?.takeIf { isIso(it) }

        val pinned = effective == requestDate ||
            (latestDate != null && requestDate < latestDate)
        val now = System.currentTimeMillis()
        val rows = quotes.map { (quote, micros) ->
            FxRateEntity(
                requestDate = requestDate,
                effectiveDate = effective,
                base = FxRateEntity.BASE,
                quote = quote,
                rateMicros = micros,
                source = FxRateEntity.SOURCE_ECB,
                pinned = pinned,
                fetchedAt = now
            )
        }
        // Pinned row stays immutable; provisional rows get promoted when
        // this fresh response finally proves the date.
        dao.insertIfAbsent(rows)
        var promoted = 0
        for (row in rows) {
            if (pinned) {
                promoted += dao.promotePinned(
                    row.requestDate, row.base, row.quote,
                    row.effectiveDate, row.rateMicros, row.fetchedAt
                )
            }
        }
        bump()
    }

    private fun isIso(s: String?): Boolean =
        s != null && runCatching { LocalDate.parse(s) }.isSuccess
}
