package com.spentia.app.core

import android.content.Context
import androidx.room.withTransaction
import com.google.gson.Gson
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.ReconLinkEntity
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

    /** Trade Republic's app package and the canonical issuer token the
     *  CSV statement implies — every link requires TR-compatible
     *  provenance (RECON-01a). */
    const val TR_PACKAGE = "de.traderepublic.app"
    const val ISSUER_TR = "traderepublic"

    const val LINK_KIND_IMPORT = "import"

    /** RECON-01b: CSV first, notification later — the canonical
     *  expense IS the imported CSV row (it already owns externalId). */
    const val LINK_KIND_CAPTURE = "capture"
    const val MATCH_TIER_STRONG = "STRONG"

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

    /** Per-row review item. [type]/[categoryId]/[selected]/[link] are
     *  the user-editable decision state. [link] marks a verified
     *  STRONG reconciliation: the commit links the CSV row to
     *  [matched] instead of inserting a duplicate — the user can
     *  still force a separate import by clearing it. */
    data class Candidate(
        val row: TrCsvParser.Row,
        var bucket: Bucket,
        var type: String?,
        var categoryId: Long?,
        var selected: Boolean,
        val matched: ExpenseEntity?,
        val reason: String?,
        val suggestedCategoryId: Long?,
        var link: Boolean = false
    )

    /** The user's final decision for one row. [linkExpenseId] asks the
     *  commit to reconcile with that expense instead of importing —
     *  re-verified inside the transaction before anything is linked. */
    data class Selection(
        val row: TrCsvParser.Row,
        val type: String,
        val categoryId: Long?,
        val linkExpenseId: Long? = null
    )

    /** Durable reconciliation state the matcher must honour: txids
     *  already consumed by a link, expenses that already own one and
     *  explicit keep-separate vetoes (txid → expenseId). */
    data class ReconState(
        val linkedTxIds: Set<String> = emptySet(),
        val linkedExpenseIds: Set<Long> = emptySet(),
        val vetoes: Set<Pair<String, Long>> = emptySet()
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
        val skippedExternalIds: List<String>,
        /** Rows reconciled to an existing expense (recon_links). */
        val linked: Int = 0,
        /** Rows whose suggested link failed the in-transaction
         *  re-check — reported, never silently imported nor dropped. */
        val linkSkipped: List<String> = emptyList()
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
        val unparsedReasons: List<String>,
        /** Rows reconciled to an existing movement instead of
         *  imported as duplicates (RECON-01a). */
        val linked: Int = 0,
        /** Suggested links the commit could not re-verify — reported. */
        val linkSkipped: List<String> = emptyList()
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
        importedExternalIds: Set<String>,
        recon: ReconState = ReconState()
    ): List<Candidate> {
        val foreign = existing.filter { it.sourcePackage != SOURCE_PACKAGE }
        val dayMs = 86_400_000L
        // RECON-01a: batch-wide link resolution BEFORE classification —
        // ambiguity is evaluated over the whole lot, from both sides
        // (each row's STRONG candidates AND each expense's claiming
        // rows), never row by row.
        val linkTargets = resolveLinks(batch.rows, foreign, recon)

        return batch.rows.map { row ->
            val suggestedCat = suggestCategory(row, rules)
            val linkTo = linkTargets[row.transactionId]
            when {
                row.transactionId in importedExternalIds ||
                    row.transactionId in recon.linkedTxIds ->
                    Candidate(row, Bucket.ALREADY_IMPORTED, null, null, false,
                        null, "ya importado (transaction_id)", suggestedCat)

                // STRONG link verified over the whole batch: suggested
                // and pre-marked — the review can still force import
                // (clear link) or skip the row entirely.
                linkTo != null && row.type in CARD_TYPES && row.amountCents < 0 ->
                    Candidate(row, Bucket.DUP_EXACT,
                        ExpenseType.EXPENSE, suggestedCat, true, linkTo,
                        "coincidencia segura: se enlazará con el movimiento existente",
                        suggestedCat, link = true)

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

    // ---------- RECON-01a: CSV ↔ notification reconciliation ----------

    /**
     * Batch-wide link resolution (approved design): for every
     * card-negative row, compute its STRONG expenses; for every
     * expense, the rows claiming it. A link is allowed only for a
     * truly unique candidate or an exactly balanced twin group
     * (N indistinguishable rows ↔ N indistinguishable expenses, paired
     * deterministically). Any disequilibrium — one expense claimed by
     * two identical rows, a single merely-plausible candidate — leaves
     * the row for the review without linking.
     *
     * Returns transactionId → the expense the row may link to.
     */
    private fun resolveLinks(
        rows: List<TrCsvParser.Row>,
        foreign: List<ExpenseEntity>,
        recon: ReconState
    ): Map<String, ExpenseEntity> {
        val linkable = rows.filter {
            it.type in CARD_TYPES && it.amountCents < 0 &&
                it.transactionId !in recon.linkedTxIds
        }
        if (linkable.isEmpty()) return emptyMap()

        // Per-row STRONG candidate sets (provenance, vetoes, eligibility
        // and already-linked expenses are all enforced inside).
        val perRow: Map<TrCsvParser.Row, List<ExpenseEntity>> =
            linkable.associateWith { row ->
                foreign.filter { e ->
                    e.id !in recon.linkedExpenseIds &&
                        (row.transactionId to e.id) !in recon.vetoes &&
                        strongPair(row, e)
                }
            }

        // Reverse map: expense -> claiming rows.
        val claims = mutableMapOf<Long, MutableList<TrCsvParser.Row>>()
        perRow.forEach { (row, cands) ->
            cands.forEach { e -> claims.getOrPut(e.id) { mutableListOf() }.add(row) }
        }

        val result = mutableMapOf<String, ExpenseEntity>()
        for ((row, cands) in perRow) {
            when {
                cands.size == 1 && claims.getValue(cands[0].id).size == 1 ->
                    result[row.transactionId] = cands[0]
                // Balanced twin group: rows sharing the IDENTICAL
                // candidate set, claiming it exclusively, and of equal
                // size → deterministic 1:1 pairing (oldest first, id as
                // stable tiebreak) — every twin is consumed exactly once.
                cands.size > 1 -> {
                    val group = perRow.filter { (_, cs) ->
                        cs.map { it.id }.toSet() == cands.map { it.id }.toSet()
                    }.keys
                    val exclusive = cands.all { e ->
                        claims.getValue(e.id).all { it in group }
                    }
                    if (exclusive && group.size == cands.size) {
                        val orderedRows = group.sortedBy { it.lineNo }
                        val orderedCands = cands.sortedWith(
                            compareBy({ it.timestamp }, { it.id })
                        )
                        val i = orderedRows.indexOf(row)
                        if (i >= 0) result[row.transactionId] = orderedCands[i]
                    }
                }
            }
        }
        return result
    }

    /**
     * STRONG evidence for one CSV row ↔ expense pair (approved
     * policy): identical |amount| + currency; SAME calendar day
     * (expense day = fxDate, else its timestamp); complete merchant
     * identity — the CSV must carry merchant signal and token sets
     * must be equal or nested; EXPENSE row only; no PENDING/RELEASED
     * holds; and TR-compatible provenance — TR in seenSources, or a
     * Wallet-only row with issuerEvidence = traderepublic. Every other
     * bank is vetoed; user notes/categories never prove the issuer.
     */
    private fun strongPair(row: TrCsvParser.Row, e: ExpenseEntity): Boolean {
        if (e.amountCents != kotlin.math.abs(row.amountCents) ||
            e.currency != row.currency
        ) return false
        if (e.type != null && e.type != ExpenseType.EXPENSE) return false
        if (e.chargeState != null) return false
        if (!trProvenance(e)) return false
        if (expenseDay(e) != LocalDate.parse(row.date)) return false
        // Complete merchant identity: BOTH sides must carry merchant
        // signal — an empty token set can never satisfy STRONG (the
        // subset check would otherwise accept it vacuously).
        val csvTokens = tokens(row.name) + tokens(row.description)
        val expTokens = tokens(e.merchant) + tokens(e.rawText)
        if (csvTokens.isEmpty() || expTokens.isEmpty()) return false
        return (csvTokens - expTokens).isEmpty() ||
            (expTokens - csvTokens).isEmpty()
    }

    /** The movement's calendar day: the persisted FX day when present —
     *  stable against timestamp edits — else derived from timestamp in
     *  the device zone (same rule the rest of the app uses). */
    internal fun expenseDay(e: ExpenseEntity): LocalDate =
        e.fxDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            ?: java.time.Instant.ofEpochMilli(e.timestamp)
                .atZone(java.time.ZoneId.systemDefault()).toLocalDate()

    /**
     * TR-compatible provenance (§2), resolved INSTITUTION-FIRST: the
     * bank package the movement provably came from decides — another
     * bank NEVER reconciles with a Trade Republic statement, and no
     * notification text, issuerEvidence or note can lift that veto
     * (a BBVA row mentioning "Trade Republic" stays BBVA's). Two
     * distinct bank issuers in seenSources are contradictory → veto.
     * With no bank package at all (Wallet-style intermediaries only),
     * issuerEvidence can only AUTHORISE the captured card issuer —
     * never override a bank veto, which is checked before it.
     */
    private fun trProvenance(e: ExpenseEntity): Boolean {
        // sourcePackage counts even when seenSources exists: legacy
        // rows may carry a narrower sources list.
        val sources = seenSourcesOf(e) + e.sourcePackage
        val bankIssuers = sources
            .mapNotNull { PaymentCapture.issuerOfPackage(it) }
            .toSet()
        // Two distinct bank issuers = contradictory provenance; any
        // single non-TR bank = its own statement — both vetoed before
        // anything else can authorise the link.
        if (bankIssuers.size > 1) return false
        // Every source must be accountable BEFORE TR is accepted: an
        // unrecognised package is a bank-like unknown ("TR + unknown
        // bank" stays vetoed) — only the Wallet intermediary may
        // accompany the evidence.
        if (sources.any {
                PaymentCapture.issuerOfPackage(it) == null &&
                    it != PaymentCapture.WALLET_PKG
            }
        ) return false
        return when (val bank = bankIssuers.singleOrNull()) {
            null -> e.issuerEvidence == ISSUER_TR
            else -> bank == ISSUER_TR
        }
    }

    private fun seenSourcesOf(e: ExpenseEntity): Set<String> =
        (e.seenSources ?: e.sourcePackage).split(",").toSet()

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

    internal fun tokens(s: String?): Set<String> =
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
    /**
     * [batchContext] is the FULL analysed lot — every row the review
     * presented, including ones the user deselected or forced to
     * import separately. Bilateral claims are evaluated over that
     * context, never just the user's link decisions: a deselected
     * twin still claims its candidates and keeps the pairing
     * ambiguous.
     */
    suspend fun commit(
        db: SpentIADatabase,
        selections: List<Selection>,
        batchContext: List<TrCsvParser.Row> = emptyList()
    ): CommitResult = db.withTransaction {
        val recurring = TripLinker.recurringMerchants(db)
        val skipped = mutableListOf<String>()
        val linkSkipped = mutableListOf<String>()
        var linked = 0
        // RECON-01a: bilateral re-verification INSIDE the transaction.
        // The whole candidate graph is rebuilt from fresh durable
        // state — a second STRONG candidate, a new veto or a link
        // landing between the preview and this commit revokes the
        // authorisation and the row returns to review (reported in
        // linkSkipped), never linked arbitrarily nor imported
        // silently. The graph covers the FULL original batch —
        // selected, deselected and force-import rows all claim their
        // candidates — while only the user's link selections may
        // actually link. Rows already persisted (externalId) do not
        // claim: they are reimports, not candidates.
        val linkRows = selections.filter { it.linkExpenseId != null }
            .map { it.row }
        val revalidated: Map<String, ExpenseEntity> =
            if (linkRows.isEmpty()) emptyMap() else {
                val recon = ReconState(
                    linkedTxIds = db.reconDao().linkedTxIds().toSet(),
                    linkedExpenseIds = db.reconDao()
                        .linkedExpenseIds().toSet(),
                    vetoes = db.reconDao().vetoedPairs()
                        .map { it.transactionId to it.expenseId }.toSet()
                )
                val zone = java.time.ZoneId.systemDefault()
                val storedIds = db.expenseDao()
                    .externalIdsFor(SOURCE_PACKAGE).toSet()
                val claimRows = (batchContext + selections.map { it.row })
                    .distinctBy { it.transactionId }
                    .filter { it.transactionId !in storedIds }
                if (claimRows.isEmpty()) emptyMap() else {
                    val days = claimRows.map { LocalDate.parse(it.date) }
                    val from = days.min().minusDays(DUP_WINDOW_DAYS.toLong())
                        .atStartOfDay(zone).toInstant().toEpochMilli()
                    val to = days.max().plusDays(DUP_WINDOW_DAYS.toLong() + 1)
                        .atStartOfDay(zone).toInstant().toEpochMilli() - 1
                    val foreign = db.expenseDao().getBetween(from, to)
                        .filter { it.sourcePackage != SOURCE_PACKAGE }
                    resolveLinks(claimRows, foreign, recon)
                }
            }
        val inserted = selections.mapNotNull { sel ->
            val row = sel.row
            // Non-null by parser contract — a row without an id was
            // rejected before it could become a Selection.
            val id = row.transactionId
            // Re-check identity inside the transaction: an import
            // committed since the review was analysed (or a stored
            // row outside its window) is a reported no-op. A link
            // already covering this txid counts too — the row was
            // reconciled, it must not import as a duplicate.
            if (db.expenseDao().findByExternalId(SOURCE_PACKAGE, id) != null ||
                db.reconDao().linkForTx(id) != null
            ) {
                skipped += id
                return@mapNotNull null
            }
            // The batch re-validation decided the current
            // authorisation: link only if it still resolves this row
            // to the SAME expense the user accepted — a changed
            // outcome is reported back to review, nothing is forced.
            sel.linkExpenseId?.let { targetId ->
                val target = revalidated[id]?.takeIf { it.id == targetId }
                if (target != null) {
                    applyLink(db, row, target)
                    linked++
                } else {
                    linkSkipped += id
                }
                return@mapNotNull null
            }
            var entity = csvRowToExpense(row, sel.categoryId, sel.type)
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
        CommitResult(inserted, skipped, linked, linkSkipped)
    }

    /**
     * Materialise a CSV row as its own expense — the same mapping the
     * commit path uses (RECON-01c reuses it for undo 'import'
     * materialisation, so a materialised row is indistinguishable
     * from an imported one). Row-level evidence only: the
     * description field; the full CSV is never stored.
     */
    internal fun csvRowToExpense(
        row: TrCsvParser.Row,
        categoryId: Long?,
        type: String?
    ) = ExpenseEntity(
        amountCents = kotlin.math.abs(row.amountCents),
        currency = row.currency,
        merchant = row.name?.take(40),
        categoryId = categoryId,
        sourcePackage = SOURCE_PACKAGE,
        rawText = row.description?.take(MAX_EVIDENCE_CHARS),
        timestamp = row.timestampMs,
        type = type,
        payMethod = if (row.type in CARD_TYPES) PayMethods.TARJETA else null,
        seenSources = SOURCE_PACKAGE,
        fxDate = row.date,
        originalAmountCents = row.originalAmountCents,
        originalCurrency = row.originalCurrency,
        externalId = row.transactionId
    )

    /**
     * Apply an 'import'-kind link: the notification expense stays
     * canonical — the CSV only FILLS empty fields (never overwrites
     * merchant, category, note, trip, installments or manual edits)
     * and every added value is recorded in fieldsAdded so a future
     * undo can revert exactly what the link introduced (01c).
     */
    private suspend fun applyLink(
        db: SpentIADatabase,
        row: TrCsvParser.Row,
        e: ExpenseEntity
    ) {
        val added = mutableMapOf<String, Pair<String?, String?>>()
        fun <T> fill(prev: T?, new: T?, field: String): T? =
            if (prev == null && new != null) {
                added[field] = null to new.toString()
                new
            } else prev

        val csvSource = SOURCE_PACKAGE
        val seen = seenSourcesOf(e) + csvSource
        val enriched = e.copy(
            merchant = if (e.merchant.isNullOrBlank()) {
                row.name?.take(40)?.also { added["merchant"] = e.merchant to it }
            } else e.merchant,
            rawText = fill(e.rawText, row.description?.take(MAX_EVIDENCE_CHARS), "rawText"),
            // originalAmountCents + originalCurrency revert as a PAIR
            // on undo — only filled together.
            originalAmountCents = if (e.originalAmountCents == null &&
                e.originalCurrency == null && row.originalAmountCents != null
            ) {
                added["originalAmountCents"] = null to row.originalAmountCents.toString()
                row.originalAmountCents
            } else e.originalAmountCents,
            originalCurrency = if (e.originalAmountCents == null &&
                e.originalCurrency == null && row.originalCurrency != null
            ) {
                added["originalCurrency"] = null to row.originalCurrency
                row.originalCurrency
            } else e.originalCurrency,
            seenSources = seen.sorted().joinToString(",")
        )
        if (csvSource !in seenSourcesOf(e)) {
            added["seenSources"] = (e.seenSources ?: e.sourcePackage) to enriched.seenSources
        }
        db.expenseDao().update(enriched)
        db.reconDao().insertLink(
            ReconLinkEntity(
                transactionId = row.transactionId,
                expenseId = e.id,
                linkKind = LINK_KIND_IMPORT,
                matchTier = MATCH_TIER_STRONG,
                fieldsAdded = if (added.isEmpty()) null else Gson().toJson(added),
                sourcesAdded = if (csvSource in seenSourcesOf(e)) null else csvSource,
                // Full CSV row: undo can materialise it as its own
                // expense (sourcePackage=traderepublic-csv,
                // externalId=txid) without re-reading the file.
                csvSnapshot = Gson().toJson(row),
                // No notification was absorbed by an import link — the
                // canonical row IS the notification's expense.
                captureEvents = "[]",
                issuerObserved = ISSUER_TR
            )
        )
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
