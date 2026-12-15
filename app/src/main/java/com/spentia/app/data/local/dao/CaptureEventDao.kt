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
            "AND sbnKey = :sbnKey ORDER BY recordedAt DESC LIMIT 1"
    )
    suspend fun findByKey(pkg: String, sbnKey: String): CaptureEventEntity?

    @Query("DELETE FROM capture_events WHERE recordedAt < :cutoff")
    suspend fun deleteBefore(cutoff: Long): Int

    @Query("DELETE FROM capture_events")
    suspend fun deleteAll()

    @Query("SELECT * FROM capture_events ORDER BY id DESC")
    suspend fun getAll(): List<CaptureEventEntity>
}
