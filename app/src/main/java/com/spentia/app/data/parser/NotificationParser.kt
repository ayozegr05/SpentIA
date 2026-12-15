package com.spentia.app.data.parser

import com.spentia.app.data.money.MoneyParser
import com.spentia.app.data.money.MoneyParser.AmountStyle

/**
 * Extrae importes de notificaciones de pago en formatos habituales
 * y detecta la moneda: EUR, USD y GBP.
 *   "2,40 €", "2.40 EUR", "€ 12,50", "$50.00", "45 USD", "£12.99",
 *   "10 libras", "30 dólares", "Compra en MERCADONA por 23,50€",
 *   "€1.234,56", "$1,234.56", "1 234,56 €" (espacio/NBSP)
 *
 * Cada importe se valida como token completo con [MoneyParser]: un
 * token mal formado o fuera de rango NUNCA se reinterpreta como un
 * sufijo más pequeño ("€1.000.001,00" no se lee como "1,00 €").
 * Si quedan varios importes monetarios plausibles y distintos el
 * resultado es ambiguo y se descarta — salvo contexto informativo
 * (equivalente entre paréntesis, líneas de saldo/balance).
 */
object NotificationParser {

    data class ParsedAmount(val cents: Long, val currency: String)

    /** Por qué un texto no produjo importe fiable. */
    enum class Rejection { NONE_FOUND, INVALID_TOKEN, AMBIGUOUS }

    data class AmountAnalysis(
        val amount: ParsedAmount?,
        val rejection: Rejection?
    )

    // Alias literales con límite de palabra: "USDT", "EURONET" o
    // "eurobonus" nunca casan como moneda.
    private const val CURR_WORD =
        """us\$|euros?|eur|usd|gbp|dólares?|dolares?|dollars?|libras?|pounds?"""
    private val CURR =
        """€|£|(?<![\p{L}])(?:us)?\$|(?<![\p{L}])(?:$CURR_WORD)(?![\p{L}])"""
    // Token numérico completo: dígitos + separadores . , espacio/NBSP.
    // El interior no admite saltos de línea.
    // Fronteras: un token nunca empieza en medio de otro numero (digito,
    // separador o apostrofo delante) ni termina antes de 'digito — asi
    // "1'234,56" no se acepta como "1" ni se lee "234,56".
    private val TOKEN =
        """(?<![\d.,'’])\d(?:[\d., \u00A0\u202F\u2009]*\d)?(?!['’]\d)"""

    private val pairRegex = Regex(
        """($CURR)\s*($TOKEN)|($TOKEN)\s*($CURR)""",
        RegexOption.IGNORE_CASE
    )

    private data class Candidate(
        val cents: Long,
        val currency: String,
        val start: Int,
        val inParens: Boolean,
        val isBalance: Boolean
    )

    /**
     * Contexto informativo, no transaccional: saldos/balances y
     * equivalentes en otra moneda entre paréntesis.
     */
    private val balanceContextRegex = Regex(
        """\b(saldo|balance|disponible)\b""", RegexOption.IGNORE_CASE
    )

    /**
     * Analiza todos los pares importe↔moneda del texto:
     * - Un solo valor distinto en contexto transaccional -> amount.
     * - Varios valores distintos plausibles -> AMBIGUOUS (no elegir).
     * - Tokens adyacentes a moneda mal formados/fuera de rango se
     *   descartan sin reinterpretar; si no queda nada -> INVALID_TOKEN.
     */
    fun analyzeAmount(text: String): AmountAnalysis {
        var sawAmbiguous = false
        var sawInvalid = false
        val candidates = mutableListOf<Candidate>()
        for (m in pairRegex.findAll(text)) {
            val token: String
            val curr: String
            if (m.groupValues[1].isNotEmpty()) {
                curr = m.groupValues[1]; token = m.groupValues[2]
            } else {
                token = m.groupValues[3]; curr = m.groupValues[4]
            }
            val currency = normalizeCurrency(curr)
            val style = if (currency == "EUR") AmountStyle.EUROPEAN else AmountStyle.US
            when (val r = MoneyParser.parse(token, style)) {
                is MoneyParser.Result.Valid -> {
                    if (r.cents > 0) {
                        val lineStart = text.lastIndexOf('\n', m.range.first - 1) + 1
                        val ctx = text.substring(lineStart, m.range.first)
                        candidates += Candidate(
                            cents = r.cents,
                            currency = currency,
                            start = m.range.first,
                            inParens = ctx.lastIndexOf('(') > ctx.lastIndexOf(')'),
                            isBalance = balanceContextRegex.containsMatchIn(ctx)
                        )
                    }
                }
                MoneyParser.Result.Ambiguous -> sawAmbiguous = true
                else -> sawInvalid = true
            }
        }

        // Solo compite el contexto transaccional: un saldo o un
        // equivalente en otra moneda entre parentesis es informativo y
        // NUNCA se promueve aunque no quede ningun candidato primario.
        val primary = candidates.filter { !it.isBalance && !it.inParens }
        val distinct = primary.distinctBy { it.cents to it.currency }
        return when {
            distinct.size == 1 -> AmountAnalysis(
                ParsedAmount(distinct[0].cents, distinct[0].currency), null
            )
            distinct.isNotEmpty() -> AmountAnalysis(null, Rejection.AMBIGUOUS)
            sawAmbiguous -> AmountAnalysis(null, Rejection.AMBIGUOUS)
            sawInvalid -> AmountAnalysis(null, Rejection.INVALID_TOKEN)
            else -> AmountAnalysis(null, Rejection.NONE_FOUND)
        }
    }

    /** Devuelve importe en céntimos + código de moneda ISO, o null. */
    fun extractAmount(text: String): ParsedAmount? = analyzeAmount(text).amount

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
        raw == "$" || raw.equals("US$", ignoreCase = true) ||
            raw.startsWith("USD", ignoreCase = true) ||
            raw.startsWith("dólar", ignoreCase = true) ||
            raw.startsWith("dolar", ignoreCase = true) ||
            raw.startsWith("dollar", ignoreCase = true) -> "USD"
        else -> "GBP"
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
