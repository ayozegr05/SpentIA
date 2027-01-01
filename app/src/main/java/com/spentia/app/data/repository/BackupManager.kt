package com.spentia.app.data.repository

import androidx.room.withTransaction
import com.google.gson.Gson
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.DedupLinkEntity
import com.spentia.app.data.local.entity.DedupVetoEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.FxRateEntity
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.MailIdentityEntity
import com.spentia.app.data.local.entity.MailPlanProposalEntity
import com.spentia.app.data.local.entity.MerchantAliasEntity
import com.spentia.app.data.local.entity.MerchantRuleEntity
import com.spentia.app.data.local.entity.ReconLinkEntity
import com.spentia.app.data.local.entity.ReconVetoEntity
import com.spentia.app.data.local.entity.TripEntity
import kotlinx.coroutines.CancellationException

/**
 * Exports and imports the whole database as JSON.
 *
 * Format version (independent of the Room schema version):
 * - v1: categories, rules, expenses; trips added later; installments
 *   were never exported. Original entity ids are preserved so soft
 *   references (categoryId, tripId, planId, expenseId) stay valid.
 * - v2: adds the `installments` table and strict validation.
 * - v3: adds expense `chargeState`/`userEdited` (DEDUP-01b). Older
 *   builds reject v3 via the version bounds — a pending or released
 *   charge can never be silently read as a settled expense.
 * - v4 (FX-01): adds expense `fxDate`, the four movement types
 *   (REFUND/REIMBURSEMENT pass the widened type validation) and the
 *   `fxRates` table — a v4 restore reproduces every historical EUR
 *   equivalent exactly, offline and in any timezone. Older builds
 *   reject v4 explicitly via the version bounds.
 * - v5 (CSV-01): adds optional expense `externalId` (stable import
 *   source identity) and `originalAmountCents`/`originalCurrency`
 *   (merchant-currency context). Older builds reject v5 via the
 *   version bounds instead of restoring while silently dropping
 *   those fields — losing externalId would let a later reimport of
 *   the same CSV create duplicate movements.
 * - v6 (RECON-01a): adds expense `issuerEvidence` (immutable issuer
 *   token captured from real notifications) plus the `reconLinks` and
 *   `reconVetoes` tables — CSV↔notification identity links, undo
 *   snapshots and explicit keep-separate decisions. Older builds
 *   reject v6: restoring while dropping links would let a reimport
 *   resurrect movements the user already reconciled.
 * - v7 (DEDUP-04a): adds `dedupLinks` (reversible manual unions of
 *   captured movements with their undo snapshots and veto claims),
 *   `dedupVetoes` (keep-separate decisions for expense pairs) and
 *   `merchantAliases` (user-confirmed merchant correspondences).
 *   Older builds reject v7 via the version bounds instead of
 *   restoring while silently dropping union/veto decisions.
 * - v8 (GMAIL-01c): adds `mailIdentities` (durable mail-event
 *   identity, per-pair vetoes and attachment decisions) and
 *   `mailPlanProposals` (plan proposals and their confirmation/
 *   anchor state), plus the non-sensitive `gmailNotifAutoCapture`
 *   mode flag (§4.5.1 — the explicit consent to resume automatic
 *   notification capture; never a credential). Older builds reject
 *   v8: restoring while dropping those tables would lose confirmed
 *   decisions and let a re-sync resurrect separated attachments.
 *
 * Restoring is destructive but safe: the file is fully validated BEFORE
 * any write (BackupValidator), then every table is replaced in a
 * single Room transaction — a failure or cancellation rolls everything
 * back. v1 files always require explicit user confirmation because the
 * complete installment schedule was never exported and a missing
 * "trips" key is ambiguous (pre-trips file vs truncated newer one).
 */
object BackupManager {

    const val VERSION = 8

    /** Oldest backup format still accepted. */
    const val MIN_VERSION = 1

    private val gson = Gson()

    data class BackupData(
        val version: Int = 0,
        val exportedAt: Long = 0L,
        val categories: List<CategoryEntity>? = null,
        val rules: List<MerchantRuleEntity>? = null,
        val expenses: List<ExpenseEntity>? = null,
        val trips: List<TripEntity>? = null,
        val installments: List<InstallmentEntity>? = null,
        val fxRates: List<FxRateEntity>? = null,
        val reconLinks: List<ReconLinkEntity>? = null,
        val reconVetoes: List<ReconVetoEntity>? = null,
        val dedupLinks: List<DedupLinkEntity>? = null,
        val dedupVetoes: List<DedupVetoEntity>? = null,
        val merchantAliases: List<MerchantAliasEntity>? = null,
        val mailIdentities: List<MailIdentityEntity>? = null,
        val mailPlanProposals: List<MailPlanProposalEntity>? = null,
        val notifReviewItems: List<com.spentia.app.data.local.entity.NotifReviewItemEntity>? = null,
        /** non-sensitive durable fact "the API channel was once
         *  active" - sticky on restore (never cleared by a file). */
        val gmailApiEra: Boolean? = null,
        /** §4.5.1 non-sensitive mode metadata — absent in v1–v7
         *  files and treated as no-consent on restore. */
        val gmailNotifAutoCapture: Boolean? = null
    )

    sealed interface RestoreResult {
        /** Restored completely. */
        data object Success : RestoreResult

        /** Valid v1 file — needs explicit confirmation before writing. */
        data object LegacyConfirmationRequired : RestoreResult

        /** File rejected during validation; nothing was written. */
        data class Invalid(val reason: String) : RestoreResult

        /** Format version outside the supported range. */
        data class UnsupportedVersion(val version: Int) : RestoreResult

        /** JSON parsed but a file/DB operation failed after that. */
        data object Failed : RestoreResult
    }

    sealed interface ExportResult {
        /** Backup generated AND revalidated against the restore contract. */
        data class Success(val json: String) : ExportResult

        /** The database contains records a valid backup cannot express. */
        data class Incompatible(val reason: String) : ExportResult
    }

    /** Serializes UI-driven backup operations (export / restore /
     *  undo). [tryLock] semantics are deliberate: a second call while
     *  one is running is REFUSED (returns null), never queued — a
     *  duplicated interface action can never overwrite the recovery
     *  snapshot captured by the operation already in flight.
     *  Cancellation inside [block] propagates and releases the gate. */
    suspend fun <T> exclusiveOp(block: suspend () -> T): T? =
        if (opMutex.tryLock()) {
            try {
                block()
            } finally {
                opMutex.unlock()
            }
        } else {
            null
        }

    private val opMutex = kotlinx.coroutines.sync.Mutex()

    /** GMAIL-01c §4.5.1: the notification auto-capture consent lives
     *  in the connection prefs — these seams are wired once by the
     *  Application class so every export carries the flag and every
     *  restore applies it, whatever the entry point (manual, auto
     *  backup, recovery snapshot). Defaults cover unit tests. */
    var gmailNotifConsentProvider: () -> Boolean = { false }
    var gmailNotifConsentRestorer: (Boolean?) -> Unit = {}
    var gmailApiEraProvider: () -> Boolean = { false }
    var gmailApiEraRestorer: (Boolean?) -> Unit = {}

    /**
     * Exports all five tables in one consistent snapshot. The output is
     * revalidated through the SAME contract restore enforces — a file
     * that cannot be restored is never reported as a successful backup.
     */
    suspend fun export(db: SpentIADatabase): ExportResult {
        val data = db.withTransaction {
            BackupData(
                version = VERSION,
                exportedAt = System.currentTimeMillis(),
                categories = db.categoryDao().getAll(),
                rules = db.merchantRuleDao().getAll(),
                expenses = db.expenseDao().getAll(),
                trips = db.tripDao().getAll(),
                installments = db.installmentDao().getAll(),
                fxRates = db.fxRateDao().getAll(),
                reconLinks = db.reconDao().allLinks(),
                reconVetoes = db.reconDao().allVetoes(),
                dedupLinks = db.dedupDao().allLinks(),
                dedupVetoes = db.dedupDao().allVetoes(),
                merchantAliases = db.dedupDao().allAliases(),
                mailIdentities = db.mailDao().allIdentities(),
                mailPlanProposals = db.mailDao().allProposals(),
                notifReviewItems = db.mailDao().allReviewItems(),
                gmailApiEra = gmailApiEraProvider(),
                gmailNotifAutoCapture = gmailNotifConsentProvider()
            )
        }
        val json = gson.toJson(data)
        return when (val r = BackupValidator.parse(json)) {
            is BackupValidator.Result.Ok -> ExportResult.Success(json)
            is BackupValidator.Result.Invalid -> ExportResult.Incompatible(r.reason)
            is BackupValidator.Result.Unsupported ->
                ExportResult.Incompatible("format version ${r.version} not restorable")
        }
    }

    /**
     * Restores a backup. Returns [RestoreResult.LegacyConfirmationRequired]
     * for valid v1 files unless [confirmLegacy] is true.
     *
     * [beforeDestructiveWrite] runs after full validation (and legacy
     * acceptance), INSIDE the destructive transaction but before any
     * table write. Callers use it to durably invalidate external state
     * referencing the old database (e.g. the notification-action
     * generation) and to capture the BAK-02b pre-restore recovery
     * snapshot: if it returns false the transaction rolls back, the
     * restore reports [RestoreResult.Failed] and nothing is written.
     *
     * Running the hook inside the transaction closes the
     * snapshot/replace gap: a recovery snapshot exported here reads
     * exactly the rows the same transaction is about to replace —
     * no concurrent write can slip between snapshot and replacement.
     * Ordering matters — a crash after the transaction commits but
     * before invalidation persisted would leave restored rows exposed
     * to stale pending intents; invalidating first keeps the failure
     * mode safe (pre-issued actions die, data is preserved). A bump
     * followed by a rollback is the documented trade-off: stale
     * actions die against preserved data.
     */
    suspend fun restore(
        db: SpentIADatabase,
        json: String,
        confirmLegacy: Boolean = false,
        beforeDestructiveWrite: suspend () -> Boolean = { true }
    ): RestoreResult {
        val parsed = when (val r = BackupValidator.parse(json)) {
            is BackupValidator.Result.Ok -> r.data
            is BackupValidator.Result.Invalid -> return RestoreResult.Invalid(r.reason)
            is BackupValidator.Result.Unsupported ->
                return RestoreResult.UnsupportedVersion(r.version ?: 0)
        }
        // Solo v1 exige confirmación: nunca exportó plazos y un archivo
        // sin "trips" es ambiguo. v2 en adelante son completos y se
        // restauran directamente.
        if (parsed.version < 2 && !confirmLegacy) {
            return RestoreResult.LegacyConfirmationRequired
        }

        return runCatching {
            db.withTransaction {
                if (!beforeDestructiveWrite()) throw RestoreAborted()
                db.installmentDao().deleteAll()
                db.expenseDao().deleteAll()
                db.merchantRuleDao().deleteAll()
                db.tripDao().deleteAll()
                db.categoryDao().deleteAll()
                db.tripDao().insertAll(parsed.trips.orEmpty())
                db.categoryDao().insertAll(parsed.categories.orEmpty())
                db.merchantRuleDao().insertAll(parsed.rules.orEmpty())
                db.expenseDao().insertAll(
                    parsed.expenses.orEmpty().map {
                        it.copy(
                            // type NULL legado = EXPENSE (normalización
                            // establecida); fxDate ausente (v1–v3) se
                            // congela una vez en la zona de este
                            // dispositivo — un v4 lo trae persistido.
                            type = it.type ?: ExpenseType.EXPENSE,
                            fxDate = it.fxDate
                                ?: com.spentia.app.data.money.FxDates.fxDateOf(it.timestamp)
                        )
                    }
                )
                // Tipos de cambio históricos (v4): el caché se restaura
                // íntegro para que el equivalente EUR de cada
                // movimiento se reproduzca exactamente, offline y en
                // cualquier zona.
                db.fxRateDao().deleteAll()
                db.fxRateDao().insertIfAbsent(parsed.fxRates.orEmpty())
                // v1 never exported installments: local rows are always
                // cleared — keeping them would leave stale rows pointing
                // at replaced expenses. No automatic repair is run: the
                // file passed full referential validation already.
                db.installmentDao().insertAll(parsed.installments.orEmpty())
                // RECON-01a (v6): links and vetoes are restored only
                // when their expense survives in the file — dangling
                // references are dropped (the validator tolerates them:
                // a legitimately deleted expense leaves its link behind).
                // Older files carry none and restore empty tables.
                db.reconDao().deleteAllLinks()
                db.reconDao().deleteAllVetoes()
                val restoredExpIds = parsed.expenses.orEmpty()
                    .map { it.id }.toSet()
                db.reconDao().insertAllLinks(
                    parsed.reconLinks.orEmpty()
                        .filter { it.expenseId in restoredExpIds }
                )
                db.reconDao().insertAllVetoes(
                    parsed.reconVetoes.orEmpty()
                        .filter { it.expenseId in restoredExpIds }
                )
                // DEDUP-04a (v7): manual unions, pair vetoes and
                // merchant aliases restore only when the expenses they
                // reference survive in the file — dangling references
                // are dropped like the recon ones above. A link whose
                // absorbed expense somehow exists is rejected by the
                // validator, never reaches here.
                db.dedupDao().deleteAllLinks()
                db.dedupDao().deleteAllVetoes()
                db.dedupDao().deleteAllAliases()
                db.dedupDao().insertAllLinks(
                    parsed.dedupLinks.orEmpty()
                        .filter { it.canonicalExpenseId in restoredExpIds }
                )
                db.dedupDao().insertAllVetoes(
                    parsed.dedupVetoes.orEmpty()
                        .filter {
                            it.expenseIdA in restoredExpIds &&
                                it.expenseIdB in restoredExpIds
                        }
                )
                db.dedupDao().insertAllAliases(parsed.merchantAliases.orEmpty())
                // GMAIL-01c (v8): mail identities and plan proposals —
                // the durable evidence of every mail decision. Rows
                // referencing expenses that did not survive in the
                // file are dropped like the recon/dedup ones; vetoed
                // id lists are pruned to surviving ids (the veto on a
                // deleted expense is meaningless, the rest stand).
                db.mailDao().deleteAllIdentities()
                db.mailDao().deleteAllProposals()
                db.mailDao().insertIdentities(
                    // Rows are never dropped: a decision is user data.
                    // Dangling references are pruned in place - an
                    // anchor that did not survive leaves the row
                    // anchorless (VETOED, exactly the no-anchor state
                    // of design 4.1) with vetoes intact.
                    parsed.mailIdentities.orEmpty().map { row ->
                        val vetoed = runCatching {
                            gson.fromJson(
                                row.vetoedExpenseIds, Array<Long>::class.java
                            ).toList()
                        }.getOrDefault(emptyList())
                        val pruned = vetoed.filter { it in restoredExpIds }
                        val anchorGone = row.expenseId != null &&
                            row.expenseId !in restoredExpIds
                        row.copy(
                            expenseId = row.expenseId
                                ?.takeIf { it in restoredExpIds },
                            status = if (anchorGone) {
                                MailIdentityEntity.VETOED
                            } else row.status,
                            vetoedExpenseIds = gson.toJson(pruned.sorted())
                        )
                    }
                )
                db.mailDao().insertProposals(
                    parsed.mailPlanProposals.orEmpty().map { row ->
                        row.copy(
                            candidateExpenseId = row.candidateExpenseId
                                ?.takeIf { it in restoredExpIds }
                        )
                    }
                )
                // transition-review inbox: rows confirmed against
                // expenses that did not survive in the file fall back
                // to PENDING anchorless (the decision context is gone,
                // the review must reopen); rows are never dropped.
                db.mailDao().deleteAllReviewItems()
                db.mailDao().insertReviewItems(
                    parsed.notifReviewItems.orEmpty().map { row ->
                        val anchorGone = row.expenseId != null &&
                            row.expenseId !in restoredExpIds
                        row.copy(
                            expenseId = row.expenseId
                                ?.takeIf { it in restoredExpIds },
                            status = if (anchorGone) {
                                com.spentia.app.data.local.entity
                                    .NotifReviewItemEntity.PENDING
                            } else row.status,
                            decidedAt = if (anchorGone) null else row.decidedAt
                        )
                    }
                )
                // §4.5.1 mode metadata: applied through the seam AFTER
                // the tables land — v1–v7 files carry no key and mean
                // no consent recorded (review mode default). The era
                // fact is sticky: a file can only ADD it, never erase
                // the history of this device.
                gmailNotifConsentRestorer(parsed.gmailNotifAutoCapture)
                gmailApiEraRestorer(parsed.gmailApiEra)
                // Event identity survives the restore so a replayed
                // notification of an already-captured transaction stays a
                // replay. Only the expenseId correlation is dropped: ids
                // may now point to unrelated restored rows.
                db.captureEventDao().clearExpenseLinks()
                db.raiseIdFloors(parsed)
            }
            RestoreResult.Success
        }.getOrElse { e ->
            when (e) {
                is RestoreAborted -> RestoreResult.Failed
                // A cancelled coroutine must see the cancellation —
                // folding it into Failed would misreport it and break
                // structured cancellation for callers and WorkManager.
                is CancellationException -> throw e
                else -> RestoreResult.Failed
            }
        }
    }

    /** Aborts the destructive transaction when the pre-write hook
     * declines — the whole transaction rolls back, nothing is written. */
    private class RestoreAborted : Exception()

    /**
     * The file may legitimately preserve references to deleted records
     * (dangling planId / expenseId / categoryId tolerated by the
     * validator). Advancing the AUTOINCREMENT high-water marks past every
     * retained reference prevents a future auto-generated row from
     * reusing an id those references still point at — preserving the
     * historical data without fabricating the missing record.
     */
    private suspend fun SpentIADatabase.raiseIdFloors(data: BackupData) {
        val insts = data.installments.orEmpty()
        val exps = data.expenses.orEmpty()
        raiseFloor(
            "expenses",
            listOfNotNull(
                insts.maxOfOrNull { it.planId },
                insts.mapNotNull { it.expenseId }.maxOrNull(),
                exps.mapNotNull { it.installmentPlanId }.maxOrNull(),
                // DEDUP-04a: dedup_links keep absorbed expense ids that
                // a future unmerge must restore with their ORIGINAL id
                // — a new expense can never be allowed to take one.
                data.dedupLinks.orEmpty().maxOfOrNull { it.absorbedExpenseId }
            ).maxOrNull() ?: 0
        )
        raiseFloor(
            "categories",
            insts.mapNotNull { it.categoryId }.maxOrNull() ?: 0
        )
        raiseFloor(
            "recon_links",
            data.reconLinks.orEmpty().maxOfOrNull { it.id } ?: 0
        )
        raiseFloor(
            "recon_vetoes",
            data.reconVetoes.orEmpty().maxOfOrNull { it.id } ?: 0
        )
        raiseFloor(
            "dedup_links",
            data.dedupLinks.orEmpty().maxOfOrNull { it.id } ?: 0
        )
        raiseFloor(
            "dedup_vetoes",
            data.dedupVetoes.orEmpty().maxOfOrNull { it.id } ?: 0
        )
        raiseFloor(
            "merchant_aliases",
            data.merchantAliases.orEmpty().maxOfOrNull { it.id } ?: 0
        )
        raiseFloor(
            "mail_identities",
            data.mailIdentities.orEmpty().maxOfOrNull { it.id } ?: 0
        )
        raiseFloor(
            "mail_plan_proposals",
            data.mailPlanProposals.orEmpty().maxOfOrNull { it.id } ?: 0
        )
    }

    /**
     * sqlite_sequence.name has no unique constraint, so INSERT is only
     * safe after checking the row exists — otherwise repeated restores
     * would accumulate duplicates. Existing marks are never lowered.
     */
    private fun SpentIADatabase.raiseFloor(table: String, minId: Long) {
        if (minId <= 0) return
        val w = openHelper.writableDatabase
        w.query(
            "SELECT seq FROM sqlite_sequence WHERE name = ?",
            arrayOf<Any>(table)
        ).use { c ->
            if (c.moveToFirst()) {
                if (c.getLong(0) < minId) {
                    w.execSQL(
                        "UPDATE sqlite_sequence SET seq = ? WHERE name = ?",
                        arrayOf<Any>(minId, table)
                    )
                }
            } else {
                w.execSQL(
                    "INSERT INTO sqlite_sequence(name, seq) VALUES (?, ?)",
                    arrayOf<Any>(table, minId)
                )
            }
        }
    }
}
