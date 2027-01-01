package com.spentia.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * GMAIL-01c (design GMAIL-01 §4.1): durable identity of a processed
 * mail event. `capture_events` is pruned at 30 days and never exported,
 * so it cannot be the only idempotency guarantee — this table survives
 * pruning, restore and re-sync, and travels in backup v8.
 *
 * - [messageKey] `"gmail:{accountHash}:{messageId}"` — UNIQUE, one row
 *   per mail ever processed. N messages can anchor to the SAME expense
 *   (plan mail + charge mail + reminder of one payment): no unique
 *   constraint on [expenseId].
 * - [status] only knows the two decision states of the approved
 *   schema (ATTACHED / VETOED). A freshly processed review item is
 *   written as VETOED (literally "no current anchor") with empty
 *   [vetoedExpenseIds] and NULL [decidedAt] — the undecided state is
 *   exactly that combination, never confusable with a user veto,
 *   which always leaves at least one vetoed pair and a decision
 *   timestamp.
 * - [snapshotJson] minimal parsed fields (amount, currency, merchant,
 *   date, references) — materialisation never re-reads Gmail.
 *
 * Rows are never deleted: a veto is data, an attachment is data, and
 * even a discarded-candidate history must survive reprocessing.
 */
@Entity(
    tableName = "mail_identities",
    indices = [Index(value = ["messageKey"], unique = true), Index("expenseId")]
)
data class MailIdentityEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val messageKey: String,
    val accountHash: String,
    val expenseId: Long? = null,
    /** JSON array of expense ids vetoed PER PAIR (§4.1.1): the veto is
     *  M↔A, never the whole mail — authorising M→B later keeps [A]
     *  intact here. */
    val vetoedExpenseIds: String = "[]",
    /** ATTACHED / VETOED — see class doc for the undecided encoding. */
    val status: String,
    val snapshotJson: String? = null,
    val linkedAt: Long? = null,
    val decidedAt: Long? = null
) {
    companion object {
        const val ATTACHED = "ATTACHED"
        const val VETOED = "VETOED"
    }
}
