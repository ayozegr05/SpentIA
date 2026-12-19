package com.spentia.app.data.local.entity

import androidx.room.Entity

/**
 * Cached ECB reference rate (FX-01), one row per (requestDate, quote).
 *
 * - [requestDate]: the calendar day the movement's fxDate asks for.
 * - [effectiveDate]: the ECB observation date actually returned (<=
 *   requestDate — weekends/holidays carry the last published day).
 * - [rateMicros]: `1 EUR = rate quote` × 1_000_000 — Long only, never
 *   Double, so conversion arithmetic is exact.
 * - [pinned]: the lifecycle flag. True only when the provider response
 *   itself proved the rate for requestDate is definitive (same-day
 *   publication or a later observation already exists). A provisional
 *   row is re-resolved on the documented triggers; a pinned row is
 *   immutable forever — provider-side revisions never overwrite it.
 */
@Entity(tableName = "fx_rates", primaryKeys = ["requestDate", "base", "quote"])
data class FxRateEntity(
    val requestDate: String,
    val effectiveDate: String,
    val base: String,
    val quote: String,
    val rateMicros: Long,
    val source: String,
    val pinned: Boolean,
    val fetchedAt: Long
) {
    companion object {
        const val BASE = "EUR"
        const val SOURCE_ECB = "ecb@frankfurter"
        val QUOTES = setOf("USD", "GBP")
    }
}
