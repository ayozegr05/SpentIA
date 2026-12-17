package com.spentia.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "expenses", indices = [Index("timestamp"), Index("categoryId")])
data class ExpenseEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val amountCents: Long,
    val currency: String = "EUR",
    val merchant: String?,
    val categoryId: Long?,
    val sourcePackage: String,
    val rawText: String?,
    val timestamp: Long = System.currentTimeMillis(),
    val note: String? = null,
    val type: String? = ExpenseType.EXPENSE,
    val payMethod: String? = null,
    val installmentPlanId: Long? = null,
    val installmentNo: Int? = null,
    val installmentTotal: Int? = null,
    val tripId: Long? = null,
    // true = the user deliberately linked this movement to the trip even
    // though automatic rules exclude it (PayPal, recurring merchant).
    // Legacy links keep false until deliberately edited.
    val tripManual: Boolean = false,
    /**
     * Comma-separated source packages already represented by this
     * movement (DEDUP-01a): a reconciled transaction remembers which
     * source apps reported it so an independent later event from an
     * already-seen source is not absorbed again. NULL on legacy rows
     * means "only sourcePackage".
     */
    val seenSources: String? = null,
    /**
     * Charge state (DEDUP-01b): NULL = normal/settled movement;
     * [ChargeState.PENDING] = identified probable authorization hold
     * (visible, excluded from definitive totals); [ChargeState.RELEASED]
     * = released/cancelled hold kept in history but excluded everywhere.
     */
    val chargeState: String? = null,
    /**
     * The user manually edited a hold-identity field (amount, currency,
     * merchant or source). An edited hold is no longer eligible for
     * automatic adjustment/release association (DEDUP-01b audit).
     */
    val userEdited: Boolean = false
)

object ExpenseType {
    const val EXPENSE = "EXPENSE"
    const val INCOME = "INCOME"
}

object ChargeState {
    const val PENDING = "PENDING"
    const val RELEASED = "RELEASED"
}

/**
 * Counted in definitive expense totals: an ordinary/settled movement
 * (chargeState NULL) that is not income. Pending holds and released
 * charges are excluded — pending money is shown separately and a
 * released hold is history, never spend (DEDUP-01b).
 */
fun ExpenseEntity.countsInTotals(): Boolean =
    type != ExpenseType.INCOME && chargeState == null
