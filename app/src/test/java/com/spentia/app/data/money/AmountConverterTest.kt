package com.spentia.app.data.money

import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.FxRateEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FX-01 regression suite for exact quote→EUR conversion: half-up
 * integer rounding, Missing semantics and the net/gross/income
 * aggregate semantics of the four movement types. Pure unit tests —
 * no DB, no network.
 */
class AmountConverterTest {

    private fun rate(
        date: String = "2026-01-10",
        quote: String = "USD",
        micros: Long = 1_080_000, // 1 EUR = 1.08 USD
        pinned: Boolean = true
    ) = FxRateEntity(
        requestDate = date, effectiveDate = date, base = "EUR",
        quote = quote, rateMicros = micros, source = "ecb@frankfurter",
        pinned = pinned, fetchedAt = 0
    )

    // ---------- conversion math ----------

    @Test
    fun `EUR amount is Same and exact`() {
        val c = AmountConverter.convert(1_234, "EUR", "2026-01-10", emptyMap())
        assertEquals(AmountConverter.Converted.Same(1_234), c)
    }

    @Test
    fun `USD with pinned rate divides by rateMicros, half-up`() {
        val r = rate()
        // 100 USD-cents / 1.08 = 92.5925… EUR-cents → 93 half-up.
        val c = AmountConverter.convert(
            100, "USD", "2026-01-10", mapOf("2026-01-10" to "USD" to r)
        )
        assertEquals(AmountConverter.Converted.Fixed(93, r), c)
    }

    @Test
    fun `provisional rate yields Estimated`() {
        val r = rate(pinned = false)
        val c = AmountConverter.convert(
            100, "USD", "2026-01-10", mapOf("2026-01-10" to "USD" to r)
        )
        assertTrue(c is AmountConverter.Converted.Estimated)
    }

    @Test
    fun `missing rate yields Missing, never zero`() {
        assertEquals(
            AmountConverter.Converted.Missing,
            AmountConverter.convert(100, "USD", "2026-01-10", emptyMap())
        )
    }

    @Test
    fun `zero negative and absurd rates are rejected`() {
        listOf(0L, -5L, AmountConverter.MAX_RATE_MICROS + 1).forEach { m ->
            assertEquals(
                AmountConverter.Converted.Missing,
                AmountConverter.convertWith(100, rate(micros = m))
            )
        }
    }

    @Test
    fun `overflow yields Missing, never wraps`() {
        // amountCents * 1e6 overflows Long → Missing, not a wrapped value.
        assertEquals(
            AmountConverter.Converted.Missing,
            AmountConverter.convertWith(Long.MAX_VALUE / 2, rate())
        )
    }

    @Test
    fun `lookup uses the persisted fxDate, not the timestamp`() {
        val r = rate(date = "2026-01-09")
        val rates = mapOf("2026-01-09" to "USD" to r)
        assertTrue(
            AmountConverter.convert(100, "USD", "2026-01-09", rates)
                is AmountConverter.Converted.Fixed
        )
        assertEquals(
            AmountConverter.Converted.Missing,
            AmountConverter.convert(100, "USD", "2026-01-10", rates)
        )
    }

    // ---------- aggregate semantics ----------

    private fun exp(
        cents: Long,
        type: String,
        currency: String = "EUR",
        fxDate: String = "2026-01-10",
        chargeState: String? = null
    ) = ExpenseEntity(
        amountCents = cents, currency = currency, sourcePackage = "t",
        merchant = null, categoryId = null, rawText = null,
        timestamp = 0, type = type, chargeState = chargeState, fxDate = fxDate
    )

    @Test
    fun `net spend subtracts REFUND and REIMBURSEMENT, never INCOME`() {
        val list = listOf(
            exp(9_000, "EXPENSE"),
            exp(3_000, "REFUND"),
            exp(3_000, "REIMBURSEMENT"),
            exp(50_000, "INCOME")
        )
        // 90 € − 30 € − 30 € = 30 €; income never touches the base.
        assertEquals(3_000L, list.convertedNet(emptyMap()).knownCents)
        assertEquals(9_000L, list.convertedGross(emptyMap()).knownCents)
        assertEquals(50_000L, list.convertedIncome(emptyMap()).knownCents)
    }

    @Test
    fun `holds and released rows never enter any aggregate`() {
        val list = listOf(
            exp(9_000, "EXPENSE", chargeState = "PENDING"),
            exp(9_000, "EXPENSE", chargeState = "RELEASED"),
            exp(3_000, "REFUND", chargeState = "PENDING")
        )
        assertEquals(0L, list.convertedNet(emptyMap()).knownCents)
        assertEquals(0L, list.convertedGross(emptyMap()).knownCents)
    }

    @Test
    fun `missing foreign amounts are excluded and counted per currency`() {
        val list = listOf(
            exp(9_000, "EXPENSE"),
            exp(5_000, "EXPENSE", currency = "USD"),
            exp(1_000, "REFUND", currency = "GBP", fxDate = "2026-01-11")
        )
        val t = list.convertedNet(emptyMap())
        assertEquals(9_000L, t.knownCents)
        assertEquals(2, t.missingCount)
        assertEquals(1, t.missingOffsets)
        assertEquals(5_000L, t.missingByCurrency["USD"])
        assertEquals(1_000L, t.missingByCurrency["GBP"])
        assertFalse(t.complete)
    }

    @Test
    fun `presentation rule marks exact, estimated and partial`() {
        val eurOnly = listOf(exp(100, "EXPENSE")).convertedNet(emptyMap())
        assertEquals("100,00", eurOnly.display { "100,00" })
        assertFalse(eurOnly.hasConverted)

        val rates = mapOf("2026-01-10" to "USD" to rate())
        val withUsd = listOf(
            exp(100, "EXPENSE"), exp(200, "EXPENSE", currency = "USD")
        ).convertedNet(rates)
        assertTrue(withUsd.hasConverted)
        assertTrue(withUsd.display { "285,00" }.startsWith("≈ "))

        val partial = listOf(
            exp(100, "EXPENSE"), exp(200, "EXPENSE", currency = "GBP", fxDate = "2026-01-12")
        ).convertedNet(rates)
        assertEquals("≈ 100,00 (1 sin tipo)", partial.display { "100,00" })
    }
}
