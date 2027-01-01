package com.spentia.app.core

import androidx.room.withTransaction
import kotlinx.coroutines.sync.withLock
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.NotifReviewItemEntity

/**
 * GMAIL-01c §4.5.1 (audit): explicit user operations over the durable
 * transition-mode notification inbox. Nothing here runs automatically
 * — the capture path only ever INSERTS pending items (metadata); both
 * confirmations are deliberate user decisions, transactional and
 * idempotent:
 *
 * - **Same payment**: the notification corresponds to an existing
 *   movement — the gmail provenance token joins its `seenSources`
 *   (never a second movement).
 * - **Distinct payment**: the notification is a real uncaptured
 *   payment — the user-authorised capture materialises exactly one
 *   expense from the persisted evidence, idempotent by externalId.
 */
object TransitionReview {

    sealed interface OpResult {
        data object Done : OpResult
        data class Rejected(val reason: String) : OpResult
    }

    /** "Same payment as this movement" — attaches the notification
     *  provenance to an existing expense. Never creates anything. */
    suspend fun confirmSamePayment(
        db: SpentIADatabase,
        itemId: Long,
        expenseId: Long
    ): OpResult = PaymentCapture.captureMutex.withLock {
        db.withTransaction {
            val item = db.mailDao().reviewItemById(itemId)
                ?: return@withTransaction OpResult.Rejected("unknown_item")
            val expense = db.expenseDao().getById(expenseId)
                ?: return@withTransaction OpResult.Rejected("unknown_expense")
            if (item.status == NotifReviewItemEntity.CONFIRMED_SAME &&
                item.expenseId == expenseId
            ) {
                return@withTransaction OpResult.Done // idempotent re-confirm
            }
            if (item.status == NotifReviewItemEntity.CONFIRMED_DISTINCT) {
                // The user already confirmed this notification as a
                // DISTINCT payment and an expense was materialised
                // from it. Reversing to "same payment" would leave
                // that materialised expense behind as a duplicate of
                // the same payment — explicit conflict, zero writes.
                return@withTransaction OpResult.Rejected(
                    "already_confirmed_distinct"
                )
            }
            // Moving the decision: drop provenance from the previous
            // anchor first (same rule as mail attachments).
            if (item.status == NotifReviewItemEntity.CONFIRMED_SAME &&
                item.expenseId != null && item.expenseId != expenseId
            ) {
                // Audit (shared provenance): the token only leaves the
                // previous anchor when NO gmail evidence links to it
                // any more — other confirmed notifications, attached
                // mails or its own gmail/notif origin all keep it.
                MailReconciliation.stripGmailTokenIfOrphaned(
                    db, item.expenseId,
                    excludingReviewItemId = item.id
                )
            }
            val updated = expense.copy(
                seenSources = PaymentCapture.appendSource(
                    expense, PaymentCapture.GMAIL_PKG
                ),
                payMethod = expense.payMethod ?: "PayPal"
            )
            if (updated != expense) db.expenseDao().update(updated)
            db.mailDao().updateReviewItem(
                item.copy(
                    status = NotifReviewItemEntity.CONFIRMED_SAME,
                    expenseId = expenseId,
                    decidedAt = System.currentTimeMillis()
                )
            )
            OpResult.Done
        }
    }

    /** "Distinct payment" — user-authorised capture of exactly one
     *  expense from the persisted notification evidence. Idempotent:
     *  the externalId `notif:{sbnKey}:{postTime}:{contentHash}` makes
     *  retries adopt the existing row instead of duplicating. */
    suspend fun confirmDistinctPayment(
        db: SpentIADatabase,
        itemId: Long
    ): OpResult = PaymentCapture.captureMutex.withLock {
        db.withTransaction {
            val item = db.mailDao().reviewItemById(itemId)
                ?: return@withTransaction OpResult.Rejected("unknown_item")
            if (item.status == NotifReviewItemEntity.CONFIRMED_DISTINCT &&
                item.expenseId != null
            ) {
                return@withTransaction OpResult.Done // idempotent
            }
            if (item.status == NotifReviewItemEntity.CONFIRMED_SAME) {
                // The user already said this notification IS an
                // existing movement — materialising a second one would
                // duplicate the payment. Explicit conflict.
                return@withTransaction OpResult.Rejected(
                    "already_confirmed_same"
                )
            }
            when (item.messageClass) {
                // A future reminder is evidence of a plan, never of a
                // charge — it must NEVER materialise into a performed
                // expense through this path either (audit).
                "UPCOMING" -> return@withTransaction OpResult.Rejected(
                    "upcoming_not_chargeable"
                )
                // An ambiguous plan total never proves an installment
                // amount — no expense from this evidence.
                "PLAN_TOTAL_AMBIGUOUS" -> return@withTransaction OpResult.Rejected(
                    "plan_total_not_chargeable"
                )
            }
            val cents = item.amountCents
                ?: return@withTransaction OpResult.Rejected("no_amount")
            val currency = item.currency
                ?: return@withTransaction OpResult.Rejected("no_currency")
            // Audit: the persisted evidence is classified exactly like
            // the live capture path — a credited refund is a REFUND
            // movement, never an expense, and a requested/announced
            // refund (money not yet credited) never materialises at
            // all through this path either.
            val movement = when (val mc = com.spentia.app.data.parser
                .NotificationParser.detectMovementClass(item.rawText.orEmpty())
            ) {
                com.spentia.app.data.parser.NotificationParser
                    .MovementClass.PendingRefund ->
                    return@withTransaction OpResult.Rejected(
                        "pending_refund_not_chargeable"
                    )
                is com.spentia.app.data.parser.NotificationParser
                    .MovementClass.Classified -> mc
            }
            val extId = "notif:${item.sbnKey}:${item.postTime}:${item.contentHash}"
            db.expenseDao().countByExternalId(extId).let {
                if (it > 0) {
                    val existing = db.expenseDao().getAll()
                        .first { e -> e.externalId == extId }
                    db.mailDao().updateReviewItem(
                        item.copy(
                            status = NotifReviewItemEntity.CONFIRMED_DISTINCT,
                            expenseId = existing.id,
                            decidedAt = item.decidedAt
                                ?: System.currentTimeMillis()
                        )
                    )
                    return@withTransaction OpResult.Done
                }
            }
            val expense = ExpenseEntity(
                amountCents = cents,
                currency = currency,
                merchant = item.merchant,
                categoryId = null,
                sourcePackage = PaymentCapture.GMAIL_PKG,
                rawText = item.rawText,
                timestamp = item.postTime,
                type = movement.type,
                payMethod = "PayPal",
                seenSources = PaymentCapture.GMAIL_PKG,
                fxDate = com.spentia.app.data.money.FxDates.fxDateOf(item.postTime),
                externalId = extId
            )
            val id = db.expenseDao().insert(expense)
            db.mailDao().updateReviewItem(
                item.copy(
                    status = NotifReviewItemEntity.CONFIRMED_DISTINCT,
                    expenseId = id,
                    decidedAt = System.currentTimeMillis()
                )
            )
            OpResult.Done
        }
    }
}
