package com.spentia.app.core

import androidx.room.withTransaction
import com.google.gson.Gson
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.ReconLinkEntity
import com.spentia.app.data.local.entity.ReconVetoEntity
import com.spentia.app.data.parser.TrCsvParser
import kotlinx.coroutines.sync.withLock

/**
 * RECON-01c: undo a CSV↔notification reconciliation. Two operations:
 *
 * - **separate** — reverts the link's contributions to the canonical
 *   expense (fieldsAdded conditionally, sourcesAdded surgically),
 *   deletes the link and writes a durable veto for the pair so an
 *   automatic link can never resurrect it.
 * - **materialize** — same reversal plus re-creating the OTHER side
 *   as its own movement, from real persisted data only:
 *   - `linkKind='import'` → the CSV row materialises from
 *     `csvSnapshot` with `externalId=transactionId` (reimport reports
 *     ALREADY_IMPORTED); the notification expense stays canonical.
 *   - `linkKind='capture'` → the absorbed notifications materialise
 *     as ONE expense from `captureEvents` (TR+Wallet of the same
 *     purchase is one operation, never one expense per event); the
 *     CSV row stays canonical and KEEPS its externalId — its txid is
 *     never freed.
 *
 * Everything runs under [PaymentCapture.captureMutex] inside a single
 * Room transaction: a mid-op failure rolls back link, reversal, veto
 * and materialised row atomically. When the persisted snapshot cannot
 * support a materialisation the operation refuses honestly
 * ([Result.InsufficientSnapshot]) — nothing is fabricated and
 * separate remains available.
 */
object ReconUndo {

    sealed interface Result {
        /** Link removed, contributions reverted, veto written.
         *  `conflicts` = fields the user edited after the link —
         *  preserved, never reverted. */
        data class Separated(val expenseId: Long, val conflicts: List<String>) : Result

        /** Separated AND the other side re-created as [newExpenseId]. */
        data class Materialized(
            val canonicalId: Long,
            val newExpenseId: Long,
            val conflicts: List<String>
        ) : Result

        /** The persisted snapshot cannot rebuild the other side —
         *  no write was made; separate is still allowed. */
        data class InsufficientSnapshot(val reason: String) : Result

        /** The link (or its canonical expense) no longer exists. */
        object NotFound : Result

        /** The transaction rolled back — nothing was written. */
        data class Failed(val reason: String) : Result
    }

    private val gson = Gson()

    /**
     * Split a linked pair: revert contributions, drop the link,
     * persist the keep-separate veto.
     *
     * - 'import': the veto is (txid → notification expenseId); the
     *   txid is freed — a later reimport offers the CSV row as NEW
     *   but can never auto-link it back to this expense.
     * - 'capture': the veto is (txid → CSV expenseId), which is the
     *   exact pair the capture matcher checks — no future event can
     *   absorb into that row while unmaterialised.
     */
    suspend fun separate(db: SpentIADatabase, linkId: Long): Result = runCatching {
        PaymentCapture.captureMutex.withLock {
            db.withTransaction {
                val link = db.reconDao().linkById(linkId)
                if (link == null) return@withTransaction Result.NotFound
                val canon = db.expenseDao().getById(link.expenseId)
                if (canon == null) {
                    // Orphaned link (legacy/direct delete): hygiene —
                    // the txid frees and there is nothing to veto.
                    db.reconDao().deleteLinkById(link.id)
                    return@withTransaction Result.Separated(link.expenseId, emptyList())
                }
                val (reverted, conflicts) = revertContributions(canon, link)
                if (reverted != canon) db.expenseDao().update(reverted)
                db.reconDao().deleteLinkById(link.id)
                db.reconDao().insertVeto(
                    ReconVetoEntity(
                        transactionId = link.transactionId,
                        expenseId = canon.id
                    )
                )
                Result.Separated(canon.id, conflicts)
            }
        }
    }.getOrElse { Result.Failed(it.message ?: it.javaClass.simpleName) }

    /**
     * Split AND rebuild the other side as its own movement — one
     * atomic operation, the veto always written in the same tx.
     */
    suspend fun materialize(db: SpentIADatabase, linkId: Long): Result = runCatching {
        PaymentCapture.captureMutex.withLock {
            db.withTransaction {
                val link = db.reconDao().linkById(linkId)
                    ?: return@withTransaction Result.NotFound
                val canon = db.expenseDao().getById(link.expenseId)
                    ?: return@withTransaction Result.NotFound
                when (link.linkKind) {
                    TrCsvImport.LINK_KIND_IMPORT ->
                        materializeCsv(db, link, canon)
                    TrCsvImport.LINK_KIND_CAPTURE ->
                        materializeCapture(db, link, canon)
                    else -> Result.Failed("linkKind desconocido: ${link.linkKind}")
                }
            }
        }
    }.getOrElse { Result.Failed(it.message ?: it.javaClass.simpleName) }

    /** Explicit veto revocation — the pair becomes evaluable again.
     *  DEDUP-04b: if the row served dedup veto claims (§8.2a), every
     *  live claim for the pair is deactivated — a revoked claim is
     *  never resurrected by a later unmerge. */
    suspend fun revokeVeto(db: SpentIADatabase, vetoId: Long) {
        db.withTransaction {
            val veto = db.reconDao().vetoById(vetoId) ?: return@withTransaction
            DedupMerge.deactivateClaimsFor(
                db, veto.transactionId, veto.expenseId
            )
            db.reconDao().deleteVetoById(vetoId)
        }
    }

    // ---------- Case A: import link — materialise the CSV row ----------

    private suspend fun materializeCsv(
        db: SpentIADatabase,
        link: ReconLinkEntity,
        canon: ExpenseEntity
    ): Result {
        val row = link.csvSnapshot?.let {
            runCatching { gson.fromJson(it, TrCsvParser.Row::class.java) }
                .getOrNull()
        }
        if (row == null || row.transactionId != link.transactionId) {
            return Result.InsufficientSnapshot(
                "snapshot CSV ausente o ilegible — separar sigue disponible"
            )
        }
        val (reverted, conflicts) = revertContributions(canon, link)
        if (reverted != canon) db.expenseDao().update(reverted)
        db.reconDao().deleteLinkById(link.id)
        // The materialised row owns the txid: a later reimport reports
        // ALREADY_IMPORTED; a stale externalId row is never duplicated.
        val existing = db.expenseDao()
            .findByExternalId(TrCsvImport.SOURCE_PACKAGE, row.transactionId)
        val newId = existing?.id
            ?: db.expenseDao().insert(
                TrCsvImport.csvRowToExpense(row, null, ExpenseType.EXPENSE)
            )
        // The pair veto targets the notification expense — the CSV row
        // and this movement can never auto-link again.
        db.reconDao().insertVeto(
            ReconVetoEntity(
                transactionId = link.transactionId, expenseId = canon.id
            )
        )
        return Result.Materialized(canon.id, newId, conflicts)
    }

    // ---------- Case B: capture link — materialise the notifications ----------

    private suspend fun materializeCapture(
        db: SpentIADatabase,
        link: ReconLinkEntity,
        canon: ExpenseEntity
    ): Result {
        val events = PaymentCapture.parseCaptureEvents(gson, link.captureEvents)
        val primary = events.firstOrNull()
        if (primary == null || primary.amountCents <= 0 ||
            primary.currency.isBlank()
        ) {
            return Result.InsufficientSnapshot(
                "captureEvents insuficiente — separar sigue disponible"
            )
        }
        // ONE expense for the whole absorbed operation: TR+Wallet of
        // the same purchase share seenSources — never a row per event.
        val firstPost = events.minOf { it.postTime }
        // Historical FX day: only the day the capture froze at write
        // time, persisted on the event record. Links predating the
        // field carry no recoverable capture day — postTime cannot be
        // re-dated without the capture-timezone, and canon.fxDate may
        // have been user-edited after the link — so materialising
        // would fabricate a date: refuse, separate stays available.
        val fxDate = primary.fxDate
            ?: return Result.InsufficientSnapshot(
                "fxDate histórica no recuperable del enlace — " +
                    "separar sigue disponible"
            )
        // Issuer evidence re-derived from each event's persisted
        // notification text through the SAME validated-card-clause
        // rule capture applies — a single unequivocal token or none;
        // nothing is invented and no user-editable field accredits.
        val issuerEvidence = events.mapNotNull {
            PaymentCapture.cardIssuerEvidence(it.pkg, it.rawText)
        }.distinct().singleOrNull()
        val materialized = db.expenseDao().insert(
            ExpenseEntity(
                amountCents = primary.amountCents,
                currency = primary.currency,
                merchant = primary.merchant,
                categoryId = null,
                sourcePackage = primary.pkg,
                rawText = primary.rawText,
                timestamp = firstPost,
                type = ExpenseType.EXPENSE,
                seenSources = events.map { it.pkg }.toSet().sorted()
                    .joinToString(","),
                fxDate = fxDate,
                issuerEvidence = issuerEvidence
            )
        )
        // The CSV row keeps externalId + identity; only the link's
        // contributions are reverted.
        val (reverted, conflicts) = revertContributions(canon, link)
        if (reverted != canon) db.expenseDao().update(reverted)
        db.reconDao().deleteLinkById(link.id)
        // The veto follows the materialised movement: any veto bound
        // to the canonical row for this txid moves to the new expense.
        db.reconDao().reassignVeto(link.transactionId, canon.id, materialized)
        db.reconDao().insertVeto(
            ReconVetoEntity(
                transactionId = link.transactionId, expenseId = materialized
            )
        )
        return Result.Materialized(canon.id, materialized, conflicts)
    }

    // ---------- shared reversal ----------

    private fun seenSourcesOf(e: ExpenseEntity): Set<String> =
        (e.seenSources ?: e.sourcePackage).split(",").toSet()

    /**
     * Revert exactly what the link introduced:
     * - `sourcesAdded` packages are removed from seenSources (other
     *   provenance — later merges — is preserved).
     * - each `fieldsAdded` entry reverts ONLY while the current value
     *   still equals the introduced one; a user edit wins and is
     *   reported as a conflict.
     * - `originalAmountCents`+`originalCurrency` revert as a PAIR —
     *   touching one without the other would corrupt the FX record.
     */
    private fun revertContributions(
        canon: ExpenseEntity,
        link: ReconLinkEntity
    ): Pair<ExpenseEntity, List<String>> {
        val conflicts = mutableListOf<String>()
        var e = canon
        val addedSources = link.sourcesAdded?.split(",")
            ?.filter { it.isNotBlank() } ?: emptyList()
        if (addedSources.isNotEmpty()) {
            val keep = seenSourcesOf(e) - addedSources.toSet()
            e = e.copy(
                seenSources = (if (keep.isEmpty()) setOf(e.sourcePackage)
                else keep).sorted().joinToString(",")
            )
        }
        val fields = PaymentCapture.parseFieldsAdded(gson, link.fieldsAdded)
        fields.forEach { (field, fa) ->
            when (field) {
                // Provenance is already handled surgically via
                // sourcesAdded — the recorded pair is bookkeeping.
                "seenSources" -> Unit
                "merchant" ->
                    if (e.merchant == fa.second) e = e.copy(merchant = fa.first)
                    else conflicts += field
                "rawText" ->
                    if (e.rawText == fa.second) e = e.copy(rawText = fa.first)
                    else conflicts += field
                "issuerEvidence" ->
                    if (e.issuerEvidence == fa.second) {
                        e = e.copy(issuerEvidence = fa.first)
                    } else conflicts += field
            }
        }
        val faAmt = fields["originalAmountCents"]
        val faCur = fields["originalCurrency"]
        if (faAmt != null || faCur != null) {
            val pairIntact =
                e.originalAmountCents?.toString() == faAmt?.second &&
                    e.originalCurrency == faCur?.second
            if (pairIntact) {
                e = e.copy(
                    originalAmountCents = faAmt?.first?.toLongOrNull(),
                    originalCurrency = faCur?.first
                )
            } else {
                conflicts += "originalAmount"
            }
        }
        return e to conflicts
    }
}
