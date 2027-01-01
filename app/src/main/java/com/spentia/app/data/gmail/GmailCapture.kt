package com.spentia.app.data.gmail

import androidx.room.withTransaction
import com.google.gson.Gson
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CaptureEventEntity
import com.spentia.app.data.local.entity.CaptureOutcome
import com.spentia.app.data.local.entity.MailIdentityEntity
import com.spentia.app.data.local.entity.MailPlanProposalEntity
import kotlinx.coroutines.sync.withLock

/**
 * GMAIL-01c: durable mail-event processing for the Gmail API channel
 * (design GMAIL-01 §4.1/§4.2/§4.5).
 *
 * Everything a sync decides about a message lands here, inside
 * [PaymentCapture.captureMutex] + `withTransaction` — the same
 * atomicity contract as notification capture. The financial effect
 * of EVERY mail is zero at process time: a consistent sender can only
 * produce review data (a `mail_identities` row or a
 * `mail_plan_proposals` row); expenses, attachments, plan anchors and
 * PAID markings exist exclusively through the explicit user
 * operations of `MailReconciliation` (§4.3 — the sender heuristic is
 * never proof of transaction identity).
 *
 * Durable idempotency, in the §4.1 check order:
 * 1. `mail_identities` / `mail_plan_proposals` row for the messageKey
 *    → the mail was already processed (Replayed — undecided rows are
 *    themselves the review item, so reprocessing is a no-op).
 * 2. `expenses.externalId == messageKey` → materialised already.
 * 3. `capture_events` same event key with a PROCESSED outcome —
 *    the 30-day shortcut. Rows from the 01b observation mode
 *    (outcome `observed`) deliberately do NOT block: upgrading to
 *    01c reprocesses exactly those messages (§7 upgrade path).
 *
 * Row contents follow the §5.2 logging rule: event keys, outcomes
 * and machine reasons — never subjects, bodies, sender text or
 * tokens. The parsed body never persists raw; only the minimal
 * `snapshotJson`/`scheduleJson` evidence survives.
 */
class GmailCapture(private val db: SpentIADatabase) {

    private val gson = Gson()

    sealed interface Result {
        /** Consistent sender recorded for observation (01b mode). */
        data object Observed : Result

        /** Known sender that failed §4.5 or is out of processing
         *  scope — bitácora only, never a candidate for anything. */
        data class Discarded(val reason: String) : Result

        /** Review item persisted (or already present) — a consistent
         *  PERFORMED/UPCOMING mail with zero financial effect. */
        data object ReviewItem : Result

        /** Plan proposal persisted (or already present). */
        data object Proposal : Result

        /** Event identity already processed — idempotent re-read. */
        data object Replayed : Result
    }

    /**
     * 01b observation-mode recorder, kept for METADATA-level verdicts
     * (filtered label, unverified sender) that never reach the FULL
     * fetch — and for the upgrade reprocessing ledger.
     */
    suspend fun record(
        accountKey: String,
        messageId: String,
        internalDate: Long,
        observed: Boolean,
        reason: String
    ): Result = PaymentCapture.captureMutex.withLock {
        db.withTransaction {
            val key = "$accountKey:$messageId"
            if (db.captureEventDao()
                    .findByKey(SOURCE_PACKAGE, key).isNotEmpty()
            ) {
                return@withTransaction Result.Replayed
            }
            db.captureEventDao().insert(
                CaptureEventEntity(
                    sourcePackage = SOURCE_PACKAGE,
                    sbnKey = key,
                    postTime = internalDate,
                    contentHash = 0L,
                    outcome = if (observed) {
                        CaptureOutcome.OBSERVED
                    } else {
                        CaptureOutcome.DISCARDED
                    },
                    reason = reason,
                    expenseId = null
                )
            )
            if (observed) Result.Observed else Result.Discarded(reason)
        }
    }

    /**
     * Full processing of one consistent-sender candidate (§5.1 step
     * 4). Zero financial effects: review rows and proposals only.
     */
    suspend fun process(
        accountKey: String,
        msg: GmailMessage
    ): Result = PaymentCapture.captureMutex.withLock {
        db.withTransaction {
            val messageKey = mailKey(accountKey, msg.id)
            val eventKey = "$accountKey:${msg.id}"
            val internalDate = msg.internalDate?.toLongOrNull()
                ?: System.currentTimeMillis()

            // §4.1 level 1: durable mail identity already exists —
            // the row IS the review item (or the decision); a re-read
            // never duplicates, never re-proposes, never re-attaches.
            if (db.mailDao().identityByKey(messageKey) != null ||
                db.mailDao().proposalByKey(messageKey) != null
            ) {
                return@withTransaction Result.Replayed
            }
            // §4.1 level 2: materialised expense.
            if (db.expenseDao().countByExternalId(messageKey) > 0) {
                return@withTransaction Result.Replayed
            }
            // §4.1 level 3: 30-day shortcut — a PROCESSED row for the
            // same event key. 01b observation rows (outcome OBSERVED)
            // never block: the upgrade reprocesses them (§7).
            val processedBefore = db.captureEventDao()
                .findByKey(SOURCE_PACKAGE, eventKey)
                .any { it.outcome != CaptureOutcome.OBSERVED }
            if (processedBefore) return@withTransaction Result.Replayed

            val body = PaypalMailParser.plainText(msg)
            val (outcome, reason, result) = if (body == null) {
                Triple(
                    CaptureOutcome.DISCARDED, REASON_UNREADABLE_BODY,
                    Result.Discarded(REASON_UNREADABLE_BODY)
                )
            } else {
                val snap = PaypalMailParser.parse(body, internalDate)
                when (snap.kind) {
                    PaypalMailParser.MailKind.PERFORMED,
                    PaypalMailParser.MailKind.UPCOMING -> {
                        // Review item: the durable row IS the pending
                        // review state (§4.1 — undecided = VETOED with
                        // empty veto list and NULL decidedAt, never
                        // confusable with a user decision).
                        db.mailDao().insertIdentity(
                            MailIdentityEntity(
                                messageKey = messageKey,
                                accountHash = accountKey,
                                expenseId = null,
                                vetoedExpenseIds = "[]",
                                status = MailIdentityEntity.VETOED,
                                snapshotJson = gson.toJson(snap),
                                linkedAt = null,
                                decidedAt = null
                            )
                        )
                        Triple(
                            CaptureOutcome.REVIEW, REASON_REVIEW_ITEM,
                            Result.ReviewItem
                        )
                    }
                    PaypalMailParser.MailKind.PLAN_TOTAL_AMBIGUOUS -> {
                        // Plan → proposal, NEVER an expense nor invented
                        // installments (§4.2). Unreliable breakdown
                        // fields stay NULL — the row is the informative
                        // proposal either way.
                        db.mailDao().insertProposal(
                            MailPlanProposalEntity(
                                messageKey = messageKey,
                                totalCents = snap.totalCents,
                                installmentsNo = snap.installmentsNo,
                                installmentCents = snap.installmentCents,
                                scheduleJson = gson.toJson(snap),
                                candidateExpenseId = null,
                                status = MailPlanProposalEntity.PROPOSAL,
                                createdAt = System.currentTimeMillis(),
                                decidedAt = null
                            )
                        )
                        Triple(
                            CaptureOutcome.PROPOSAL, REASON_PLAN_PROPOSAL,
                            Result.Proposal
                        )
                    }
                    PaypalMailParser.MailKind.LOAN_APPROVAL -> Triple(
                        CaptureOutcome.DISCARDED, REASON_LOAN_APPROVAL,
                        Result.Discarded(REASON_LOAN_APPROVAL)
                    )
                    PaypalMailParser.MailKind.OTHER -> Triple(
                        CaptureOutcome.DISCARDED, REASON_UNCLASSIFIED,
                        Result.Discarded(REASON_UNCLASSIFIED)
                    )
                }
            }
            db.captureEventDao().insert(
                CaptureEventEntity(
                    sourcePackage = SOURCE_PACKAGE,
                    sbnKey = eventKey,
                    postTime = internalDate,
                    contentHash = 0L,
                    outcome = outcome,
                    reason = reason,
                    expenseId = null
                )
            )
            result
        }
    }

    /**
     * 01b upgrade path scan: message ids of THIS account whose only
     *  ledger rows are observation-mode (`observed`) — never parsed.
     *  Keys that already carry a PROCESSED row (any other outcome)
     *  are excluded so the API cost is paid at most once per message.
     */
    suspend fun observedPendingReprocess(accountKey: String): List<String> {
        val prefix = "$accountKey:"
        val rows = db.captureEventDao().findBySource(SOURCE_PACKAGE)
            .filter { it.sbnKey?.startsWith(prefix) == true }
        val processedKeys = rows
            .filter { it.outcome != CaptureOutcome.OBSERVED }
            .mapNotNull { it.sbnKey }.toSet()
        return rows.filter {
            it.outcome == CaptureOutcome.OBSERVED && it.sbnKey !in processedKeys
        }.mapNotNull { it.sbnKey?.removePrefix(prefix) }.distinct()
    }

    companion object {
        /** `sourcePackage` for API-channel events — deliberately not
         *  the Gmail app package: notification and API identities are
         *  independent by design (§4.5 coexistence). */
        const val SOURCE_PACKAGE = "gmail-api"

        /** Durable mail identity key (§4.1) — shared by
         *  `mail_identities.messageKey`, `mail_plan_proposals` and
         *  `expenses.externalId` on materialisation. Distinct from
         *  the capture_events key, which carries the `gmail-api`
         *  provenance prefix through sourcePackage instead. */
        fun mailKey(accountKey: String, messageId: String): String =
            "gmail:$accountKey:$messageId"

        // Reason codes (machine-readable, no payloads).
        const val REASON_CONSISTENT = "sender_consistent"
        const val REASON_UNVERIFIED = "sender_unverified"
        const val REASON_FILTERED_LABEL = "in_filtered_label"
        const val REASON_REVIEW_ITEM = "review_item"
        const val REASON_PLAN_PROPOSAL = "plan_proposal"
        const val REASON_LOAN_APPROVAL = "loan_approval"
        const val REASON_UNCLASSIFIED = "unclassified"
        const val REASON_UNREADABLE_BODY = "unreadable_body"
    }
}
