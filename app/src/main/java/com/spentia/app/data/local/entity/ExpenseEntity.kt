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
    val seenSources: String? = null
)

object ExpenseType {
    const val EXPENSE = "EXPENSE"
    const val INCOME = "INCOME"
}
