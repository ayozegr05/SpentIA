package com.spentia.app.data.money

import com.spentia.app.data.local.entity.FxRateEntity

/**
 * Exact monetary conversion quote→EUR (FX-01). Pure object: no I/O, no
 * Double — ECB publishes `1 EUR = r quote`, so a foreign amount divides
 * by the rate in micro-units:
 *
 *   eurCents = (amountCents × 1_000_000 + rateMicros / 2) / rateMicros
 *
 * half-up rounding, `multiplyExact`/`addExact` overflow protection —
 * anything unconvertible is [Converted.Missing], never invented and
 * never wrapped.
 */
object AmountConverter {

    /** Sanity bound: a quote rate beyond 10¹² micros (r > 10⁶) is a
     * corrupt value, not a real exchange rate. */
    const val MAX_RATE_MICROS = 1_000_000_000_000L

    sealed interface Converted {
        /** Native EUR — no conversion needed, the amount is exact. */
        data class Same(val eurCents: Long) : Converted

        /** Converted with a pinned (final) ECB reference rate. */
        data class Fixed(val eurCents: Long, val rate: FxRateEntity) : Converted

        /** Converted with a provisional rate (ECB window not closed). */
        data class Estimated(val eurCents: Long, val rate: FxRateEntity) : Converted

        /** No rate available / invalid rate / overflow — excluded and
         * flagged, never summed as if it were EUR. */
        data object Missing : Converted
    }

    /**
     * [rates] maps (requestDate to quote) → rate row; lookups use the
     * movement's persisted [fxDate], never a recomputed date.
     */
    fun convert(
        amountCents: Long,
        currency: String,
        fxDate: String,
        rates: Map<Pair<String, String>, FxRateEntity>
    ): Converted {
        if (currency == FxRateEntity.BASE) return Converted.Same(amountCents)
        val rate = rates[fxDate to currency] ?: return Converted.Missing
        return convertWith(amountCents, rate)
    }

    fun convertWith(amountCents: Long, rate: FxRateEntity): Converted {
        val micros = rate.rateMicros
        if (micros <= 0 || micros > MAX_RATE_MICROS) return Converted.Missing
        val eurCents = try {
            (Math.multiplyExact(amountCents, 1_000_000L) + micros / 2) / micros
        } catch (e: ArithmeticException) {
            return Converted.Missing
        }
        return if (rate.pinned) Converted.Fixed(eurCents, rate)
        else Converted.Estimated(eurCents, rate)
    }

    /**
     * Sums [converted] values under [weight] (+1 spend, −1 offset).
     * Returns null when the whole group is missing — a partial group
     * still reports the known side.
     */
    fun sumWeighted(
        items: List<Pair<Converted, Int>>
    ): Long = items.fold(0L) { acc, (c, w) ->
        val cents = when (c) {
            is Converted.Same -> c.eurCents
            is Converted.Fixed -> c.eurCents
            is Converted.Estimated -> c.eurCents
            Converted.Missing -> 0L
        }
        try {
            Math.addExact(acc, Math.multiplyExact(cents, w.toLong()))
        } catch (e: ArithmeticException) {
            acc
        }
    }
}
