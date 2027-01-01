package com.spentia.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Notification-event identity record (DEDUP-01a).
 *
 * A capture event is a NOTIFICATION delivery — never proof of a
 * financial transaction. [sbnKey] is the Android StatusBarNotification
 * key: the same key on a later delivery means the source app updated or
 * reposted the same notification, not a new purchase. [contentHash] only
 * collapses literal replays; two legitimate purchases can share text.
 *
 * Rows are operational metadata: not exported in backups, invalidated
 * on restore, and pruned after [PaymentCapture]'s retention window.
 * [expenseId] is informational correlation only — matching decisions
 * never depend on it, so expense deletion can't corrupt dedup state.
 */
@Entity(
    tableName = "capture_events",
    indices = [Index("sourcePackage", "sbnKey"), Index("recordedAt")]
)
data class CaptureEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sourcePackage: String,
    val sbnKey: String?,
    val postTime: Long,
    val contentHash: Long,
    val outcome: String,
    val reason: String? = null,
    val expenseId: Long? = null,
    val recordedAt: Long = System.currentTimeMillis()
)

object CaptureOutcome {
    const val INSERTED = "inserted"
    const val MERGED = "merged"
    const val DISCARDED = "discarded"
    const val ADJUSTED = "adjusted"
    const val RELEASED = "released"
    /** GMAIL-01b observation mode: consistent financial sender seen by
     *  the API channel — record only, zero financial effect. */
    const val OBSERVED = "observed"

    /** GMAIL-01c: consistent mail processed into a review item — zero
     *  financial effect until explicit user confirmation. */
    const val REVIEW = "review"

    /** GMAIL-01c: consistent mail processed into a plan proposal —
     *  never an expense nor invented installments (§4.2). */
    const val PROPOSAL = "proposal"
}
