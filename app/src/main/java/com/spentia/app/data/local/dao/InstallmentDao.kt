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

    @Update
    suspend fun update(item: InstallmentEntity)

    @Query("SELECT * FROM installments WHERE id = :id")
    suspend fun getById(id: Long): InstallmentEntity?

    @Query("SELECT * FROM installments WHERE status = 'PENDING' ORDER BY dueDate")
    suspend fun getPending(): List<InstallmentEntity>

    @Query("SELECT * FROM installments WHERE planId = :planId ORDER BY number")
    suspend fun getByPlan(planId: Long): List<InstallmentEntity>

    @Query("DELETE FROM installments WHERE id = :id")
    suspend fun deleteById(id: Long)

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
