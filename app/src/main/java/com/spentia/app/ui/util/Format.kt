package com.spentia.app.ui.util

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val euroLocale = Locale("es", "ES")
private val timeFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("dd MMM, HH:mm", euroLocale)

fun formatCents(cents: Long, currency: String = "EUR"): String {
    val symbol = when (currency) {
        "USD" -> "$"
        "GBP" -> "£"
        else -> "€"
    }
    return String.format(euroLocale, "%.2f %s", cents / 100.0, symbol)
}

/**
 * Compact chart label: non-breaking space keeps the symbol glued to the
 * number (no lone "€" on the next line) and amounts ≥ 1 000 € drop the
 * cents so the label fits narrow bar columns.
 */
fun formatCentsShort(cents: Long, currency: String = "EUR"): String {
    val symbol = when (currency) {
        "USD" -> "$"
        "GBP" -> "£"
        else -> "€"
    }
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
