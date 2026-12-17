package com.spentia.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.spentia.app.data.local.entity.CaptureEventEntity

@Dao
interface CaptureEventDao {

    @Insert
    suspend fun insert(event: CaptureEventEntity): Long

    @Query(
        "SELECT * FROM capture_events WHERE sourcePackage = :pkg " +
            "AND sbnKey = :sbnKey"
    )
    suspend fun findByKey(pkg: String, sbnKey: String): List<CaptureEventEntity>

    @Query("DELETE FROM capture_events WHERE recordedAt < :cutoff")
    suspend fun deleteBefore(cutoff: Long): Int

    // Publicación original de la evidencia bancaria de un movimiento:
    // la ventana retención→ajuste se mide entre postTimes reales, no
    // entre postTime y hora de procesamiento (DEDUP-01b, auditoría).
    @Query(
        "SELECT MIN(postTime) FROM capture_events " +
            "WHERE expenseId = :expenseId AND sourcePackage = :pkg"
    )
    suspend fun earliestPostTimeForExpense(expenseId: Long, pkg: String): Long?

    @Query("DELETE FROM capture_events")
    suspend fun deleteAll()

    @Query("UPDATE capture_events SET expenseId = NULL")
    suspend fun clearExpenseLinks()

    @Query("SELECT * FROM capture_events ORDER BY id DESC")
    suspend fun getAll(): List<CaptureEventEntity>
}
