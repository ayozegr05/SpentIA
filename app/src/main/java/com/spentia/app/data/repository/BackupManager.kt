package com.spentia.app.data.repository

import androidx.room.withTransaction
import com.google.gson.Gson
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.MerchantRuleEntity
import com.spentia.app.data.local.entity.TripEntity

/**
 * Exports and imports the whole database as JSON.
 *
 * Format version (independent of the Room schema version):
 * - v1: categories, rules, expenses; trips added later; installments
 *   were never exported. Original entity ids are preserved so soft
 *   references (categoryId, tripId, planId, expenseId) stay valid.
 * - v2: adds the `installments` table and strict validation.
 *
 * Restoring is destructive but safe: the file is fully validated BEFORE
 * any write (BackupValidator), then all five tables are replaced in a
 * single Room transaction — a failure or cancellation rolls everything
 * back. v1 files always require explicit user confirmation because the
 * complete installment schedule was never exported and a missing
 * "trips" key is ambiguous (pre-trips file vs truncated newer one).
 */
object BackupManager {

    const val VERSION = 2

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
        val installments: List<InstallmentEntity>? = null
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

    suspend fun export(db: SpentIADatabase): String {
        // One transaction = one consistent snapshot across all tables.
        val data = db.withTransaction {
            BackupData(
                version = VERSION,
                exportedAt = System.currentTimeMillis(),
                categories = db.categoryDao().getAll(),
                rules = db.merchantRuleDao().getAll(),
                expenses = db.expenseDao().getAll(),
                trips = db.tripDao().getAll(),
                installments = db.installmentDao().getAll()
            )
        }
        return gson.toJson(data)
    }

    /**
     * Restores a backup. Returns [RestoreResult.LegacyConfirmationRequired]
     * for valid v1 files unless [confirmLegacy] is true.
     */
    suspend fun restore(
        db: SpentIADatabase,
        json: String,
        confirmLegacy: Boolean = false
    ): RestoreResult {
        val parsed = when (val r = BackupValidator.parse(json)) {
            is BackupValidator.Result.Ok -> r.data
            is BackupValidator.Result.Invalid -> return RestoreResult.Invalid(r.reason)
            is BackupValidator.Result.Unsupported ->
                return RestoreResult.UnsupportedVersion(r.version ?: 0)
        }
        if (parsed.version < VERSION && !confirmLegacy) {
            return RestoreResult.LegacyConfirmationRequired
        }

        return runCatching {
            db.withTransaction {
                db.installmentDao().deleteAll()
                db.expenseDao().deleteAll()
                db.merchantRuleDao().deleteAll()
                db.tripDao().deleteAll()
                db.categoryDao().deleteAll()
                db.tripDao().insertAll(parsed.trips.orEmpty())
                db.categoryDao().insertAll(parsed.categories.orEmpty())
                db.merchantRuleDao().insertAll(parsed.rules.orEmpty())
                db.expenseDao().insertAll(
                    parsed.expenses.orEmpty().map { it.copy(type = it.type ?: "EXPENSE") }
                )
                // v1 never exported installments: local rows are always
                // cleared — keeping them would leave stale rows pointing
                // at replaced expenses. No automatic repair is run: the
                // file passed full referential validation already.
                db.installmentDao().insertAll(parsed.installments.orEmpty())
            }
            RestoreResult.Success
        }.getOrElse { RestoreResult.Failed }
    }
}
