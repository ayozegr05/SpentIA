package com.spentia.app.core

import android.content.Context
import androidx.room.withTransaction
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.local.entity.isSpendOffset
import com.spentia.app.data.parser.TrCsvParser
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.SettingsRepository
import java.text.Normalizer
import java.time.LocalDate
import java.util.Calendar

/**
 * CSV-01: review-assisted import of a Trade Republic account-activity
 * CSV. The parser ([TrCsvParser]) yields typed rows; this object
 * classifies them, matches them against stored movements and commits
 * the user's selection — never silently:
 *
 * - Classification uses ONLY structured evidence: the `type` column
 *   and the sign of `amount`. Negative card transactions are suggested
 *   expenses; POSITIVE card rows are ambiguous (probable refund) and
 *   always need an explicit user choice. Transfers, investments
 *   (`BUY`), Saveback/Stockperk benefits and unknown types are never
 *   auto-converted: they land in [Bucket.EXCLUDED] / [Bucket.UNPARSED]
 *   with a reason, reactivable only by an explicit type choice.
 * - Identity for idempotency is `sourcePackage + externalId`
 *   (`transaction_id`): reimporting the same file marks every row
 *   ALREADY_IMPORTED — including two legitimate rows sharing merchant,
 *   amount and date. No fuzzy matching decides reimports.
 * - Matching against notification-captured movements is a separate,
 *   non-destructive check (amount + currency + date window + merchant
 *   tokens): rows are presented as "ya registrado" / "posible
 *   duplicado"; nothing is merged, deleted or modified — DEDUP-01c
 *   is out of scope.
 * - The commit is a single Room transaction inside
 *   [BackupManager-exclusiveOp]-style serialization handled by the
 *   caller; partial batches are impossible (rollback).
 *
 * Amount discipline (FX-01): `amount`/`currency` is the posted account
 * amount (EUR) and becomes [ExpenseEntity.amountCents]. The optional
 * `original_amount`/`original_currency` context is stored in the
 * dedicated columns and is NEVER summed or re-converted.
 */
object TrCsvImport {

    /** Provenance marker for CSV-imported rows: honest, not a real
     *  package — notification dedup never confuses it with a bank app. */
    const val SOURCE_PACKAGE = "traderepublic-csv"

    private val CARD_TYPES = setOf(
        "CARD_TRANSACTION", "CARD_TRANSACTION_INTERNATIONAL"
    )
    private val EXCLUDED_TYPES = mapOf(
        "TRANSFER_INSTANT_INBOUND" to "transferencia recibida entre cuentas",
        "TRANSFER_INSTANT_OUTBOUND" to "transferencia enviada entre cuentas",
        "TRANSFER_INBOUND" to "transferencia recibida entre cuentas",
        "TRANSFER_OUTBOUND" to "transferencia enviada entre cuentas",
        "BUY" to "compra de valor (inversión)",
        "BENEFITS_SAVEBACK" to "beneficio Saveback",
        "STOCKPERK" to "beneficio Stockperk"
    )

    /** Merchant/context text the import keeps as evidence — the row's
     *  own description, never the whole file nor counterparty data. */
    private const val MAX_EVIDENCE_CHARS = 200

    /** Same-day merchant match ⇒ REGISTERED; a wider date gap or
     *  weaker match ⇒ POSSIBLE. */
    private const val DUP_WINDOW_DAYS = 2

    enum class Bucket {
        /** Suggested importable movement (expense or income). */
        NEW,

        /** Positive card amount: probable refund — needs explicit type. */
        NEEDS_TYPE,

        /** transaction_id already present → reimport recognised. */
        ALREADY_IMPORTED,

        /** Same day+amount+currency+merchant match exists → "ya registrado". */
        DUP_EXACT,

        /** Plausible match in a wider window → "posible duplicado". */
        DUP_POSSIBLE,

        /** Interpreted type intentionally not imported (transfers,
         *  investments, benefits); reactivable only by explicit choice. */
        EXCLUDED,

        /** Unknown type or uninterpretable row — always reported. */
        UNPARSED
    }

    /** Per-row review item. [type]/[categoryId]/[selected] are the
     *  user-editable decision state. */
    data class Candidate(
        val row: TrCsvParser.Row,
        var bucket: Bucket,
        var type: String?,
        var categoryId: Long?,
        var selected: Boolean,
        val matched: ExpenseEntity?,
        val reason: String?,
        val suggestedCategoryId: Long?
    )

    /** The user's final decision for one row. */
    data class Selection(
        val row: TrCsvParser.Row,
        val type: String,
        val categoryId: Long?
    )

    /**
     * Result of a transacted commit: the rows actually stored plus
     * the externalIds skipped because they already existed (a stale
     * review, or a stored row outside the analysed date window).
     * Every selected row is accounted for — a skip is reported, never
     * a silent drop.
     */
    data class CommitResult(
        val inserted: List<ExpenseEntity>,
        val skippedExternalIds: List<String>
    )

    /** Batch outcome summary — every row accounted for. */
    data class Summary(
        val imported: Int,
        val alreadyImported: Int,
        /** Selections the commit recognised as already existing —
         *  shown so the summary explains where they went. */
        val commitSkipped: List<String>,
        val dupSkipped: Int,
        val excluded: Int,
        val unparsed: Int,
        val unparsedReasons: List<String>
    )

    /**
     * Classify + match every parsed row.
     *
     * [existing] must already be bounded to the file's date window by
     * the caller (getBetween) so the notification-collision scan never
     * walks the whole table. [importedExternalIds] is GLOBAL: source
     * identity cannot depend on the window — a stored CSV row whose
     * date was later edited outside it is still "already imported".
     */
    fun analyze(
        batch: TrCsvParser.Batch,
        existing: List<ExpenseEntity>,
        rules: List<com.spentia.app.data.local.entity.MerchantRuleEntity>,
        importedExternalIds: Set<String>
    ): List<Candidate> {
        val foreign = existing.filter { it.sourcePackage != SOURCE_PACKAGE }
        val dayMs = 86_400_000L

        return batch.rows.map { row ->
            val suggestedCat = suggestCategory(row, rules)
            when {
                row.transactionId in importedExternalIds ->
                    Candidate(row, Bucket.ALREADY_IMPORTED, null, null, false,
                        null, "ya importado (transaction_id)", suggestedCat)

                row.amountCents == 0L ->
                    Candidate(row, Bucket.UNPARSED, null, null, false,
                        null, "importe cero", suggestedCat)

                row.type in CARD_TYPES && row.amountCents < 0 -> {
                    val dup = matchAgainst(row, foreign, dayMs)
                    when (dup?.second) {
                        MatchKind.EXACT -> Candidate(row, Bucket.DUP_EXACT,
                            ExpenseType.EXPENSE, suggestedCat, false, dup.first,
                            "ya registrado: mismo día, importe y comercio", suggestedCat)
                        MatchKind.POSSIBLE -> Candidate(row, Bucket.DUP_POSSIBLE,
                            ExpenseType.EXPENSE, suggestedCat, false, dup.first,
                            "posible duplicado de un movimiento existente", suggestedCat)
                        else -> Candidate(row, Bucket.NEW,
                            ExpenseType.EXPENSE, suggestedCat, true, null,
                            null, suggestedCat)
                    }
                }

                row.type in CARD_TYPES ->
                    Candidate(row, Bucket.NEEDS_TYPE, ExpenseType.REFUND,
                        suggestedCat, false, null,
                        "importe positivo de tarjeta: ¿devolución?", suggestedCat)

                row.type == "INTEREST_PAYMENT" -> when {
                    row.amountCents > 0 -> {
                        val dup = matchAgainst(row, foreign, dayMs)
                        if (dup?.second == MatchKind.EXACT) {
                            Candidate(row, Bucket.DUP_EXACT, ExpenseType.INCOME,
                                suggestedCat, false, dup.first,
                                "ya registrado: mismo día e importe", suggestedCat)
                        } else {
                            Candidate(row, Bucket.NEW, ExpenseType.INCOME,
                                suggestedCat, true, dup?.first,
                                dup?.let { "posible duplicado cercano" },
                                suggestedCat)
                        }
                    }
                    else -> Candidate(row, Bucket.EXCLUDED, null, null, false,
                        null, "interés sin importe positivo", suggestedCat)
                }

                else -> EXCLUDED_TYPES.entries
                    .firstOrNull { (k, _) -> row.type == k || row.type.startsWith(k) }
                    ?.let { (_, why) ->
                        Candidate(row, Bucket.EXCLUDED, null, null, false,
                            null, why, suggestedCat)
                    }
                    ?: Candidate(row, Bucket.UNPARSED, null, null, false,
                        null, "tipo no interpretado: ${row.type}", suggestedCat)
            }
        }
    }

    private enum class MatchKind { EXACT, POSSIBLE }

    /**
     * Non-destructive match against already-stored movements from OTHER
     * sources: same absolute amount and currency are mandatory; same
     * calendar day + shared merchant token ⇒ EXACT; a wider date gap
     * (≤ [DUP_WINDOW_DAYS]) or amount+day match without merchant ⇒
     * POSSIBLE. Never merges — evidence only.
     */
    private fun matchAgainst(
        row: TrCsvParser.Row,
        existing: List<ExpenseEntity>,
        dayMs: Long
    ): Pair<ExpenseEntity, MatchKind>? {
        val cents = kotlin.math.abs(row.amountCents)
        val sameAmount = existing.filter {
            it.amountCents == cents && it.currency == row.currency
        }
        if (sameAmount.isEmpty()) return null
        val rowDay = LocalDate.parse(row.date).toEpochDay()
        val newTokens = tokens(row.name) + tokens(row.description)
        var possible: ExpenseEntity? = null
        for (e in sameAmount) {
            val eDay = java.time.Instant.ofEpochMilli(e.timestamp)
                .atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay()
            val gap = kotlin.math.abs(eDay - rowDay)
            if (gap > DUP_WINDOW_DAYS) continue
            val oldTokens = tokens(e.merchant) + tokens(e.rawText)
            val merchantHit = newTokens.any { it in oldTokens }
            if (gap == 0L && merchantHit) return e to MatchKind.EXACT
            if (possible == null) possible = e
        }
        return possible?.let { it to MatchKind.POSSIBLE }
    }

    private fun normalize(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}"), "")

    private fun tokens(s: String?): Set<String> =
        s?.let { normalize(it) }
            ?.split(Regex("[^\\p{L}0-9]+"))
            ?.filter { t -> t.length >= 3 && t.any(Char::isLetter) }
            ?.toSet()
            ?: emptySet()

    /** Category suggestion via the user's merchant rules — the same
     *  keyword matching PaymentCapture applies to notifications. */
    private fun suggestCategory(
        row: TrCsvParser.Row,
        rules: List<com.spentia.app.data.local.entity.MerchantRuleEntity>
    ): Long? {
        val text = listOfNotNull(row.name, row.description).joinToString(" ")
        return rules.firstOrNull {
            text.contains(it.keyword, ignoreCase = true)
        }?.categoryId
    }

    /**
     * Commit the user's selection in ONE Room transaction: every row is
     * inserted, linked to pending installments and an active trip via
     * the same chain the manual/capture paths use
     * ([InstallmentPlans.linkIfMatches], [TripLinker.autoTripId]).
     * externalId is re-checked inside the transaction so a stale review
     * can never double-import; those skips are RETURNED so the summary
     * can account for them. A failure rolls the whole batch back —
     * no partial import.
     */
    suspend fun commit(
        db: SpentIADatabase,
        selections: List<Selection>
    ): CommitResult = db.withTransaction {
        val recurring = TripLinker.recurringMerchants(db)
        val skipped = mutableListOf<String>()
        val inserted = selections.mapNotNull { sel ->
            val row = sel.row
            // Non-null by parser contract — a row without an id was
            // rejected before it could become a Selection.
            val id = row.transactionId
            // Re-check identity inside the transaction: an import
            // committed since the review was analysed (or a stored
            // row outside its window) is a reported no-op.
            if (db.expenseDao().findByExternalId(SOURCE_PACKAGE, id) != null) {
                skipped += id
                return@mapNotNull null
            }
            var entity = ExpenseEntity(
                amountCents = kotlin.math.abs(row.amountCents),
                currency = row.currency,
                merchant = row.name?.take(40),
                categoryId = sel.categoryId,
                sourcePackage = SOURCE_PACKAGE,
                // Row-level evidence only: the description field. The
                // full CSV, counterparty data and payment references
                // are never stored.
                rawText = row.description?.take(MAX_EVIDENCE_CHARS),
                timestamp = row.timestampMs,
                type = sel.type,
                payMethod = if (row.type in CARD_TYPES) PayMethods.TARJETA else null,
                seenSources = SOURCE_PACKAGE,
                fxDate = row.date,
                originalAmountCents = row.originalAmountCents,
                originalCurrency = row.originalCurrency,
                externalId = id
            )
            // Same write-path normalisation as a manual add: an
            // ineligible tripId never survives the write.
            entity = TripLinker.normalizeNewLink(entity, recurring)
            val stored = entity.copy(id = db.expenseDao().insert(entity))
            var linked = InstallmentPlans.linkIfMatches(db, stored)
            TripLinker.autoTripId(db, linked)?.let { tripId ->
                linked = linked.copy(tripId = tripId)
                db.expenseDao().update(linked)
            }
            linked
        }
        CommitResult(inserted, skipped)
    }

    /**
     * Budget reevaluation for imported movements — mirrors the manual
     * add path: one check per affected (category, month).
     */
    suspend fun reevaluateBudgets(
        context: Context,
        db: SpentIADatabase,
        settings: SettingsRepository,
        fxRates: FxRateRepository,
        items: List<ExpenseEntity>
    ) {
        val groups = mutableMapOf<String, Pair<Long, Long>>()
        for (e in items) {
            if (!(e.countsInTotals() || e.isSpendOffset())) continue
            val cat = e.categoryId ?: continue
            val cal = Calendar.getInstance().apply { timeInMillis = e.timestamp }
            groups.putIfAbsent(
                "$cat/${cal.get(Calendar.YEAR)}/${cal.get(Calendar.MONTH)}",
                cat to e.timestamp
            )
        }
        groups.values.forEach { (cat, ts) ->
            BudgetAlerts.checkCategory(context, db, settings, fxRates, cat, ts)
        }
    }

    /** The date window the caller must bound `existing` to. */
    fun windowFor(batch: TrCsvParser.Batch): Pair<Long, Long>? {
        val min = batch.minDate?.let { LocalDate.parse(it) } ?: return null
        val max = batch.maxDate?.let { LocalDate.parse(it) } ?: return null
        val zone = java.time.ZoneId.systemDefault()
        val from = min.minusDays(DUP_WINDOW_DAYS.toLong())
            .atStartOfDay(zone).toInstant().toEpochMilli()
        val to = max.plusDays(DUP_WINDOW_DAYS.toLong() + 1)
            .atStartOfDay(zone).toInstant().toEpochMilli() - 1
        return from to to
    }
}
