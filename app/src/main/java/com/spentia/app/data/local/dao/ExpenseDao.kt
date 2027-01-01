package com.spentia.app.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.spentia.app.data.local.entity.ExpenseEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ExpenseDao {

    @Insert
    suspend fun insert(expense: ExpenseEntity): Long

    @Update
    suspend fun update(expense: ExpenseEntity)

    @Delete
    suspend fun delete(expense: ExpenseEntity)

    @Query("DELETE FROM expenses WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM expenses WHERE sourcePackage = :sourcePackage")
    suspend fun deleteBySource(sourcePackage: String): Int

    @Query("UPDATE expenses SET note = NULL WHERE note IN ('Escaneado de ticket', 'Escaneado de captura')")
    suspend fun clearLegacyScanNotes(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(expenses: List<ExpenseEntity>)

    @Query("SELECT * FROM expenses WHERE id = :id")
    suspend fun getById(id: Long): ExpenseEntity?

    @Query("SELECT * FROM expenses ORDER BY timestamp DESC")
    suspend fun getAll(): List<ExpenseEntity>

    @Query("DELETE FROM expenses")
    suspend fun deleteAll()

    @Query("SELECT * FROM expenses ORDER BY timestamp DESC")
    fun observeAll(): Flow<List<ExpenseEntity>>

    @Query("SELECT * FROM expenses WHERE timestamp BETWEEN :from AND :to ORDER BY timestamp DESC")
    fun observeBetween(from: Long, to: Long): Flow<List<ExpenseEntity>>

    @Query("SELECT * FROM expenses WHERE timestamp BETWEEN :from AND :to ORDER BY timestamp DESC")
    suspend fun getBetween(from: Long, to: Long): List<ExpenseEntity>

    // Los totales solo cuentan movimientos definitivos (chargeState
    // NULL): las retenciones PENDING y los cargos RELEASED no son
    // gasto real (DEDUP-01b).
    @Query(
        "SELECT COALESCE(SUM(amountCents), 0) FROM expenses " +
            "WHERE timestamp BETWEEN :from AND :to AND chargeState IS NULL"
    )
    fun observeTotalCentsBetween(from: Long, to: Long): Flow<Long>

    @Query(
        "SELECT COUNT(*) FROM expenses WHERE timestamp BETWEEN :from AND :to " +
            "AND chargeState IS NULL"
    )
    fun observeCountBetween(from: Long, to: Long): Flow<Int>

    @Query("UPDATE expenses SET categoryId = NULL WHERE categoryId = :categoryId")
    suspend fun clearCategory(categoryId: Long)

    @Query("UPDATE expenses SET tripId = NULL WHERE tripId = :tripId")
    suspend fun clearTrip(tripId: Long)

    @Query(
        "UPDATE expenses SET categoryId = :categoryId " +
            "WHERE merchant LIKE '%' || :keyword || '%' OR rawText LIKE '%' || :keyword || '%'"
    )
    suspend fun recategorizeByKeyword(keyword: String, categoryId: Long): Int

    @Query(
        "SELECT COALESCE(SUM(amountCents), 0) FROM expenses " +
            "WHERE categoryId = :categoryId AND timestamp BETWEEN :from AND :to " +
            "AND chargeState IS NULL"
    )
    suspend fun sumCategoryBetween(categoryId: Long, from: Long, to: Long): Long

    @Query(
        "SELECT * FROM expenses WHERE amountCents = :cents AND currency = :currency " +
            "AND timestamp BETWEEN :since AND :until ORDER BY timestamp DESC"
    )
    suspend fun findRecentCandidates(
        cents: Long, currency: String, since: Long, until: Long
    ): List<ExpenseEntity>

    @Query("SELECT * FROM expenses WHERE sourcePackage = :pkg AND timestamp >= :since")
    suspend fun getBySourceSince(pkg: String, since: Long): List<ExpenseEntity>

    /** Retenciones identificadas sin resolver de una fuente (DEDUP-01b). */
    @Query(
        "SELECT * FROM expenses WHERE sourcePackage = :pkg " +
            "AND chargeState = 'PENDING'"
    )
    suspend fun findPendingHolds(pkg: String): List<ExpenseEntity>

    /** Promoción de retenciones vencidas a liquidadas (timeout). */
    @Query(
        "UPDATE expenses SET chargeState = NULL " +
            "WHERE chargeState = 'PENDING' AND timestamp < :before"
    )
    suspend fun settleStaleHolds(before: Long): Int

    @Query("SELECT * FROM expenses WHERE timestamp >= :since AND sourcePackage != :excludePkg")
    suspend fun findRecentFromOtherSources(since: Long, excludePkg: String): List<ExpenseEntity>

    /** CSV-01: stable source identity for idempotent reimports. */
    @Query(
        "SELECT * FROM expenses WHERE sourcePackage = :pkg " +
            "AND externalId = :externalId LIMIT 1"
    )
    suspend fun findByExternalId(pkg: String, externalId: String): ExpenseEntity?

    /**
     * CSV-01: every externalId already imported from a source —
     * GLOBAL, not windowed: a stored movement's date may have been
     * edited outside the file's range and the row must still be
     * recognised as already imported.
     */
    @Query(
        "SELECT externalId FROM expenses WHERE sourcePackage = :pkg " +
            "AND externalId IS NOT NULL"
    )
    suspend fun externalIdsFor(pkg: String): List<String>

    /** GMAIL-01c: durable identity check across every source — a
     *  materialised mail movement carries `externalId = messageKey`
     *  regardless of which package the row bears. */
    @Query("SELECT COUNT(*) FROM expenses WHERE externalId = :externalId")
    suspend fun countByExternalId(externalId: String): Long

    /** GMAIL-01c: expenses whose externalId is a mail identity —
     *  the transition-mode overlap search (§4.5.1). */
    @Query("SELECT * FROM expenses WHERE externalId LIKE 'gmail:%'")
    suspend fun mailAnchoredExpenses(): List<ExpenseEntity>
}
