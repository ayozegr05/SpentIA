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

    @Query("SELECT * FROM recon_links WHERE id = :id")
    suspend fun linkById(id: Long): ReconLinkEntity?

    @Query("SELECT * FROM recon_links WHERE transactionId = :txId")
    suspend fun linkForTx(txId: String): ReconLinkEntity?

    @Query("SELECT * FROM recon_links WHERE expenseId = :expenseId")
    suspend fun linkForExpense(expenseId: Long): ReconLinkEntity?

    /** RECON-01c: undo removes the link inside its transaction — the
     *  veto written in the same op is what makes the separation
     *  durable, never the bare link deletion. */
    @Query("DELETE FROM recon_links WHERE id = :id")
    suspend fun deleteLinkById(id: Long): Int

    /** RECON-01c: explicit revocation — the pair becomes evaluable
     *  again. The row is deleted; its disappearance IS the record. */
    @Query("DELETE FROM recon_vetoes WHERE id = :id")
    suspend fun deleteVetoById(id: Long): Int

    /** RECON-01c: an undo 'capture' materialisation re-points this
     *  pair's veto to the materialised expense in the same tx — the
     *  veto follows the notification movement, not the CSV row. */
    @Query(
        "UPDATE recon_vetoes SET expenseId = :newExpenseId " +
            "WHERE transactionId = :txId AND expenseId = :oldExpenseId"
    )
    suspend fun reassignVeto(txId: String, oldExpenseId: Long, newExpenseId: Long): Int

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

    @Query("SELECT * FROM recon_vetoes WHERE id = :id")
    suspend fun vetoById(id: Long): ReconVetoEntity?

    /** DEDUP-04b: the single effective veto row of a (txid, expense)
     *  pair (UNIQUE) — the shared resource veto claims track. */
    @Query(
        "SELECT * FROM recon_vetoes WHERE transactionId = :txId " +
            "AND expenseId = :expenseId"
    )
    suspend fun vetoForPair(txId: String, expenseId: Long): ReconVetoEntity?

    /** DEDUP-04b: every veto row owned by an expense — a union
     *  re-assigns them to the canonical row as claims (§8.2a). */
    @Query("SELECT * FROM recon_vetoes WHERE expenseId = :expenseId")
    suspend fun vetoesForExpense(expenseId: Long): List<ReconVetoEntity>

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
