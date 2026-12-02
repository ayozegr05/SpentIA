package com.spentia.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Plazo pendiente de un plan de pago a plazos (p.ej. PayPal "Paga en 3
 * plazos"). No cuenta como gasto hasta que se cobra: entonces se enlaza
 * con el gasto real ([expenseId]) y pasa a [InstallmentStatus.PAID].
 * [planId] es el id del gasto que abrió el plan.
 */
@Entity(tableName = "installments")
data class InstallmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val planId: Long,
    val number: Int,
    val total: Int,
    val amountCents: Long,
    val currency: String = "EUR",
    val merchant: String?,
    val categoryId: Long?,
    val dueDate: Long,
    val status: String = InstallmentStatus.PENDING,
    val expenseId: Long? = null,
    val remindAfter: Long? = null
)

object InstallmentStatus {
    const val PENDING = "PENDING"
    const val PAID = "PAID"
    const val CANCELLED = "CANCELLED"
}
