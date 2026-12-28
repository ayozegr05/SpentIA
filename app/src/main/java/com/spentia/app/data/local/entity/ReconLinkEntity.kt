package com.spentia.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * RECON-01a: identity link between ONE CSV row (`transactionId`) and
 * ONE canonical expense (`expenseId`). A link is the durable record
 * that the CSV movement and the notification-captured movement are
 * the same operation — the expense keeps its own `sourcePackage`
 * (never rewritten) and the CSV `transaction_id` lives only here,
 * so reimporting the file recognises the row as ALREADY_IMPORTED
 * even if the expense's amount, merchant or date were later edited.
 *
 * Cardinality (approved design): at most ONE link per expense and
 * ONE per transactionId — corroborating notifications arriving later
 * update `seenSources`/`issuerEvidence` on the expense, never new
 * link rows.
 *
 * The snapshot fields persist everything a future undo needs (01c):
 * the CSV row itself and every absorbed notification's minimal data —
 * `capture_events` keeps no notification text and is never exported.
 */
@Entity(
    tableName = "recon_links",
    indices = [Index(value = ["transactionId"], unique = true),
        Index(value = ["expenseId"], unique = true)]
)
data class ReconLinkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** CSV `transaction_id` — the linked row's durable identity. */
    val transactionId: String,
    /** The canonical expense this CSV row was reconciled with. */
    val expenseId: Long,
    /** `import` = notification first, CSV later (canonical expense is
     *  a notification row). `capture` = CSV first (canonical row is
     *  the imported CSV expense). */
    val linkKind: String,
    /** Evidence level that authorised the link ("STRONG"). */
    val matchTier: String,
    /** JSON: per enriched field {"prev","new"} — undo reverts a field
     *  only while it still holds the introduced value. */
    val fieldsAdded: String? = null,
    /** CSV list of source packages the link added to seenSources —
     *  separable on undo without touching other provenance. */
    val sourcesAdded: String? = null,
    /** JSON snapshot of the CSV row — lets undo materialise it as its
     *  own expense without re-reading the file. */
    val csvSnapshot: String? = null,
    /** JSON list of absorbed notification events (package, postTime,
     *  amount, currency, merchant, rawText) for undo materialisation. */
    val captureEvents: String? = null,
    /** Canonical issuer token observed when the link was made. */
    val issuerObserved: String? = null,
    val linkedAt: Long = System.currentTimeMillis()
)

/**
 * RECON-01a: the user's explicit "keep separate" decision for a
 * (transactionId, expenseId) pair. Distinct from deleting a link —
 * the veto survives restarts, reimports and backup/restore and blocks
 * any future automatic link between the pair, until explicitly
 * revoked (row deleted). Identity is by ids, not field values: later
 * edits of the expense never weaken the veto; when an undo
 * materialises a new canonical row the veto is re-assigned to it in
 * the same transaction.
 */
@Entity(
    tableName = "recon_vetoes",
    indices = [Index(value = ["transactionId", "expenseId"], unique = true),
        Index("expenseId")]
)
data class ReconVetoEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val transactionId: String,
    val expenseId: Long,
    val createdAt: Long = System.currentTimeMillis()
)
