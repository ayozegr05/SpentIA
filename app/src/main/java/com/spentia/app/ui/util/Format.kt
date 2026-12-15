package com.spentia.app.ui.util

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val euroLocale = Locale("es", "ES")
private val timeFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("dd MMM, HH:mm", euroLocale)

/**
 * Símbolo de moneda conocido; un código no soportado se muestra tal cual
 * ("12,34 CHF") en vez de fingir euros.
 */
private fun currencyLabel(currency: String) = when (currency) {
    "USD" -> "$"
    "GBP" -> "£"
    "EUR" -> "€"
    else -> currency.ifBlank { "?" }
}

fun formatCents(cents: Long, currency: String = "EUR"): String {
    return String.format(euroLocale, "%.2f %s", cents / 100.0, currencyLabel(currency))
}

/**
 * Compact chart label: non-breaking space keeps the symbol glued to the
 * number (no lone "€" on the next line) and amounts ≥ 1 000 € drop the
 * cents so the label fits narrow bar columns.
 */
fun formatCentsShort(cents: Long, currency: String = "EUR"): String {
    val symbol = currencyLabel(currency)
    val euros = cents / 100.0
    val body = if (cents >= 100_000L) {
        String.format(euroLocale, "%,.0f", euros)
    } else {
        String.format(euroLocale, "%.2f", euros)
    }
    return "$body $symbol"
}

fun formatTimestamp(millis: Long): String =
    Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(timeFormatter)

/**
 * Exact editable rendering of integer cents — no Double round-trip, so a
 * stored value reopened in a field preserves its exact cents
 * ("1234,56", Spanish decimal comma).
 */
fun formatCentsEditable(cents: Long): String {
    val abs = kotlin.math.abs(cents)
    return "%s%d,%02d".format(if (cents < 0) "-" else "", abs / 100, abs % 100)
}
