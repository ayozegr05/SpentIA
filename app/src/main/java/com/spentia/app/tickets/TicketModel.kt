package com.spentia.app.tickets

/**
 * Per-field provenance for ticket extraction (S1+S2). A field is either
 * directly extracted ([VALUE]), filled by a documented inference rule
 * ([INFERRED] — e.g. a year assumed to be the current one) or honestly
 * [UNKNOWN]. Nothing unknown is ever silently defaulted.
 */
enum class FieldStatus { VALUE, UNKNOWN, INFERRED }

data class TicketField<T>(
    val status: FieldStatus,
    val value: T? = null
) {
    val isUnknown: Boolean get() = status == FieldStatus.UNKNOWN
    val inferred: Boolean get() = status == FieldStatus.INFERRED

    companion object {
        fun <T> unknown() = TicketField<T>(FieldStatus.UNKNOWN)
        fun <T> of(value: T) = TicketField(FieldStatus.VALUE, value)
        fun <T> inferred(value: T) = TicketField(FieldStatus.INFERRED, value)
    }
}

/**
 * Normalized extraction result shared by every ticket route (local OCR
 * + deterministic parser, cloud Gemini, debug bench). Field semantics
 * are identical across routes so the review dialog can display the same
 * provenance badges regardless of who produced them.
 */
/** The physical document the OCR text came from. Kind decides which
 *  parser produced the fields and which review safeguards apply — a
 *  bank screen whose direction is UNKNOWN requires an explicit type
 *  choice, unlike a receipt's historical EXPENSE default. */
enum class DocumentKind { RECEIPT, BANK_SCREEN }

data class ParsedTicket(
    val merchant: TicketField<String> = TicketField.unknown(),
    val totalCents: TicketField<Long> = TicketField.unknown(),
    val currency: TicketField<String> = TicketField.unknown(),
    val date: TicketField<String> = TicketField.unknown(),
    val time: TicketField<String> = TicketField.unknown(),
    val category: TicketField<String> = TicketField.unknown(),
    val payMethod: TicketField<String> = TicketField.unknown(),
    val direction: TicketField<String> = TicketField.unknown(),
    val installment: TicketField<Boolean> = TicketField.unknown(),
    val documentKind: DocumentKind = DocumentKind.RECEIPT,
    /**
     * Heuristic candidate (largest unlabeled amount) kept for display
     * only — never scored, never prefilled in production: totalCents
     * stays UNKNOWN without labeled evidence.
     */
    val totalCandidateCents: Long? = null
)

/** Which extraction route produced a [TicketExtraction]. */
enum class TicketRoute { LOCAL_OCR, CLOUD_GEMINI }

/**
 * The unit the scanner pipeline hands to the review dialog: the parsed
 * ticket, the route that produced it and (cloud only) the model used —
 * all shown to the user before anything is persisted.
 */
data class TicketExtraction(
    val route: TicketRoute,
    val ticket: ParsedTicket,
    val modelUsed: String? = null
)
