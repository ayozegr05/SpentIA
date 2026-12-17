package com.spentia.app.core

import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ChargeState
import com.spentia.app.data.local.entity.ExpenseEntity
import java.text.Normalizer

/**
 * Authorization-hold patterns backed by GENUINE notification evidence
 * (DEDUP-01b). Each entry is a declarative predicate identifying a
 * probable pre-authorization hold of a specific merchant + bank.
 *
 * Adding a new hold pattern requires real notification samples and
 * owner approval — this is intentionally NOT a generic rule engine:
 * there is no amount+time+merchant fuzzy matching outside registered
 * patterns, and nothing here mutates rows on its own.
 */
object HoldPatterns {

    data class HoldPattern(
        val sourcePackage: String,
        val merchantToken: String,
        val holdAmountCents: Long,
        val currency: String,
        /** Max age of the hold for an adjustment/release to associate. */
        val windowMs: Long
    )

    /**
     * Plenergy self-service pre-pay via Trade Republic (owner-confirmed
     * Dec 11): TR notifies "Gastaste 150,00 € en Plenergy." (the hold)
     * and minutes later "Tu pago se ha ajustado a 38,03 €." (settlement).
     * Accepted residual risk: a genuine €150 Plenergy purchase without
     * a hold also marks PENDING and auto-settles at [HOLD_TIMEOUT_MS].
     */
    private val PATTERNS = listOf(
        HoldPattern(
            sourcePackage = "de.traderepublic.app",
            merchantToken = "plenergy",
            holdAmountCents = 15_000L,
            currency = "EUR",
            windowMs = 15 * 60_000L
        )
    )

    /**
     * A pending hold whose bank produced no adjustment or release for
     * this long is promoted to settled at the next startup maintenance.
     * A timeout-promoted hold is NOT a bank-confirmed settlement — it
     * is the documented fallback so reserved money does not stay
     * hidden from real spending totals forever.
     */
    const val HOLD_TIMEOUT_MS = 48L * 60 * 60 * 1000

    private fun normalize(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}"), "")

    /**
     * The pattern this expense matches as a probable hold, or null.
     * Requires source + merchant token + exact hold amount + currency.
     */
    fun matches(e: ExpenseEntity): HoldPattern? =
        PATTERNS.firstOrNull { p ->
            e.sourcePackage == p.sourcePackage &&
                e.amountCents == p.holdAmountCents &&
                e.currency == p.currency &&
                e.merchant != null &&
                normalize(e.merchant).contains(p.merchantToken)
        }

    /** Same pattern check against the candidate's stored raw text too:
     * a merged row (bank + Wallet) may carry the merchant only in the
     * notification text. */
    fun matchesDeep(e: ExpenseEntity): HoldPattern? =
        matches(e) ?: PATTERNS.firstOrNull { p ->
            e.sourcePackage == p.sourcePackage &&
                e.amountCents == p.holdAmountCents &&
                e.currency == p.currency &&
                e.rawText != null &&
                normalize(e.rawText).contains(p.merchantToken)
        }

    /** Promote stale PENDING holds to settled (startup maintenance). */
    suspend fun settleStaleHolds(db: SpentIADatabase): Int =
        db.expenseDao().settleStaleHolds(
            System.currentTimeMillis() - HOLD_TIMEOUT_MS
        )
}
