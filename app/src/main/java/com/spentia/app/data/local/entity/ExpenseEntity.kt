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
    val tripId: Long? = null
)

object ExpenseType {
    const val EXPENSE = "EXPENSE"
    const val INCOME = "INCOME"
}
