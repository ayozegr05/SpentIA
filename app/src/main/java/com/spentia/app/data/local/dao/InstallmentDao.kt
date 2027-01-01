package com.spentia.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.spentia.app.data.local.entity.InstallmentEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface InstallmentDao {

    @Insert
    suspend fun insertAll(items: List<InstallmentEntity>)

    @Query("SELECT * FROM installments")
    suspend fun getAll(): List<InstallmentEntity>

    @Query("DELETE FROM installments")
    suspend fun deleteAll()

    @Update
    suspend fun update(item: InstallmentEntity)

    @Query("SELECT * FROM installments WHERE id = :id")
    suspend fun getById(id: Long): InstallmentEntity?

    @Query("SELECT * FROM installments WHERE status = 'PENDING' ORDER BY dueDate")
    suspend fun getPending(): List<InstallmentEntity>

    @Query("SELECT * FROM installments WHERE planId = :planId ORDER BY number")
    suspend fun getByPlan(planId: Long): List<InstallmentEntity>

    /** Installment rows whose linked paying charge is [expenseId] —
     *  GMAIL-01c audit: a materialised expense that pays any plan is
     *  never silently absorbed by a re-anchor. */
    @Query("SELECT * FROM installments WHERE expenseId = :expenseId")
    suspend fun rowsPaidBy(expenseId: Long): List<com.spentia.app.data.local.entity.InstallmentEntity>

    @Query("DELETE FROM installments WHERE id = :id")
    suspend fun deleteById(id: Long)

    /**
     * Al editar el gasto que abrió el plan, los plazos pendientes se
     * ponen al día con su comercio, categoría, importe y moneda.
     */
    @Query(
        "UPDATE installments SET merchant = :merchant, categoryId = :categoryId, " +
            "amountCents = :amountCents, currency = :currency " +
            "WHERE planId = :planId AND status = 'PENDING'"
    )
    suspend fun syncPendingForPlan(
        planId: Long,
        merchant: String?,
        categoryId: Long?,
        amountCents: Long,
        currency: String
    )

    /**
     * Repara pendientes creados antes de que el gasto origen tuviera el
     * comercio correcto (p.ej. "Ticket escaneado"): copian de él
     * comercio, categoría, importe y moneda.
     */
    @Query(
        "UPDATE installments SET " +
            "merchant = (SELECT merchant FROM expenses WHERE expenses.id = installments.planId), " +
            "categoryId = (SELECT categoryId FROM expenses WHERE expenses.id = installments.planId), " +
            "amountCents = (SELECT amountCents FROM expenses WHERE expenses.id = installments.planId), " +
            "currency = (SELECT currency FROM expenses WHERE expenses.id = installments.planId) " +
            "WHERE status = 'PENDING' AND planId IN (SELECT id FROM expenses)"
    )
    suspend fun resyncPendingFromPlans(): Int

    /** Pendientes cuyo gasto de origen (el que abrió el plan) ya no existe. */
    @Query(
        "DELETE FROM installments WHERE status = 'PENDING' " +
            "AND planId NOT IN (SELECT id FROM expenses)"
    )
    suspend fun deleteOrphanPending(): Int

    @Query("SELECT * FROM installments WHERE status = 'PENDING' ORDER BY dueDate")
    fun observePending(): Flow<List<InstallmentEntity>>

    @Query("DELETE FROM installments WHERE planId = :planId AND status = 'PENDING'")
    suspend fun deletePendingForPlan(planId: Long)
}
