package com.spentia.app.data.remote

import com.spentia.app.data.local.entity.FxRateEntity
import com.spentia.app.data.repository.FxRateRepository
import retrofit2.http.GET
import retrofit2.http.Query
import java.time.LocalDate

/**
 * Frankfurter v2 (FX-01). `providers=ecb` is passed on EVERY request —
 * the blended feed is never used. Only the requested date, base and
 * quote symbols leave the device; no amounts, merchants or keys.
 *
 * Real v2 contract (verified against api.frankfurter.dev): a JSON
 * ARRAY of rate objects, one per requested quote —
 *   [{"date":"2026-12-11","base":"EUR","quote":"GBP","rate":0.83505},…]
 * `date` is the ECB observation date actually used — weekends and
 * holidays carry the last published business day. The LATEST
 * publication is the same `/rates` resource WITHOUT a `date` param;
 * there is no `/rates/latest` endpoint.
 */
interface FrankfurterApi {

    @GET("rates")
    suspend fun rates(
        @Query("base") base: String = "EUR",
        @Query("quotes") quotes: String = "USD,GBP",
        @Query("date") date: String?,
        @Query("providers") providers: String = "ecb"
    ): List<RateEntry>

    /** One row of the v2 array response. */
    data class RateEntry(
        val date: String?,
        val base: String?,
        val quote: String?,
        val rate: Double?
    )
}

/**
 * Contract validation (FX-01 audit r1): every entry must carry the
 * fixed EUR base, a supported quote, an ISO effective date and a
 * positive finite rate. Duplicate quotes or malformed entries fail the
 * whole response — a corrupt payload can never fabricate a rate, it
 * just stays Missing.
 *
 * One request returns ONE ECB publication: every quote must carry the
 * SAME observation date. A response mixing effective dates is
 * incoherent and rejected atomically (FX-01 audit r3) — taking the
 * earliest would silently persist one quote under another quote's
 * date, and a future effective date could slip in for the others.
 */
fun List<FrankfurterApi.RateEntry>.toFetchResult(): FxRateRepository.FetchResult {
    require(isNotEmpty()) { "empty rate list" }
    val rates = mutableMapOf<String, Double>()
    val dates = mutableSetOf<String>()
    for (e in this) {
        check(e.base == FxRateEntity.BASE) { "unexpected base '${e.base}'" }
        val quote = e.quote ?: throw IllegalStateException("missing quote")
        check(quote in FxRateEntity.QUOTES) { "unsupported quote '$quote'" }
        check(rates.put(quote, checkRate(e.rate)) == null) {
            "duplicate quote '$quote'"
        }
        val date = e.date ?: throw IllegalStateException("missing date")
        LocalDate.parse(date) // throws on malformed dates
        dates += date
    }
    check(dates.size == 1) {
        "inconsistent effective dates $dates — one ECB publication " +
            "carries one observation date for every quote"
    }
    return FxRateRepository.FetchResult(
        effectiveDate = dates.single(),
        rates = rates
    )
}

private fun checkRate(rate: Double?): Double {
    val r = rate ?: throw IllegalStateException("missing rate")
    check(r.isFinite() && r > 0.0) { "invalid rate $r" }
    return r
}
