package com.spentia.app.data.gmail

import androidx.room.withTransaction
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CaptureEventEntity
import com.spentia.app.data.local.entity.CaptureOutcome
import kotlinx.coroutines.sync.withLock

/**
 * GMAIL-01b: observation-mode recorder for the Gmail API channel.
 *
 * Everything a sync decides about a message lands here — and ONLY
 * here: a `capture_events` row with the durable event identity
 * `{accountKey}:{messageId}` ([PaymentCapture.captureMutex] +
 * `withTransaction`, same atomicity contract as notification
 * capture). No expenses, links, installments or proposals are ever
 * written in this mode; `mail_identities` and the financial pipeline
 * are GMAIL-01c scope.
 *
 * A re-read of the same `{accountKey}:{messageId}` is a cheap
 * [Result.Replayed] — which is also what makes the conservative
 * cursor safe (§5.1.5): an interrupted run that re-reads already
 * recorded messages cannot duplicate anything.
 */
class GmailCapture(private val db: SpentIADatabase) {

    sealed interface Result {
        /** Consistent sender recorded for observation. */
        data object Observed : Result

        /** Known sender that failed §4.5 — bitácora only, never a
         *  candidate for anything. */
        data class Discarded(val reason: String) : Result

        /** Event identity already recorded — idempotent re-read. */
        data object Replayed : Result
    }

    /**
     * Records the observation verdict for one message. Thread-safe
     * and atomic relative to the capture pipeline and restores.
     *
     * Row contents follow the §5.2 logging rule: event key,
     * outcome + machine reason — never subject, body, sender text,
     * amounts or tokens.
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

    companion object {
        /** `sourcePackage` for API-channel events — deliberately not
         *  the Gmail app package: notification and API identities are
         *  independent by design (§4.5 coexistence). */
        const val SOURCE_PACKAGE = "gmail-api"

        // Reason codes (machine-readable, no payloads).
        const val REASON_CONSISTENT = "sender_consistent"
        const val REASON_UNVERIFIED = "sender_unverified"
        const val REASON_FILTERED_LABEL = "in_filtered_label"
    }
}
