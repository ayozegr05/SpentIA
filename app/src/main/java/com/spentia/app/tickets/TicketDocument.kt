package com.spentia.app.tickets

import java.time.LocalDate

/**
 * Document routing for the shared scan pipeline: every image produces
 * OCR lines, but not every image is a receipt. A banking app's
 * transaction-detail screenshot goes to [BankingScreenParser];
 * everything else keeps going to the receipt [TicketParser].
 *
 * Both parsers emit the same [ParsedTicket] with per-field provenance,
 * so the review dialog needs no changes — a banking screen that cannot
 * be read safely just shows honest UNKNOWNs for the user to fill in.
 */
object TicketDocument {

    fun parse(
        ocrText: String,
        categories: List<String> = emptyList(),
        today: LocalDate = LocalDate.now()
    ): ParsedTicket {
        val lines = ocrText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return if (BankingScreenParser.looksLike(lines)) {
            BankingScreenParser.parse(ocrText, categories, today)
        } else {
            TicketParser.parse(ocrText, categories, today)
        }
    }
}
