package com.spentia.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.spentia.app.data.local.entity.MailIdentityEntity
import com.spentia.app.data.local.entity.MailPlanProposalEntity
import com.spentia.app.data.local.entity.NotifReviewItemEntity
import kotlinx.coroutines.flow.Flow

/** GMAIL-01c: durable mail identities and plan proposals (§4.1/§4.2.1). */
@Dao
interface MailDao {

    // ---------- mail_identities ----------

    @Query("SELECT * FROM mail_identities WHERE messageKey = :key")
    suspend fun identityByKey(key: String): MailIdentityEntity?

    /**
     * Idempotent insert: UNIQUE(messageKey) — returns the row id or
     * -1 when the mail already has its row (reprocessing never
     * duplicates the review item).
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIdentity(identity: MailIdentityEntity): Long

    @Update
    suspend fun updateIdentity(identity: MailIdentityEntity)

    @Query("SELECT * FROM mail_identities")
    suspend fun allIdentities(): List<MailIdentityEntity>

    /** GMAIL-01d audit: invalidation-driven stream for the open
     *  review surface — Room re-emits only when the table actually
     *  changes, so worker writes arrive without polling. */
    @Query("SELECT * FROM mail_identities")
    fun observeIdentities(): Flow<List<MailIdentityEntity>>

    /** Rows currently anchoring an expense — the transition-mode
     *  overlap search reads these (§4.5.1). */
    @Query("SELECT * FROM mail_identities WHERE expenseId IS NOT NULL")
    suspend fun attachedIdentities(): List<MailIdentityEntity>

    /** The durable proof that the Gmail API channel was once active
     *  (§4.5.1) — the table itself is the transition-mode flag. */
    @Query("SELECT COUNT(*) FROM mail_identities")
    suspend fun identityCount(): Long

    @Query("SELECT * FROM mail_identities WHERE expenseId = :expenseId")
    suspend fun identitiesForExpense(expenseId: Long): List<MailIdentityEntity>

    // ---------- mail_plan_proposals ----------

    @Query("SELECT * FROM mail_plan_proposals WHERE messageKey = :key")
    suspend fun proposalByKey(key: String): MailPlanProposalEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertProposal(proposal: MailPlanProposalEntity): Long

    @Update
    suspend fun updateProposal(proposal: MailPlanProposalEntity)

    @Query("SELECT * FROM mail_plan_proposals")
    suspend fun allProposals(): List<MailPlanProposalEntity>

    @Query("SELECT * FROM mail_plan_proposals")
    fun observeProposals(): Flow<List<MailPlanProposalEntity>>

    @Query(
        "SELECT * FROM mail_plan_proposals WHERE status IN " +
            "('PROPOSAL', 'CONFIRMED')"
    )
    suspend fun openProposals(): List<MailPlanProposalEntity>

    /** ANCHORED/CONFIRMED proposals whose anchor (candidateExpenseId)
     *  is [planId] — detects a plan BORN from a mail for the §4.3.2
     *  symmetric guard. */
    @Query(
        "SELECT * FROM mail_plan_proposals WHERE candidateExpenseId = :planId " +
            "AND status IN ('CONFIRMED', 'ANCHORED')"
    )
    suspend fun proposalsAnchoredOn(planId: Long): List<MailPlanProposalEntity>

    // ---------- notif_review_items (§4.5.1 transition inbox) ----------

    /** Idempotent insert: UNIQUE(sbnKey, postTime, contentHash) — an
     *  exact redelivery never duplicates the review item, while a new
     *  postTime is a potentially distinct payment and survives. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertReviewItem(item: NotifReviewItemEntity): Long

    @Query("SELECT * FROM notif_review_items WHERE id = :id")
    suspend fun reviewItemById(id: Long): NotifReviewItemEntity?

    @Query("SELECT * FROM notif_review_items")
    suspend fun allReviewItems(): List<NotifReviewItemEntity>

    @Query("SELECT * FROM notif_review_items")
    fun observeReviewItems(): Flow<List<NotifReviewItemEntity>>

    @Update
    suspend fun updateReviewItem(item: NotifReviewItemEntity)

    @Query("DELETE FROM notif_review_items")
    suspend fun deleteAllReviewItems()

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertReviewItems(rows: List<NotifReviewItemEntity>)

    // ---------- backup v8 ----------

    @Query("DELETE FROM mail_identities")
    suspend fun deleteAllIdentities()

    @Query("DELETE FROM mail_plan_proposals")
    suspend fun deleteAllProposals()

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIdentities(rows: List<MailIdentityEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertProposals(rows: List<MailPlanProposalEntity>)
}
