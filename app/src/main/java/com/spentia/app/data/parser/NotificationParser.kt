package com.spentia.app.data.parser

import kotlin.math.roundToLong

/**
 * Extrae importes de notificaciones de pago en formatos habituales
 * y detecta la moneda: EUR, USD y GBP.
 *   "2,40 €", "2.40 EUR", "€ 12,50", "$50.00", "45 USD", "£12.99",
 *   "10 libras", "30 dólares", "Compra en MERCADONA por 23,50€"
 */
object NotificationParser {

    data class ParsedAmount(val cents: Long, val currency: String)

    // '\\$' en el string produce \$ en el regex = dólar literal
    private const val CURR =
        "€|EUR|euros?|euro|\\\$|USD|dólares?|dolares|dollars?|£|GBP|libras?|pounds?"

    private data class AmountPattern(
        val regex: Regex,
        val amountGroup: Int,
        val currencyGroup: Int
    )

    private val amountPatterns = listOf(
        // 1.234,56 €  (miles con punto, decimales con coma — formato ES)
        AmountPattern(
            Regex("""(\d{1,3}(?:\.\d{3})+,\d{1,2})\s*($CURR)""", RegexOption.IGNORE_CASE), 1, 2
        ),
        // 1.234 €  (solo miles)
        AmountPattern(
            Regex("""(\d{1,3}(?:\.\d{3})+)\s*($CURR)""", RegexOption.IGNORE_CASE), 1, 2
        ),
        // € 2,40 | $50.00 | USD 45,20 | £12.99  (moneda delante)
        AmountPattern(
            Regex("""($CURR)\s*(\d{1,3}(?:[.,]\d{3})*(?:[.,]\d{1,2})?)""", RegexOption.IGNORE_CASE), 2, 1
        ),
        // 2,40 € | 50 USD | 15€  (moneda detrás)
        AmountPattern(
            Regex("""(\d+(?:[.,]\d{1,2})?)\s*($CURR)""", RegexOption.IGNORE_CASE), 1, 2
        )
    )

    /** Devuelve importe en céntimos + código de moneda ISO, o null. */
    fun extractAmount(text: String): ParsedAmount? {
        for (p in amountPatterns) {
            val match = p.regex.find(text) ?: continue
            val cents = toCents(match.groupValues[p.amountGroup])
            if (cents != null && cents > 0) {
                return ParsedAmount(
                    cents,
                    normalizeCurrency(match.groupValues[p.currencyGroup])
                )
            }
        }
        return null
    }

    /** Compatibilidad: solo los céntimos (la moneda se ignora). */
    fun extractAmountCents(text: String): Long? = extractAmount(text)?.cents

    /**
     * Palabras de marketing/ruido: si la notificación habla de ofertas,
     * promos o concursos, el importe que contenga NO es un movimiento.
     * Las notificaciones reales de pago no usan este vocabulario.
     */
    private val promoKeywords = listOf(
        "oferta", "promo", "promoción", "promocion", "consigue",
        "invita", "chollo", "descuento", "cashback", "gratis",
        "sorteo", "premio", "regalo", "condiciones", "date de alta",
        "contrata", "suscríbete", "suscribete", "publicidad", "publi",
        "custodia", "custodía", "riesgos", "etf", "acciones",
        "inversión", "inversion", "invierte", "comprar o vender",
        "tú eliges", "tu eliges", "bróker", "broker",
        // Marketing bancario: ofertas de depósitos, cuentas remuneradas
        // y captación de nómina. "ingreso mensual"/"mín. X€" en estos
        // textos colaban como movimiento real.
        "tae", "depósito", "deposito", "ahorr", "rentabilidad",
        "remunerad", "descubre", "nómina domiciliada", "nomina domiciliada",
        "trae tu nómina", "trae tu nomina", "domicilia tu",
        "fondo de inversión", "plan de pensiones"
    )

    /** True si el texto huele a marketing y no a un movimiento real. */
    fun isPromotion(text: String): Boolean {
        val lower = text.lowercase()
        return promoKeywords.any { lower.contains(it) }
    }

    /**
     * PayPal "Pay in 3": la notificación "El pago de €133,81 se ha
     * completado" es el resumen del TOTAL del plan, no un cargo real.
     * Las cuotas llegan como cargos aparte ("Gastaste 44,60 €") — si
     * capturamos ambas el gasto se cuenta dos veces.
     */
    private val planTotalRegex = Regex(
        """pago[^.]*se ha completad|a plazos|pay in \d|financiad""",
        RegexOption.IGNORE_CASE
    )

    fun isInstallmentPlanTotal(text: String): Boolean =
        planTotalRegex.containsMatchIn(text)

    /**
     * Vocabulario de movimiento de dinero (ES/EN/DE): una notificación
     * con importe pero SIN ninguna de estas palabras casi seguro no es
     * una transacción — es marketing con cifras ("1.200 ETFs... 1€ de
     * comisión") que colaba como gasto. Con límite de palabra para que
     * "comprar" no cuente como "compra".
     */
    private val transactionHints = listOf(
        "pago", "pagaste", "compra\\b", "gastaste", "cargo", "bizum",
        "transferencia", "traspaso", "adeudo", "reintegro", "retirada",
        "ingreso", "abono", "reembolso", "devoluci", "envia", "recibid",
        "recibis", "autorizad", "completad", "domiciliaci", "inter[ée]s",
        "obtuviste", "n[óo]mina", "tarjeta", "cajero",
        // Participios/pretéritos: "Has pagado" (Revolut), "Has gastado",
        // "Compraste", "Te han cobrado"... no casaban con "pago"/"compra".
        "pagad", "gastad", "compraste", "cobrad", "cobro\\b", "abonad",
        "transferid", "retirad",
        "paid", "payment", "purchase", "spent", "charged", "received",
        "sent\\b", "transfer\\b", "withdraw", "debit", "refund",
        "bezahlt", "zahlung", "überweisung", "lastschrift", "abgehoben"
    ).map { Regex("\\b$it", RegexOption.IGNORE_CASE) }

    fun hasTransactionHint(text: String): Boolean =
        transactionHints.any { it.containsMatchIn(text) }

    private fun normalizeCurrency(raw: String): String = when {
        raw.startsWith("€") || raw.startsWith("EUR", ignoreCase = true) ||
            raw.startsWith("euro", ignoreCase = true) -> "EUR"
        raw == "$" || raw.startsWith("USD", ignoreCase = true) ||
            raw.startsWith("dólar", ignoreCase = true) ||
            raw.startsWith("dolar", ignoreCase = true) ||
            raw.startsWith("dollar", ignoreCase = true) -> "USD"
        else -> "GBP"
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

    enum class Direction { EXPENSE, INCOME }

    /**
     * Palabras que indican dinero ENTRANTE (transferencia/Bizum recibido,
     * ingreso, reembolso). Se evita "recibido" a secas: "hemos recibido
     * tu pago" sería un gasto del usuario.
     */
    private val incomeKeywords = listOf(
        "has recibido", "te han enviado", "te ha enviado", "recibiste",
        "transferencia recibida", "bizum recibido", "ingreso recibido",
        "abono", "reembolso", "devolución", "devolucion",
        "se ha cancelado", "ha sido cancelad", "cancelled",
        "you received", "refund"
    )

    /** Detecta si el texto describe dinero entrante (INCOME) o saliente (EXPENSE). */
    fun detectDirection(text: String): Direction {
        val lower = text.lowercase()
        return if (incomeKeywords.any { lower.contains(it) }) Direction.INCOME
        else Direction.EXPENSE
    }
}
