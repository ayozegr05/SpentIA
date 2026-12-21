package com.spentia.app.data.money

import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.FxRateEntity
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.local.entity.isIncome
import com.spentia.app.data.local.entity.isSpendOffset
import java.time.ZoneId

/**
 * Shared EUR aggregate for every presentation surface (FX-01). An
 * amount converted through an ECB reference rate stays an ESTIMATE even
 * when the rate is pinned — pinning fixes which rate applies, it does
 * not turn a reference rate into the bank's settlement. Only native
 * EUR amounts render unmarked.
 */
data class ConvertedTotals(
    /** EUR cents of everything convertible (signed for net sums). */
    val knownCents: Long,
    /** At least one ECB-derived equivalent inside (Fixed or Estimated). */
    val hasConverted: Boolean,
    /** At least one Estimated (provisional rate) inside. */
    val hasProvisional: Boolean,
    /** Movements with no usable rate — excluded, never invented. */
    val missingCount: Int,
    /** Missing cents grouped by quote currency (original cents). */
    val missingByCurrency: Map<String, Long>,
    /** Foreign-currency spend offsets still Missing — they CAN
     * invalidate a budget crossing (asymmetric deferral rule). */
    val missingOffsets: Int
) {
    /** True when every included movement resolved to an EUR figure. */
    val complete: Boolean get() = missingCount == 0

    companion object {
        val EMPTY = ConvertedTotals(0, false, false, 0, emptyMap(), 0)
    }

    /**
     * The single presentation rule (§5): exact only for native-EUR
     * totals, `≈` for any ECB-derived figure (pinned included), and a
     * partial figure is never presented as definitive.
     */
    fun display(format: (Long) -> String): String {
        val base = format(knownCents)
        return when {
            missingCount > 0 -> "≈ $base ($missingCount sin tipo)"
            hasConverted -> "≈ $base"
            else -> base
        }
    }
}

/** (requestDate, quote) → cached rate row. */
typealias FxRateMap = Map<Pair<String, String>, FxRateEntity>

/** The rate lookup keys a list of movements needs. */
fun List<ExpenseEntity>.fxKeys(
    zone: ZoneId = ZoneId.systemDefault()
): Set<Pair<String, String>> =
    filter { it.currency != FxRateEntity.BASE }
        .mapTo(mutableSetOf()) { FxDates.of(it, zone) to it.currency }

/**
 * Net spending: EXPENSE (+1) minus spend offsets REFUND/REIMBURSEMENT
 * (−1). INCOME and unsettled movements are never in the base.
 */
fun List<ExpenseEntity>.convertedNet(
    rates: FxRateMap,
    zone: ZoneId = ZoneId.systemDefault()
): ConvertedTotals = converted(rates, zone) { e ->
    when {
        e.countsInTotals() -> +1
        e.isSpendOffset() -> -1
        else -> 0
    }
}

/** Gross spending: EXPENSE movements only. */
fun List<ExpenseEntity>.convertedGross(
    rates: FxRateMap,
    zone: ZoneId = ZoneId.systemDefault()
): ConvertedTotals = converted(rates, zone) { e ->
    if (e.countsInTotals()) +1 else 0
}

/** Spend offsets (REFUND/REIMBURSEMENT) as positive magnitudes. */
fun List<ExpenseEntity>.convertedOffsets(
    rates: FxRateMap,
    zone: ZoneId = ZoneId.systemDefault()
): ConvertedTotals = converted(rates, zone) { e ->
    if (e.isSpendOffset()) +1 else 0
}

/** Ordinary income: INCOME only — never netted against spend. */
fun List<ExpenseEntity>.convertedIncome(
    rates: FxRateMap,
    zone: ZoneId = ZoneId.systemDefault()
): ConvertedTotals = converted(rates, zone) { e ->
    if (e.isIncome()) +1 else 0
}

private fun List<ExpenseEntity>.converted(
    rates: FxRateMap,
    zone: ZoneId,
    weight: (ExpenseEntity) -> Int
): ConvertedTotals {
    var known = 0L
    var converted = false
    var provisional = false
    var missing = 0
    var missingOffsets = 0
    val missingByCurrency = mutableMapOf<String, Long>()
    for (e in this) {
        val w = weight(e)
        if (w == 0) continue
        when (val c = AmountConverter.convert(e.amountCents, e.currency, FxDates.of(e, zone), rates)) {
            is AmountConverter.Converted.Same -> known = safeAdd(known, w * c.eurCents)
            is AmountConverter.Converted.Fixed -> {
                known = safeAdd(known, w * c.eurCents); converted = true
            }
            is AmountConverter.Converted.Estimated -> {
                known = safeAdd(known, w * c.eurCents); converted = true; provisional = true
            }
            AmountConverter.Converted.Missing -> {
                missing++
                if (w < 0) missingOffsets++
                missingByCurrency.merge(e.currency, e.amountCents, Long::plus)
            }
        }
    }
    return ConvertedTotals(
        knownCents = known,
        hasConverted = converted,
        hasProvisional = provisional,
        missingCount = missing,
        missingByCurrency = missingByCurrency,
        missingOffsets = missingOffsets
    )
}

private fun safeAdd(a: Long, b: Long): Long = try {
    Math.addExact(a, b)
} catch (e: ArithmeticException) {
    a
}
