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

fun formatTimestamp(millis: Long): String =
    Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(timeFormatter)
