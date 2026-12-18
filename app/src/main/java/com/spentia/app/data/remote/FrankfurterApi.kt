package com.spentia.app.data.remote

import retrofit2.http.GET
import retrofit2.http.Query

/**
 * Frankfurter v2 (FX-01). `providers=ecb` is passed on EVERY request —
 * the blended feed is never used. Only the requested date, base and
 * quote symbols leave the device; no amounts, merchants or keys.
 *
 * Response shape (v2):
 *   {"amount":1.0,"base":"EUR","date":"2026-12-11",
 *    "rates":{"USD":1.082,"GBP":0.83505}}
 * where `date` is the ECB observation date actually used — weekends
 * and holidays carry the last published business day.
 */
interface FrankfurterApi {

    @GET("rates")
    suspend fun rates(
        @Query("base") base: String = "EUR",
        @Query("quotes") quotes: String = "USD,GBP",
        @Query("date") date: String,
        @Query("providers") providers: String = "ecb"
    ): RatesResponse

    @GET("rates/latest")
    suspend fun latest(
        @Query("base") base: String = "EUR",
        @Query("quotes") quotes: String = "USD,GBP",
        @Query("providers") providers: String = "ecb"
    ): RatesResponse

    data class RatesResponse(
        val base: String?,
        val date: String?,
        val rates: Map<String, Double>?
    )
}
