package com.spentia.app.ui.dashboard

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.tickets.DocumentKind
import com.spentia.app.tickets.ParsedTicket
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
 * result only modifies it through [applySuggestion] — an explicit
 * user choice that replaces fields the suggestion actually provides
 * and preserves everything else (note, trip, installment details,
 * and any field the suggestion leaves unknown).
 */
/** Raw ticket currency code → supported review currency, or null
 * when unsupported/blank. Shared by draft application and the
 * suggestion preview so both see the SAME validity verdict. */
internal fun normalizeTicketCurrency(c: String): String? =
    when (c.uppercase().trim()) {
        "EUR", "€", "EURO", "EUROS" -> "EUR"
        "USD", "$", "US$", "DOLARES", "DÓLARES" -> "USD"
        "GBP", "£", "LIBRAS" -> "GBP"
        else -> null
    }

/**
 * The payment source a suggestion would actually produce after
 * [TicketDraft.applySuggestion]: an installment always forces
 * PayPal — it wins over payMethod even when payMethod is absent or
 * suggests another method. A payMethod that isn't a selectable
 * source changes nothing. Shared by preview and application so the
 * two can never diverge.
 */
internal fun effectiveSuggestedSource(t: ParsedTicket): String? =
    if (t.installment.value == true) "paypal"
    else t.payMethod.value?.takeIf { pm ->
        TICKET_SOURCE_OPTIONS.any { it.value == pm }
    }

/** Display label for a source value in the suggestion preview. */
internal fun sourceLabel(value: String): String =
    TICKET_SOURCE_OPTIONS.firstOrNull { it.value == value }?.label ?: value

/**
 * The installment state a suggestion would produce after
 * [TicketDraft.applySuggestion]: an explicit suggestion wins; a
 * switch to a non-PayPal source disables installments (they only
 * exist on PayPal); anything else preserves the current flag.
 * Shared by preview and application.
 */
internal fun effectiveSuggestedInstallment(
    t: ParsedTicket,
    current: Boolean
): Boolean =
    t.installment.value
        ?: if (effectiveSuggestedSource(t)?.let { it != "paypal" } == true) {
            false
        } else current

class TicketDraft(
    e: TicketExtraction,
    private val categories: List<CategoryEntity>
) {
    var merchant by mutableStateOf("")
    var noteText by mutableStateOf("")
    /** null = no movement type chosen — the dialog requires an
     *  explicit Gasto/Ingreso pick before saving (bank screens with
     *  conflicting direction evidence). */
    var type by mutableStateOf<String?>(ExpenseType.EXPENSE)
    var amountText by mutableStateOf("")
    var currency by mutableStateOf<String?>(null)
    var selectedCategory by mutableStateOf<CategoryEntity?>(null)
    var selectedDateMillis by mutableStateOf(System.currentTimeMillis())
    var source by mutableStateOf("ticket-scan")
    var installmentOn by mutableStateOf(false)
    var installmentNo by mutableStateOf(1)
    var chargeDayText by mutableStateOf("")
    var tripOff by mutableStateOf(false)
    var tripForced by mutableStateOf(false)
    var tripPickedId by mutableStateOf<Long?>(null)

    init {
        // UNKNOWN direction on a bank screen means the evidence was
        // conflicting — pre-picking EXPENSE would silently resolve it.
        // Receipts keep the historical default.
        if (e.ticket.documentKind == DocumentKind.BANK_SCREEN &&
            e.ticket.direction.isUnknown
        ) type = null
        applySuggestion(e, strictPair = false)
    }

    /**
     * Source changes keep installment state consistent: installments
     * only exist on PayPal — switching to another source disables a
     * hidden active plan so save can never persist an inconsistent
     * installmentNo.
     */
    fun selectSource(v: String) {
        source = v
        if (v != "paypal") installmentOn = false
    }

    private fun normalizeCurrency(c: String) = normalizeTicketCurrency(c)

    /**
     * Merge an extraction into the draft. Only fields the extraction
     * actually provides (non-UNKNOWN) replace draft values — anything
     * the route cannot know is preserved verbatim:
     * [noteText], [tripOff]/[tripForced]/[tripPickedId],
     * [installmentNo]/[chargeDayText], and every field left unknown.
     *
     * Amount and currency are a linked financial pair: with
     * [strictPair] (cloud suggestions) they replace the draft only
     * TOGETHER — a lone amount never inherits the draft's currency
     * ("12.34" must not silently become "12.34 EUR"), a lone currency
     * never relabels the existing amount. The initial fill
     * ([strictPair]=false) applies each independently so a known
     * amount still prefills while the user picks an unknown currency.
     *
     * A time-only suggestion shifts the time-of-day on the existing
     * draft date, it cannot reset the date itself.
     */
    fun applySuggestion(e: TicketExtraction, strictPair: Boolean = true) {
        val t = e.ticket
        t.merchant.value?.let { merchant = it }
        t.direction.value?.let { dir ->
            type = if (dir.equals(ExpenseType.INCOME, true)) ExpenseType.INCOME
            else ExpenseType.EXPENSE
        }
        val sugCents = t.totalCents.value
        val sugCurrency = t.currency.value
        if (strictPair) {
            // Validate the normalized currency BEFORE touching the
            // draft: unsupported/blank/missing currency keeps BOTH
            // amount and currency of the draft.
            val norm = sugCurrency?.let { normalizeCurrency(it) }
            if (sugCents != null && norm != null) {
                amountText =
                    String.format(Locale("es", "ES"), "%.2f", sugCents / 100.0)
                currency = norm
            }
        } else {
            sugCents?.let {
                amountText =
                    String.format(Locale("es", "ES"), "%.2f", it / 100.0)
            }
            sugCurrency?.let { currency = normalizeCurrency(it) }
        }
        t.category.value?.let { cat ->
            categories.firstOrNull { it.name.equals(cat, true) }
                ?.let { selectedCategory = it }
        }
        val zone = ZoneId.systemDefault()
        val sugDate = t.date.value?.let {
            runCatching { LocalDate.parse(it) }.getOrNull()
                ?: runCatching {
                    LocalDate.parse(it, DateTimeFormatter.ofPattern("dd/MM/yyyy"))
                }.getOrNull()
        }
        val sugTime = t.time.value?.let {
            runCatching { LocalTime.parse(it) }.getOrNull()
        }
        if (sugDate != null) {
            val time = sugTime
                ?: java.time.Instant.ofEpochMilli(selectedDateMillis)
                    .atZone(zone).toLocalTime()
            selectedDateMillis = sugDate.atTime(time).atZone(zone)
                .toInstant().toEpochMilli().coerceAtMost(System.currentTimeMillis())
        } else if (sugTime != null) {
            // Time-only suggestion: shift time-of-day on the existing
            // draft date — it cannot reset the date itself.
            val day = java.time.Instant.ofEpochMilli(selectedDateMillis)
                .atZone(zone).toLocalDate()
            selectedDateMillis = day.atTime(sugTime).atZone(zone)
                .toInstant().toEpochMilli().coerceAtMost(System.currentTimeMillis())
        }
        effectiveSuggestedSource(t)?.let { selectSource(it) }
        t.installment.value?.let { installmentOn = it }
    }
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
 *   scanned item) or `onApplySuggestion` (explicit choice) modifies it.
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

    /**
     * Explicit user acceptance: the suggestion's fields replace their
     * draft counterparts; manual fields the suggestion cannot know
     * (note, trip, installment details, untouched unknowns) survive.
     */
    fun onApplySuggestion() {
        suggestion?.let {
            displayed = it
            draft?.applySuggestion(it) ?: run { draft = newDraft(it) }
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
