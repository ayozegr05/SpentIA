package com.spentia.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.spentia.app.data.local.entity.ReconLinkEntity
import com.spentia.app.data.local.entity.ReconVetoEntity

/** RECON-01a: CSV↔notification identity links and durable vetoes. */
@Dao
interface ReconDao {

    @Insert
    suspend fun insertLink(link: ReconLinkEntity): Long

    /** RECON-01b: a corroborating notification updates the SAME link
     *  (sourcesAdded + captureEvents) — never a second row. */
    @Update
    suspend fun updateLink(link: ReconLinkEntity)

    @Insert
    suspend fun insertVeto(veto: ReconVetoEntity): Long

    @Query("SELECT * FROM recon_links WHERE transactionId = :txId")
    suspend fun linkForTx(txId: String): ReconLinkEntity?

    @Query("SELECT * FROM recon_links WHERE expenseId = :expenseId")
    suspend fun linkForExpense(expenseId: Long): ReconLinkEntity?

    /** Every transactionId already consumed by a link — reimport of
     *  its CSV row must report ALREADY_IMPORTED. */
    @Query("SELECT transactionId FROM recon_links")
    suspend fun linkedTxIds(): List<String>

    /** Every expenseId that already owns a link (UNIQUE(expenseId)). */
    @Query("SELECT expenseId FROM recon_links")
    suspend fun linkedExpenseIds(): List<Long>

    /** Explicit keep-separate pairs honoured by the matcher. */
    @Query("SELECT transactionId, expenseId FROM recon_vetoes")
    suspend fun vetoedPairs(): List<VetoPair>

    data class VetoPair(val transactionId: String, val expenseId: Long)

    @Query("SELECT * FROM recon_links")
    suspend fun allLinks(): List<ReconLinkEntity>

    @Query("SELECT * FROM recon_vetoes")
    suspend fun allVetoes(): List<ReconVetoEntity>

    @Insert
    suspend fun insertAllLinks(links: List<ReconLinkEntity>)

    @Insert
    suspend fun insertAllVetoes(vetoes: List<ReconVetoEntity>)

    /** Cascade: deleting an expense kills its link and vetoes — the
     *  txid becomes free again (case A) or the CSV canonical row is
     *  gone (case B). */
    @Query("DELETE FROM recon_links WHERE expenseId = :expenseId")
    suspend fun deleteLinksForExpense(expenseId: Long): Int

    @Query("DELETE FROM recon_vetoes WHERE expenseId = :expenseId")
    suspend fun deleteVetoesForExpense(expenseId: Long): Int

    /** Hygiene for links/vetoes whose expense vanished through paths
     *  without the cascade (legacy data, direct deletes). */
    @Query(
        "DELETE FROM recon_links WHERE expenseId NOT IN " +
            "(SELECT id FROM expenses)"
    )
    suspend fun deleteOrphanLinks(): Int

    @Query(
        "DELETE FROM recon_vetoes WHERE expenseId NOT IN " +
            "(SELECT id FROM expenses)"
    )
    suspend fun deleteOrphanVetoes(): Int

    @Query("DELETE FROM recon_links")
    suspend fun deleteAllLinks()

    @Query("DELETE FROM recon_vetoes")
    suspend fun deleteAllVetoes()
}
