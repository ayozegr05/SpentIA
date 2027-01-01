package com.spentia.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * GMAIL-01c §4.5.1 (audit): durable review item of a Gmail-app
 * notification captured in TRANSITION mode (API disconnected, no
 * explicit consent). `capture_events` is pruned at 30 days and never
 * exported — it cannot be the only record of a payment still pending
 * review. This table survives pruning, restart, reimport and travels
 * in backup v8 so the user can later confirm "same payment" (attach
 * provenance to the existing movement) or "distinct payment" (an
 * explicit, user-authorised capture). NOTHING here is an automatic
 * financial write: insertion is metadata-only, and both confirmation
 * operations are explicit user decisions.
 *
 * Dedupe identity: (sbnKey, contentHash) — a republication of the
 * same notification content under the same key is the same review
 * item even when Android assigns a new postTime.
 *
 * Rows are never deleted by the engine: a decision is user data.
 */
@Entity(
    tableName = "notif_review_items",
    indices = [Index(value = ["sbnKey", "contentHash"], unique = true)]
)
data class NotifReviewItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sbnKey: String?,
    val postTime: Long,
    val contentHash: Long,
    /** Parsed evidence snapshot — only what the notification
     *  literally stated; null when unreadable. */
    val amountCents: Long? = null,
    val currency: String? = null,
    val merchant: String? = null,
    /** Notification text as captured — the same evidence a normal
     *  capture would persist in the expense itself. */
    val rawText: String? = null,
    /** Overlap candidates counted at capture time — review context,
     *  recomputed live at review time (§4.5.1). */
    val overlapCount: Int = 0,
    /** PENDING / CONFIRMED_SAME / CONFIRMED_DISTINCT. */
    val status: String,
    /** CONFIRMED_SAME → the existing movement the user attached the
     *  notification to; CONFIRMED_DISTINCT → the expense created by
     *  the explicit user capture. */
    val expenseId: Long? = null,
    val createdAt: Long,
    val decidedAt: Long? = null
) {
    companion object {
        const val PENDING = "PENDING"
        const val CONFIRMED_SAME = "CONFIRMED_SAME"
        const val CONFIRMED_DISTINCT = "CONFIRMED_DISTINCT"
    }
}
