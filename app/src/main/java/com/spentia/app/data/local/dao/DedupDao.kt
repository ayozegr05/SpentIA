package com.spentia.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.spentia.app.data.local.entity.DedupLinkEntity
import com.spentia.app.data.local.entity.DedupVetoEntity
import com.spentia.app.data.local.entity.MerchantAliasEntity

/**
 * DEDUP-04: reversible manual unions of captured movements, durable
 * per-pair vetoes and user-confirmed merchant aliases.
 * The engine operations arrive in 04b; this DAO carries the storage
 * contract (backup, cascade, orphan hygiene, idempotent writes).
 */
@Dao
interface DedupDao {

    // ---------- dedup_links ----------

    @Insert
    suspend fun insertLink(link: DedupLinkEntity): Long

    @Update
    suspend fun updateLink(link: DedupLinkEntity)

    @Query("SELECT * FROM dedup_links WHERE id = :id")
    suspend fun linkById(id: Long): DedupLinkEntity?

    /** Every union where the expense is canonical — successive
     *  unions (A←B, A←C) each keep their own row. */
    @Query("SELECT * FROM dedup_links WHERE canonicalExpenseId = :expenseId")
    suspend fun linksForCanonical(expenseId: Long): List<DedupLinkEntity>

    @Query("SELECT * FROM dedup_links WHERE absorbedExpenseId = :expenseId")
    suspend fun linkForAbsorbed(expenseId: Long): DedupLinkEntity?

    @Query("DELETE FROM dedup_links WHERE id = :id")
    suspend fun deleteLinkById(id: Long): Int

    // ---------- dedup_vetoes ----------

    /** Inserts the veto with the pair normalized (A < B) — the
     *  symmetric pair can never accumulate two rows. */
    suspend fun insertVeto(veto: DedupVetoEntity): Long =
        insertVetoRaw(veto.normalized())

    @Insert
    suspend fun insertVetoRaw(veto: DedupVetoEntity): Long

    @Query("SELECT * FROM dedup_vetoes WHERE id = :id")
    suspend fun vetoById(id: Long): DedupVetoEntity?

    @Query(
        "SELECT * FROM dedup_vetoes WHERE " +
            "(expenseIdA = :a AND expenseIdB = :b) OR " +
            "(expenseIdA = :b AND expenseIdB = :a)"
    )
    suspend fun vetoForPair(a: Long, b: Long): DedupVetoEntity?

    /** Explicit revocation — the pair becomes evaluable again. */
    @Query("DELETE FROM dedup_vetoes WHERE id = :id")
    suspend fun deleteVetoById(id: Long): Int

    // ---------- merchant_aliases ----------

    /** Inserts the alias with endpoints normalized — a symmetric
     *  pair confirmed in either order stores exactly one row. */
    suspend fun insertAlias(alias: MerchantAliasEntity): Long =
        insertAliasRaw(alias.normalized())

    @Insert
    suspend fun insertAliasRaw(alias: MerchantAliasEntity): Long

    @Query("SELECT * FROM merchant_aliases WHERE id = :id")
    suspend fun aliasById(id: Long): MerchantAliasEntity?

    /** Exact normalized endpoint pair — dedup before insert so a
     *  repeated confirmation can never hit the UNIQUE index. */
    @Query(
        "SELECT * FROM merchant_aliases WHERE identityA = :identityA " +
            "AND pkgA = :pkgA AND identityB = :identityB AND pkgB = :pkgB"
    )
    suspend fun aliasForEndpoints(
        identityA: String, pkgA: String, identityB: String, pkgB: String
    ): MerchantAliasEntity?

    @Query("SELECT * FROM merchant_aliases")
    suspend fun allAliases(): List<MerchantAliasEntity>

    /** Explicit revocation — future evaluations require lexical
     *  corroboration again; past unions stay individually undoable. */
    @Query("DELETE FROM merchant_aliases WHERE id = :id")
    suspend fun deleteAliasById(id: Long): Int

    // ---------- backup / cascade / hygiene ----------

    @Query("SELECT * FROM dedup_links")
    suspend fun allLinks(): List<DedupLinkEntity>

    @Query("SELECT * FROM dedup_vetoes")
    suspend fun allVetoes(): List<DedupVetoEntity>

    @Insert
    suspend fun insertAllLinks(links: List<DedupLinkEntity>)

    @Insert
    suspend fun insertAllVetoes(vetoes: List<DedupVetoEntity>)

    @Insert
    suspend fun insertAllAliases(aliases: List<MerchantAliasEntity>)

    /** Cascade: links die with their canonical or absorbed expense;
     *  pair vetoes die with either endpoint. */
    @Query(
        "DELETE FROM dedup_links WHERE canonicalExpenseId = :expenseId " +
            "OR absorbedExpenseId = :expenseId"
    )
    suspend fun deleteLinksForExpense(expenseId: Long): Int

    @Query(
        "DELETE FROM dedup_vetoes WHERE expenseIdA = :expenseId " +
            "OR expenseIdB = :expenseId"
    )
    suspend fun deleteVetoesForExpense(expenseId: Long): Int

    /** Hygiene for rows whose canonical/absorbed expense vanished
     *  through paths without the cascade. */
    @Query(
        "DELETE FROM dedup_links WHERE canonicalExpenseId NOT IN " +
            "(SELECT id FROM expenses)"
    )
    suspend fun deleteOrphanLinks(): Int

    @Query(
        "DELETE FROM dedup_vetoes WHERE expenseIdA NOT IN " +
            "(SELECT id FROM expenses) OR expenseIdB NOT IN " +
            "(SELECT id FROM expenses)"
    )
    suspend fun deleteOrphanVetoes(): Int

    @Query("DELETE FROM dedup_links")
    suspend fun deleteAllLinks()

    @Query("DELETE FROM dedup_vetoes")
    suspend fun deleteAllVetoes()

    @Query("DELETE FROM merchant_aliases")
    suspend fun deleteAllAliases()
}

private fun DedupVetoEntity.normalized() =
    if (expenseIdA < expenseIdB) this else copy(
        expenseIdA = expenseIdB, expenseIdB = expenseIdA
    )

private fun MerchantAliasEntity.normalized() =
    if (identityA < identityB ||
        (identityA == identityB && pkgA <= pkgB)
    ) this else copy(
        identityA = identityB, pkgA = pkgB,
        identityB = identityA, pkgB = pkgA,
        labelA = labelB, labelB = labelA
    )
