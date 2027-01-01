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
    // Token monetario completo: dígitos + separadores . , espacio/NBSP/
    // thin space, tab y apóstrofos. Reconocer ≠ validar: el apóstrofo se
    // RECONOCE como parte del token para que llegue entero a
    // MoneyParser (que lo rechaza) — así un importe mal formado nunca
    // desaparece en tokenización ni se lee como prefijo/sufijo menor.
    // El interior no admite saltos de línea.
    // Fronteras: un token nunca empieza en medio de otro número (dígito,
    // separador o apóstrofo delante) ni termina antes de dígito o
    // apóstrofo — así "1'234,56" se rechaza entero, nunca "1" o "234,56".
    private val TOKEN =
        """(?<![\d.,'’\t])\d(?:[\d., '’\t\u00A0\u202F\u2009]*\d)?(?![\d'’])"""

    private val pairRegex = Regex(
        """($CURR)\s*($TOKEN)|($TOKEN)\s*($CURR)""",
        RegexOption.IGNORE_CASE
    )

    private data class Candidate(val cents: Long, val currency: String)

    /**
     * Contexto informativo, no transaccional: saldos/balances y
     * equivalentes en otra moneda entre paréntesis.
     */
    internal val balanceContextRegex = Regex(
        """\b(saldo|balance|disponible)\b""", RegexOption.IGNORE_CASE
    )

    /**
     * Analiza todos los pares importe↔moneda del texto:
     * - Los pares informativos (saldo/balance, entre paréntesis) se
     *   ignoran por completo: ni compiten ni invalidan.
     * - Un primario ambiguo o inválido invalida todo -> AMBIGUOUS /
     *   INVALID_TOKEN; ningún válido secundario lo sustituye.
     * - Un solo valor distinto en contexto transaccional -> amount;
     *   varios -> AMBIGUOUS (no elegir).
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
            // El contexto se decide para CADA par, no solo los válidos:
            // un saldo o un equivalente entre paréntesis es informativo
            // — ni compite ni contamina el resultado.
            val lineStart = text.lastIndexOf('\n', m.range.first - 1) + 1
            val ctx = text.substring(lineStart, m.range.first)
            val informational =
                ctx.lastIndexOf('(') > ctx.lastIndexOf(')') ||
                    balanceContextRegex.containsMatchIn(ctx)
            if (informational) continue
            when (val r = MoneyParser.parse(token, style)) {
                is MoneyParser.Result.Valid ->
                    if (r.cents > 0) {
                        candidates += Candidate(r.cents, currency)
                    }
                MoneyParser.Result.Ambiguous -> sawAmbiguous = true
                else -> sawInvalid = true
            }
        }

        // Un primario ambiguo o inválido invalida la extracción entera:
        // un candidato válido secundario NUNCA sustituye al importe que
        // no se pudo leer con seguridad.
        val distinct = candidates.distinctBy { it.cents to it.currency }
        return when {
            sawAmbiguous -> AmountAnalysis(null, Rejection.AMBIGUOUS)
            sawInvalid -> AmountAnalysis(null, Rejection.INVALID_TOKEN)
            distinct.size == 1 -> AmountAnalysis(
                ParsedAmount(distinct[0].cents, distinct[0].currency), null
            )
            distinct.isNotEmpty() -> AmountAnalysis(null, Rejection.AMBIGUOUS)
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

    /**
     * Cada keyword es una raíz de palabra: casa "promo"/"promoción" y
     * "publi"/"publicidad", pero NUNCA dentro de otra palabra — antes
     * "publi" era substring de "republi-c" y todas las notificaciones
     * de Wallet con "Trade Republic Visa Card" morían como publicidad
     * (D1). El límite de palabra solo se exige al inicio del término.
     */
    private val promoRegexes = promoKeywords.map {
        Regex("""\b${Regex.escape(it)}""", RegexOption.IGNORE_CASE)
    }

    /** True si el texto huele a marketing y no a un movimiento real. */
    fun isPromotion(text: String): Boolean =
        promoRegexes.any { it.containsMatchIn(text) }

    /**
     * Clasificación de mensajes PayPal (app o correo Gmail).
     *
     * - [UPCOMING]: recordatorio de cuota futura ("está en camino",
     *   "próximo pago de 18,82 € se cargará") — nunca un gasto.
     * - [PERFORMED]: pago ya realizado/en proceso ("Has realizado un
     *   pago de 13,69 € correspondiente a tu plan", "se ha procesado").
     * - [PLAN_TOTAL_AMBIGUOUS]: vocabulario de plan/total sin evidencia
     *   de pago realizado ni de recordatorio ("El pago de 133,81 € se
     *   ha completado") — no puede confirmarse solo: se descarta con
     *   motivo diagnóstico, sin crear ni mutar nada.
     * - [OTHER]: cualquier otro texto.
     */
    enum class PaypalClass { UPCOMING, PERFORMED, PLAN_TOTAL_AMBIGUOUS, OTHER }

    private val upcomingRegex = Regex(
        """está en camino|esta en camino|pr[oó]ximo pago|se cargar|upcoming payment""",
        RegexOption.IGNORE_CASE
    )

    private val performedRegex = Regex(
        """has realizado un pago|se ha procesado|se está procesando|""" +
            """se esta procesando|has pagado|has enviado un pago|""" +
            """payment (was |has been )?processed|you (paid|sent)""",
        RegexOption.IGNORE_CASE
    )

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

    fun classifyPaypalMessage(text: String): PaypalClass = when {
        upcomingRegex.containsMatchIn(text) -> PaypalClass.UPCOMING
        performedRegex.containsMatchIn(text) -> PaypalClass.PERFORMED
        planTotalRegex.containsMatchIn(text) -> PaypalClass.PLAN_TOTAL_AMBIGUOUS
        else -> PaypalClass.OTHER
    }

    fun isInstallmentPlanTotal(text: String): Boolean =
        classifyPaypalMessage(text) == PaypalClass.PLAN_TOTAL_AMBIGUOUS

    /**
     * Ciclo de vida de un cargo bancario (DEDUP-01b). Solo frases
     * delimitadas de formatos reconocidos — nunca se infiere por
     * palabras sueltas:
     *
     * - [ADJUSTMENT]: liquidación de una retención previa con importe
     *   distinto ("Tu pago se ha ajustado a 38,03 €").
     * - [RELEASE]: liberación de una retención ("Se ha cancelado el
     *   cargo de 150,00 €") — NUNCA es un ingreso ni un gasto nuevo.
     * - [PURCHASE]: cualquier otro texto (flujo normal).
     */
    enum class BankMessageClass { PURCHASE, ADJUSTMENT, RELEASE }

    private val adjustmentRegex = Regex(
        """se ha ajustado a|ha sido ajustado a|adjusted to""",
        RegexOption.IGNORE_CASE
    )

    private val releaseRegex = Regex(
        """se ha cancelado (?:el|tu) (?:cargo|pago|autorizaci[óo]n)|""" +
            """cargo cancelado|ha sido cancelad|""" +
            """(?:was|has been) (?:reversed|released|cancelled)""",
        RegexOption.IGNORE_CASE
    )

    fun classifyBankMessage(text: String): BankMessageClass = when {
        adjustmentRegex.containsMatchIn(text) -> BankMessageClass.ADJUSTMENT
        releaseRegex.containsMatchIn(text) -> BankMessageClass.RELEASE
        else -> BankMessageClass.PURCHASE
    }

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

    // ---------- Clasificación de movimientos (FX-01) ----------

    /**
     * Result of movement classification. [PendingRefund] is a VETO:
     * a pending request or future announcement creates no movement at
     * all — money that has not been credited is never recorded.
     */
    sealed interface MovementClass {
        data object PendingRefund : MovementClass
        data class Classified(
            val type: String,
            val suggestedCategory: String? = null
        ) : MovementClass
    }

    /**
     * Devolución COMPLETADA: evidencia perfectiva de dinero ya
     * devuelto/acreditado ("te hemos devuelto", "reembolso realizado",
     * "refunded"). Es por sí misma evidencia transaccional — también
     * sirve como puerta de admisión en PaymentCapture.
     */
    // Evidencia FUERTE: formas perfectivas en primera persona — el
    // dinero ya fue devuelto. Nunca se veta por contexto de solicitud:
    // "solicitud registrada, te hemos devuelto 30 €" sigue siendo una
    // devolución real (no hay veto global sobre "solicitud").
    // La NEGACIÓN se evalúa por cláusula sobre cada ocurrencia, sin
    // lookbehind: java.util.regex en Android (ICU) exige lookbehinds
    // de longitud máxima acotada, así que la negación es una regex
    // independiente y el veto se aplica por posición en
    // hasCompletedRefundEvidence (FX-01 audit r4b/r4c).
    private val strongRefundRegex = Regex(
        """te hemos (?:reembolsado|devuelto)|te han (?:reembolsado|devuelto)""",
        RegexOption.IGNORE_CASE
    )

    // La MISMA forma fuerte negada: "no/aún no/todavía no/nunca te
    // hemos devuelto" — el dinero sigue sin llegar. \s+ tolera
    // espacios variables ("No  te hemos") — es un patrón normal,
    // no lookbehind, así que compila igual en JVM y en Android.
    private val negatedStrongRefundRegex = Regex(
        """\b(?:no|nunca|jamás|jamas)\s+te\s+(?:hemos|han)\s+""" +
            """(?:reembolsad|devuelt|abonad|acreditad)""",
        RegexOption.IGNORE_CASE
    )

    // Forma perfectiva aplicada al sustantivo ("reembolso realizado",
    // "devolución procesada", "refund issued") — sólo prueba dinero
    // acreditado si no describe una solicitud o un cargo (ver veto).
    private val barePerfectiveRefundRegex = Regex(
        """(?:reembolso|devoluci[óo]n)\s+""" +
            """(?:de\s+[\d.,]+\s*[€$£]?\s*|por\s+[\d.,]+\s*[€$£]?\s*)?""" +
            """(?:realizad|completad|procesad|acreditad|abonad)|""" +
            """refunded|refund (?:has been |was )?(?:processed|completed|issued|credited|made)""",
        RegexOption.IGNORE_CASE
    )

    // Veto de la forma perfectiva: una SOLICITUD/TRÁMITE completado no
    // es dinero acreditado ("solicitud de devolución realizada",
    // "refund request processed") y un CARGO por devolución tampoco
    // ("gastos de devolución realizados"). La proximidad no cruza
    // finales de cláusula (".!?:;") para no vetar devoluciones reales
    // descritas en la misma notificación (FX-01 audit r3).
    private val refundVetoContextRegex = Regex(
        """(?:solicitud|petici[óo]n|tr[áa]mite|gesti[óo]n|reclamaci[óo]n|""" +
            """gastos|costes|tasas|comisi[óo]n|cargo|request|fee|charge)\b""" +
            """[^.\n!?;:]{0,50}\b(?:reembolso|devoluci[óo]n|refund)\b|""" +
            """(?:reembolso|devoluci[óo]n|refund)\b\s+""" +
            """(?:has been |was |being )?(?:solicitad|pedid|requested|request)|""" +
            // El usuario PAGÓ la devolución — la forma perfectiva
            // describe el cargo, no un abono: "has pagado 5 € por la
            // devolución realizada", "charged for the refund"
            // (FX-01 audit r4).
            """(?:has pagado|pagaste|has gastado|gastaste|""" +
            """te han (?:cobrado|cargado)|you paid|you spent|""" +
            """you were charged|charged for)\b[^.\n!?;:]{0,40}\b""" +
            """(?:devoluci[óo]n|reembolso|refund|retorno)|""" +
            // Negación inglesa sobre la forma completada:
            // "hasn't been refunded", "not yet refunded".
            """(?:hasn't|haven't|has not|have not|won't|will not|""" +
            """didn't|did not|never|not yet|isn't|wasn't)\b""" +
            """[^.\n!?;:]{0,25}\b(?:refund|return)""",
        RegexOption.IGNORE_CASE
    )

    fun hasCompletedRefundEvidence(text: String): Boolean {
        // La negación veta SÓLO la ocurrencia dentro de su cláusula:
        // "no te hemos reembolsado. Te hemos devuelto 30 €" sigue
        // capturando la devolución real de la segunda cláusula.
        val negated = negatedStrongRefundRegex.findAll(text)
            .map { it.range }.toList()
        val strongOk = strongRefundRegex.findAll(text)
            .any { m -> negated.none { m.range.first in it } }
        return strongOk ||
            (barePerfectiveRefundRegex.containsMatchIn(text) &&
                !refundVetoContextRegex.containsMatchIn(text))
    }

    /**
     * Solicitud pendiente o anuncio futuro de devolución: vocabulario
     * de devolución SIN dinero acreditado. Con evidencia entrante
     * veta la clasificación — jamás crea movimiento.
     */
    private val pendingRefundRegex = Regex(
        // Solicitud en cualquier redacción: "solicitud de devolución",
        // "solicitud de 30,00 € de devolución", "solicitud para
        // devolución" — la proximidad no cruza finales de cláusula.
        """solicitud\b[^.\n!?;:]{0,50}\b(?:devoluci[óo]n|reembolso)|""" +
            """petici[óo]n de (?:devoluci[óo]n|reembolso)|""" +
            """solicitud de (?:la )?(?:devoluci[óo]n|reembolso)|""" +
            """tramitando (?:tu |la )?(?:devoluci[óo]n|reembolso)|""" +
            """(?:reembolso|devoluci[óo]n)(?:\s+est[áa])?\s+""" +
            """(?:pendiente|en tr[áa]mite|en proceso|en camino)|""" +
            """ser[áa] (?:procesad|realizad|abonad|devuelt|reembolsad)|""" +
            """te devolveremos|te reembolsaremos|se procesar[aá] (?:la|tu|el) (?:devoluci[óo]n|reembolso)|""" +
            """recibir[aá]s (?:un |la |el )?(?:reembolso|devoluci[óo]n)|""" +
            """devoluci[óo]n (?:solicitada|en tr[áa]mite|pendiente)|""" +
            """refund (?:request|pending|will be)|refund (?:is )?(?:on (?:its|the) way|in progress)|""" +
            """refund (?:has been |was |being )?requested|""" +
            """requested (?:a |your |the )?refund|return request|""" +
            // Negación de la devolución completada — el dinero sigue
            // sin llegar: "aún/todavía no te hemos devuelto",
            // "hasn't been refunded" (FX-01 audit r4).
            """no\s+te\s+(?:hemos|han)\s+(?:devuelto|reembolsad|abonad)|""" +
            """(?:hasn't|haven't|has not|have not|won't|will not|never|""" +
            """not yet|isn't|wasn't)\b[^.\n!?;:]{0,25}\b(?:refund|return)|""" +
            """refund (?:hasn't|has not|wasn't|was not|won't|will not|isn't|is not)""",
        RegexOption.IGNORE_CASE
    )

    fun hasPendingRefundEvidence(text: String): Boolean =
        pendingRefundRegex.containsMatchIn(text)

    /**
     * Evidencia de dinero SALIENTE: si el texto dice que el usuario
     * pagó/gastó, es EXPENSE aunque mencione "devolución" (un cargo por
     * gastos de devolución NO es un reembolso).
     */
    // Límites de palabra: "la compra del supermercado" en un Bizum
    // recibido NO es un cargo saliente aunque contenga "compra de".
    private val outgoingRegex = Regex(
        """\b(?:has pagado|pagaste|has gastado|gastaste|compra en|""" +
            """pago de|compra de|cargo de|te han cobrado|cargo en|""" +
            """adeudo|you paid|you spent|charged)\b""",
        RegexOption.IGNORE_CASE
    )

    private fun isOutgoing(text: String): Boolean =
        outgoingRegex.containsMatchIn(text)

    /**
     * Cargo por devolución SIN verbo de pago explícito ("gastos de
     * devolución: 5 €", "refund fee"): es un EXPENSE — la palabra
     * "devolución" no puede arrastrarlo a INCOME (FX-01 audit r3).
     */
    private val refundFeeRegex = Regex(
        """(?:gastos|costes|tasas|comisi[óo]n|cargo)\s+""" +
            """(?:de|por|del|de la)\s+(?:devoluci[óo]n|reembolso|retorno)|""" +
            """(?:refund|return)\s+(?:fee|charge|cost)|""" +
            """(?:fee|charge|cost)\s+for\s+(?:refund|return)""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Marcadores acotados de reembolso compartido en el concepto de un
     * Bizum recibido — exact-phrase, owner-approved list.
     */
    private val reimbursementMarkers = listOf(
        "mi parte", "para la", "para el", "lo de", "tu parte", "mitad de"
    )

    /**
     * Alias de contexto de gasto -> nombre de categoría por defecto.
     * El contexto debe co-ocurrir con un marcador: "mi parte del hotel"
     * sí, "gracias por el hotel" no.
     */
    private val contextAliases: List<Pair<List<String>, String>> = listOf(
        listOf("cena", "comida", "restaurante", "tapeo", "pizza", "kebab", "cafe", "café", "bar", "desayuno", "menu", "menú") to "Restaurantes",
        listOf("gasolina", "gasoil", "gasóleo", "parking", "aparcamiento", "peaje", "taxi", "metro", "bus", "billete", "tren", "cabify", "uber") to "Transporte",
        listOf("hotel", "vuelo", "vuelos", "airbnb", "alojamiento", "viaje", "ferry", "hostal", "apartamento") to "Viajes",
        listOf("supermercado", "compra", "mercadona", "lidl", "carrefour", "aldi", "hipercor", "eroski") to "Compra",
        listOf("cine", "concierto", "entradas", "fiesta", "copas", "teatro", "museo") to "Ocio",
        listOf("farmacia", "médico", "medico", "dentista", "óptica", "optica") to "Salud",
        listOf("ropa", "zapatillas", "zapatos") to "Ropa",
        listOf("alquiler", "piso", "luz", "agua", "internet", "comunidad") to "Hogar"
    )

    /**
     * Clasifica el movimiento con evidencia contextual (FX-01).
     * Orden de decisión:
     *  1. Devolución completada → REFUND.
     *  2. Evidencia saliente → EXPENSE (un cargo "por devolución" no es
     *     devolución).
     *  3. Devolución pendiente/anunciada entrante → PendingRefund
     *     (veto: no crea movimiento).
     *  4. Bizum entrante con marcador + contexto → REIMBURSEMENT +
     *     categoría sugerida.
     *  5. Evidencia entrante → INCOME (sesgo conservador: regalos,
     *     trabajo, conceptos ambiguos).
     *  6. Resto → EXPENSE.
     */
    fun detectMovementClass(text: String): MovementClass {
        val lower = text.lowercase()
        if (hasCompletedRefundEvidence(text)) {
            return MovementClass.Classified("REFUND")
        }
        if (isOutgoing(text)) return MovementClass.Classified("EXPENSE")
        if (pendingRefundRegex.containsMatchIn(text)) {
            return MovementClass.PendingRefund
        }
        // Cargo por devolución sin verbo de pago: EXPENSE explícito,
        // nunca INCOME por la palabra "devolución".
        if (refundFeeRegex.containsMatchIn(text)) {
            return MovementClass.Classified("EXPENSE")
        }
        val incoming = incomeKeywords.any { lower.contains(it) }
        // FX-01 audit r1: el REIMBURSEMENT automático se limita a un
        // Bizum ENTRANTE reconocido — una transferencia con "para la
        // cena" en el concepto sigue siendo INCOME (editable a mano).
        if (incoming && lower.contains("bizum") &&
            reimbursementMarkers.any { lower.contains(it) }
        ) {
            val category = contextAliases.firstOrNull { (aliases, _) ->
                aliases.any { alias ->
                    Regex("""\b${Regex.escape(alias)}\b""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(text)
                }
            }?.second
            if (category != null) {
                return MovementClass.Classified("REIMBURSEMENT", category)
            }
        }
        return MovementClass.Classified(
            if (incoming) "INCOME" else "EXPENSE"
        )
    }
}
