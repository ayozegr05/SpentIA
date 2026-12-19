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
    val userEdited: Boolean = false,
    /**
     * FX reference date (FX-01): ISO yyyy-MM-dd computed ONCE at write
     * time from [timestamp] in the device's zone. Persisted so a backup
     * restored in another timezone can never re-date the movement and
     * silently change its historical EUR equivalent. NULL on rows that
     * predate the field or were restored from a v1-v3 backup (frozen
     * once at restore); the converter falls back to deriving it from
     * [timestamp] so reads never block.
     */
    val fxDate: String? = null
)

object ExpenseType {
    const val EXPENSE = "EXPENSE"
    const val INCOME = "INCOME"

    /** Commercial refund — reduces net spending, never income. */
    const val REFUND = "REFUND"

    /** Shared-expense reimbursement — reduces net spending, never income. */
    const val REIMBURSEMENT = "REIMBURSEMENT"
}

object ChargeState {
    const val PENDING = "PENDING"
    const val RELEASED = "RELEASED"
}

/**
 * Counted in definitive GROSS spending: a settled movement of type
 * EXPENSE. Pending holds and released charges are excluded — pending
 * money is shown separately and a released hold is history, never
 * spend (DEDUP-01b). INCOME never counts; REFUND/REIMBURSEMENT are
 * spend offsets, not spend (FX-01). Historical type = NULL rows were
 * normalised to EXPENSE at migration/restore — NULL is treated as
 * EXPENSE here too as a belt-and-braces fallback for any legacy row
 * written before normalisation ran.
 */
fun ExpenseEntity.countsInTotals(): Boolean =
    (type == null || type == ExpenseType.EXPENSE) && chargeState == null

/** Ordinary incoming money. */
fun ExpenseEntity.isIncome(): Boolean = type == ExpenseType.INCOME

/**
 * A spend offset: a settled REFUND or REIMBURSEMENT that reduces net
 * spending in its category/month — never ordinary income, never spend.
 */
fun ExpenseEntity.isSpendOffset(): Boolean =
    (type == ExpenseType.REFUND || type == ExpenseType.REIMBURSEMENT) &&
        chargeState == null
