package com.spentia.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.spentia.app.data.local.entity.FxRateEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface FxRateDao {

    @Query("SELECT * FROM fx_rates WHERE requestDate IN (:dates)")
    suspend fun ratesForDates(dates: List<String>): List<FxRateEntity>

    @Query("SELECT * FROM fx_rates")
    suspend fun getAll(): List<FxRateEntity>

    /** Provisional rows pending revalidation (grouped by requestDate). */
    @Query("SELECT DISTINCT requestDate FROM fx_rates WHERE pinned = 0")
    suspend fun pendingRequestDates(): List<String>

    /**
     * Insert-if-absent: a cached row is never overwritten. A pinned row
     * stays pinned forever; a provisional row is REPLACED only when a
     * later fetch finally proves the definitive rate (see
     * [promotePinned]).
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(rates: List<FxRateEntity>): List<Long>

    /**
     * Provisional -> pinned promotion. Only ever turns provisional rows
     * into pinned ones with the freshly confirmed values — a pinned row
     * is immutable by construction (there is no update path to it).
     */
    @Query(
        "UPDATE fx_rates SET effectiveDate = :effectiveDate, " +
            "rateMicros = :rateMicros, pinned = 1, fetchedAt = :fetchedAt " +
            "WHERE requestDate = :requestDate AND base = :base " +
            "AND quote = :quote AND pinned = 0"
    )
    suspend fun promotePinned(
        requestDate: String,
        base: String,
        quote: String,
        effectiveDate: String,
        rateMicros: Long,
        fetchedAt: Long
    ): Int

    @Query("DELETE FROM fx_rates")
    suspend fun deleteAll()

    /** Bumped by FxRateRepository whenever the cache changes. */
    @Query("SELECT COUNT(*) FROM fx_rates")
    fun observeCount(): Flow<Int>
}
