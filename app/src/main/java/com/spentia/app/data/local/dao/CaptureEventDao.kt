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

    /** DEDUP-04a: identity candidates for a persisted event ref —
     *  narrows to (package, sbnKey) so the engine can apply the exact
     *  four-field match and the uniqueness guard. `sbnKey=null`
     *  resolves only events whose key is also NULL. */
    @Query(
        "SELECT * FROM capture_events WHERE sourcePackage = :pkg " +
            "AND (sbnKey = :sbnKey OR (sbnKey IS NULL AND :sbnKey IS NULL))"
    )
    suspend fun candidatesFor(pkg: String, sbnKey: String?): List<CaptureEventEntity>

    /** DEDUP-04b: every event currently correlated with an expense —
     *  a manual union re-points them to the canonical row. */
    @Query("SELECT * FROM capture_events WHERE expenseId = :expenseId")
    suspend fun eventsForExpense(expenseId: Long): List<CaptureEventEntity>

    /** DEDUP-04b: re-point one event's informational correlation to a
     *  different expense (union/unmerge bookkeeping). */
    @Query("UPDATE capture_events SET expenseId = :expenseId WHERE id = :id")
    suspend fun repointTo(id: Long, expenseId: Long?)

    /** GMAIL-01c: every event of one source — the OBSERVED-row
     *  reprocessing scan of the 01b upgrade path. */
    @Query("SELECT * FROM capture_events WHERE sourcePackage = :pkg")
    suspend fun findBySource(pkg: String): List<CaptureEventEntity>
}
