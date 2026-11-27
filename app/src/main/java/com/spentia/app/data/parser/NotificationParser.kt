package com.spentia.app.data.parser

import kotlin.math.roundToLong

/**
 * Extrae importes de notificaciones de pago en formatos habituales:
 *   "2,40 €", "2.40 EUR", "€ 12,50", "1.234,56 €", "15€", "8,75 euros"
 */
object NotificationParser {

    private const val CURRENCY_GROUP = "(?:€|EUR|euros?|euro)"

    private val amountPatterns = listOf(
        // 1.234,56 €  (miles con punto, decimales con coma — formato ES)
        Regex("""(\d{1,3}(?:\.\d{3})+,\d{1,2})\s*$CURRENCY_GROUP""", RegexOption.IGNORE_CASE),
        // 1.234 €  (solo miles)
        Regex("""(\d{1,3}(?:\.\d{3})+)\s*$CURRENCY_GROUP""", RegexOption.IGNORE_CASE),
        // € 2,40 | EUR 2.40 | €1.234,56
        Regex("""$CURRENCY_GROUP\s*(\d{1,3}(?:[.,]\d{3})*(?:[.,]\d{1,2})?)""", RegexOption.IGNORE_CASE),
        // 2,40 € | 2.40 EUR | 15 €
        Regex("""(\d+(?:[.,]\d{1,2})?)\s*$CURRENCY_GROUP""", RegexOption.IGNORE_CASE)
    )

    fun extractAmountCents(text: String): Long? {
        for (pattern in amountPatterns) {
            val match = pattern.find(text) ?: continue
            val cents = toCents(match.groupValues[1])
            if (cents != null && cents > 0) return cents
        }
        return null
    }

    /**
     * Normaliza un número con posibles separadores de miles y decimales
     * a céntimos. El separador decimal es el de la derecha si tiene 1-2
     * dígitos detrás; el resto se tratan como separadores de miles.
     */
    internal fun toCents(raw: String): Long? {
        val lastComma = raw.lastIndexOf(',')
        val lastDot = raw.lastIndexOf('.')
        val sepIndex = maxOf(lastComma, lastDot)
        val hasDecimal = sepIndex >= 0 && (raw.length - sepIndex - 1) in 1..2

        val normalized = if (hasDecimal) {
            val intPart = raw.substring(0, sepIndex).replace(",", "").replace(".", "")
            val decPart = raw.substring(sepIndex + 1).padEnd(2, '0')
            "$intPart.$decPart"
        } else {
            raw.replace(",", "").replace(".", "")
        }

        val euros = normalized.toDoubleOrNull() ?: return null
        if (euros < 0 || euros > 1_000_000) return null
        return (euros * 100).roundToLong()
    }
}
