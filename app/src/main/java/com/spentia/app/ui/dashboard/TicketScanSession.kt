package com.spentia.app.ui.dashboard

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.tickets.TicketExtraction
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Editable review draft (P1 remediation): the fields the user can
 * manually edit in [TicketConfirmDialog], held OUTSIDE the dialog's
 * transient `remember` state. The draft survives the dialog being
 * closed and recreated (cloud re-analysis, consent prompts, revokes)
 * — manual edits are never silently discarded.
 *
 * A fresh draft is created for every NEW local extraction; a cloud
 * result never touches it until the user explicitly accepts the
 * suggestion.
 */
class TicketDraft(e: TicketExtraction, categories: List<CategoryEntity>) {
    private val t = e.ticket

    var merchant by mutableStateOf(t.merchant.value ?: "")
    var noteText by mutableStateOf("")
    var type by mutableStateOf(
        if (t.direction.value.equals(ExpenseType.INCOME, true)) ExpenseType.INCOME
        else ExpenseType.EXPENSE
    )
    var amountText by mutableStateOf(
        t.totalCents.value?.let {
            String.format(Locale("es", "ES"), "%.2f", it / 100.0)
        } ?: ""
    )
    var currency by mutableStateOf(
        when (t.currency.value?.uppercase()?.trim()) {
            "EUR", "€", "EURO", "EUROS" -> "EUR"
            "USD", "$", "US$", "DOLARES", "DÓLARES" -> "USD"
            "GBP", "£", "LIBRAS" -> "GBP"
            else -> null
        }
    )
    var selectedCategory by mutableStateOf(
        categories.firstOrNull { it.name.equals(t.category.value, true) }
    )
    var selectedDateMillis by mutableStateOf(
        (runCatching {
            val date = t.date.value?.let {
                runCatching { LocalDate.parse(it) }.getOrNull()
                    ?: runCatching {
                        LocalDate.parse(
                            it, DateTimeFormatter.ofPattern("dd/MM/yyyy")
                        )
                    }.getOrNull()
            }
            val time = t.time.value?.let { LocalTime.parse(it) }
            date?.atTime(time ?: LocalTime.now())
                ?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()
        }.getOrNull() ?: System.currentTimeMillis())
            .coerceAtMost(System.currentTimeMillis())
    )
    var source by mutableStateOf(
        if (t.installment.value == true) "paypal"
        else t.payMethod.value?.takeIf { pm ->
            TICKET_SOURCE_OPTIONS.any { it.value == pm }
        } ?: "ticket-scan"
    )
    var installmentOn by mutableStateOf(t.installment.value == true)
    var installmentNo by mutableStateOf(1)
    var chargeDayText by mutableStateOf("")
    var tripOff by mutableStateOf(false)
    var tripForced by mutableStateOf(false)
    var tripPickedId by mutableStateOf<Long?>(null)
}

/**
 * State machine for one scan → review → optional cloud re-analysis.
 * Holds everything the screen used to keep in separate `remember`
 * slots so the transitions are unit-testable without a composable.
 *
 * Invariants:
 * - [displayed] is what the review dialog renders (local result or an
 *   accepted cloud suggestion).
 * - [suggestion] is a cloud result awaiting the user's explicit
 *   apply/discard — it NEVER modifies [draft] on its own.
 * - [draft] survives cloud round-trips; only `onLocalResult` (a new
 *   scanned item) or `onApplySuggestion` (explicit choice) replaces it.
 */
class TicketScanSession(
    private val newDraft: (TicketExtraction) -> TicketDraft
) {
    var displayed by mutableStateOf<TicketExtraction?>(null)
        private set
    var suggestion by mutableStateOf<TicketExtraction?>(null)
        private set
    var draft by mutableStateOf<TicketDraft?>(null)
        private set
    var base64 by mutableStateOf<String?>(null)
        private set
    private var local: TicketExtraction? = null

    /** Encoded image kept for the optional cloud re-analysis. */
    fun onEncoded(imageBase64: String?) {
        base64 = imageBase64
    }

    /** A fresh scan completed locally: new item, new draft. */
    fun onLocalResult(e: TicketExtraction) {
        local = e
        suggestion = null
        displayed = e
        draft = newDraft(e)
    }

    /** Hide the review while an explicit cloud re-analysis runs —
     * the draft stays untouched. */
    fun beginCloudReanalysis() {
        displayed = null
    }

    /** Cloud answer arrived: offered as a suggestion, local restored. */
    fun onCloudResult(e: TicketExtraction) {
        suggestion = e
        displayed = local
    }

    /** Cloud failed (or was cancelled): back to the local result. */
    fun onCloudFailure() {
        displayed = local
    }

    /** Cloud consent revoked: drop the suggestion/result, restore local. */
    fun onConsentRevoked() {
        suggestion = null
        displayed = local
    }

    /** Explicit user acceptance: replace the draft with cloud values. */
    fun onApplySuggestion() {
        suggestion?.let {
            displayed = it
            draft = newDraft(it)
        }
        suggestion = null
    }

    /** Suggestion rejected: nothing changes. */
    fun onDismissSuggestion() {
        suggestion = null
    }

    /** Review dialog dismissed or saved: close it and drop the draft. */
    fun onDismissReview() {
        displayed = null
        suggestion = null
        draft = null
    }

    /** Whole scan flow finished (queue drained / revoked cleanup). */
    fun onReset() {
        displayed = null
        suggestion = null
        local = null
        draft = null
        base64 = null
    }
}
