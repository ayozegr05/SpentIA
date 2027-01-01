package com.spentia.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * GMAIL-01c (design GMAIL-01 §4.2.1): durable proposal of an
 * installment plan parsed from a mail. A mail proposal can NEVER be
 * an `InstallmentEntity` — `planId` there is the id of the real anchor
 * expense, and fabricating an anchor would mean creating a confirmed
 * expense (forbidden) or an orphan planId (breaks the semantics).
 *
 * Lifecycle: PROPOSAL → CONFIRMED / REJECTED; CONFIRMED → ANCHORED;
 * EXPIRED. REJECTED/EXPIRED stay as records — a re-read of the same
 * mail never re-proposes (dedupe by [messageKey]).
 *
 * - PROPOSAL: visible for review; zero financial mutations.
 * - CONFIRMED waiting for anchor: an installment-1-shaped movement
 *   only PROPOSES the anchoring — `installments` are created with
 *   planId = that real expense only after the §4.3.2 evidence
 *   (verifiable common reference or explicit user confirmation),
 *   then the row passes to ANCHORED.
 * - [anchorEvidence] NULL until anchored; then "user-confirmed" or
 *   the verified common reference that authorised the link.
 *
 * [scheduleJson] carries the real extracted breakdown (never invented
 * amounts or dates) plus the parse evidence (merchant, currency,
 * references) — the table schema stays the approved minimum.
 */
@Entity(
    tableName = "mail_plan_proposals",
    indices = [Index(value = ["messageKey"], unique = true)]
)
data class MailPlanProposalEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val messageKey: String,
    val totalCents: Long? = null,
    val installmentsNo: Int? = null,
    val installmentCents: Long? = null,
    val scheduleJson: String? = null,
    val candidateExpenseId: Long? = null,
    val status: String,
    val anchorEvidence: String? = null,
    val createdAt: Long,
    val decidedAt: Long? = null
) {
    companion object {
        const val PROPOSAL = "PROPOSAL"
        const val CONFIRMED = "CONFIRMED"
        const val REJECTED = "REJECTED"
        const val ANCHORED = "ANCHORED"
        const val EXPIRED = "EXPIRED"

        /** anchorEvidence value when the user explicitly confirmed. */
        const val EVIDENCE_USER_CONFIRMED = "user-confirmed"
    }
}
