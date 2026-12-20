package com.spentia.app.tickets

import java.time.LocalDate

object TicketParser {

    private val AMOUNT = Regex("""(\d{1,3}(?:[.,\s]\d{3})*|\d+)[.,]([0-9OolI]{2})""")
    private val NUMERIC_ANYWHERE = Regex("""\d""")
    private val DATE_FULL = Regex("""\b(\d{1,2})[/.-](\d{1,2})[/.-](\d{2,4})\b""")
    private val DATE_ISO = Regex("""\b(20\d{2})[/.-](\d{1,2})[/.-](\d{1,2})\b""")
    private val DATE_SHORT = Regex("""\b(\d{1,2})[/-](\d{1,2})\b""")
    // The year token is captured whole ("20266", "202x") so malformed
    // years can be rejected instead of silently dropped. Whether a
    // trailing ':' disqualifies it is decided on the token's shape —
    // a two-digit "16:02" is a clock, a four-digit "2016:" is not.
    private val DATE_TEXT = Regex(
        """\b(\d{1,2})\s+(?:DE\s+)?""" +
            """(ENE(?:RO)?|FEB(?:RERO)?|MAR(?:ZO)?|ABR(?:IL)?|MAY(?:O)?|""" +
            """JUN(?:IO)?|JUL(?:IO)?|AGO(?:STO)?|SEP(?:TIEMBRE)?|""" +
            """SET(?:IEMBRE)?|OCT(?:UBRE)?|NOV(?:IEMBRE)?|DIC(?:IEMBRE)?)""" +
            """(?:\s+(?:DE(?:L)?\s+)?(\d+[A-Z0-9]*)(?![\dA-Z]))?\b"""
    )
    /** A numeric date-ish token whose year run could not be validated
     *  ("27/11/20266"). Once present, the line is poisoned — the short
     *  pattern must not reinterpret "27/11" as a fresh date. */
    private val NUMERIC_DATE_YEAR_RUN = Regex(
        """\b\d{1,2}[/.-]\d{1,2}[/.-](\d+[A-Z0-9]*)\b"""
    )
    private val MONTHS = mapOf(
        "ENE" to 1, "FEB" to 2, "MAR" to 3, "ABR" to 4, "MAY" to 5,
        "JUN" to 6, "JUL" to 7, "AGO" to 8, "SEP" to 9, "SET" to 9,
        "OCT" to 10, "NOV" to 11, "DIC" to 12
    )
    private val TIME = Regex("""\b([01]?\d|2[0-3]):([0-5]\d)\b""")
    private val SKIP_DATE_NEAR = Regex(
        """CADUC|VENC|EXPIR|VALID|VALIDA|VALIDEZ|THRU|EXP\b"""
    )

    /** Labels that name the amount due. "VENTA" heads the amount on
     * payment-terminal (TPV) receipts. */
    private val TOTAL_LINES =
        listOf("TOTAL A PAGAR", "A PAGAR", "IMPORTE", "TOTAL", "VENTA")

    /**
     * Receipt boilerplate and terminal metadata that can never be the
     * merchant name: copy legends ("PARA EL ESTABLECIMIENTO"), card
     * network/EMV data, terminal fields and courtesy footers. Without
     * it the first-lines heuristic grabs the copy legend when OCR
     * reorders blocks.
     */
    private val MERCHANT_REJECT = listOf(
        "COPIA", "DUPLICAD", "ESTABLECIMIENTO", "TITULAR",
        "CONSERVE", "GRACIAS", "AUTORIZAC", "OPERACION", "COMPROBANTE",
        "VISA", "MASTERCARD", "MAESTRO", "TARJETA", "DEBIT", "DEBITO",
        "CREDIT", "CREDITO", "CONTACTLESS", "CHIP",
        "ENTIDAD", "TERMINAL", "PERIODO", "LOTE", "REFERENCIA",
        "APROBAD", "DENEGAD", "FECHA", "HORA", "TICKET", "FACTURA",
        // Account/bank metadata fields on terminal receipts.
        "BANCO", "BANK", "IBAN", "SWIFT", "VERIF", "DISPOSITIV"
    )

    /**
     * Short metadata tokens matched on word boundaries — substring
     * matching would false-positive real names ("BIC" ⊂ "BICICLETA",
     * "ING" ⊂ "PARKING").
     */
    private val MERCHANT_REJECT_WORDS = listOf(
        "CCA", "CCC", "BIC", "PIN", "AID", "ARC", "IAC",
        "TVR", "TSI", "NIF", "CIF", "FIRMA", "COMERCIO"
    )

    /**
     * Card issuers / acquiring banks printed as headers on TPV
     * receipts — a generic class, not receipt-specific data. The
     * merchant is never the acquirer that processed the payment.
     * Word-boundary matched ("ING" must not reject "PARKING").
     */
    private val ISSUER_WORDS = listOf(
        "ABANCA", "BBVA", "SANTANDER", "SABADELL", "CAIXA",
        "BANKINTER", "UNICAJA", "CAJAMAR", "KUTXA", "IBERCAJA",
        "OPENBANK", "ING", "REVOLUT", "N26", "WISE", "REDSYS",
        "GETNET", "COMERCIA", "PAYCOMET", "STRIPE", "ADYEN"
    )

    private fun containsWord(u: String, w: String): Boolean =
        Regex("""\b""" + Regex.escape(w) + """\b""").containsMatchIn(u)

    /** Lines scanned first for the merchant — on upright receipts the
     * name sits in the header. */
    private const val HEAD_LINES = 8

    /** A line holding only a price ("4,25", "1,25 EUR") — the line
     * directly above it is a product description, never the name. */
    private val PRICE_LINE =
        Regex("""^[+*.]*\s*\d{1,4}[.,]\d{2}\s*([€$£]|EUR|USD|GBP)?\s*$""")

    /**
     * Street-address openings on receipt headers ("C/ MAYOR 12",
     * "AV. DE LA PAZ") — they describe where the shop is, and a long
     * address must not outscore a short real name.
     */
    private val ADDRESS_LINE = Regex(
        """^(C/|C\.|CL\.?\s|CALLE\s|AV\.?\s|AVDA\.?\s|PLAZA\s|PZA\.?\s|""" +
            """URB\.?\s|CTRA\.?\s|CARRETERA\s|CAMINO\s)"""
    )

    /**
     * How credible a surviving line is as a business name. Real names
     * are multi-word and consistently cased; OCR-mangled legends show
     * mid-token case breaks ("DISPOsITIV") and dots joining
     * multi-letter fragments ("VERIF.EN").
     */
    private fun merchantScore(l: String): Int {
        var score = 0
        for (tok in l.split(Regex("""\s+"""))) {
            if (tok.count { it.isLetter() } >= 2) score += 2
            if (tok.zipWithNext().any { (a, b) -> a.isLowerCase() && b.isUpperCase() }) {
                score -= 5
            }
            if (Regex("""[A-Za-z]{2,}\.[A-Za-z]{2,}""").containsMatchIn(tok)) {
                score -= 5
            }
            if (tok.any { it.isDigit() }) score -= 3
        }
        return score
    }

    /**
     * Lines that carry an amount but never name the amount due: subtotal,
     * cash tendered, change given back, refunds received.
     */
    private val NON_TOTAL_LABELS = listOf(
        "SUBTOTAL", "SUB-TOTAL", "ENTREGADO", "IMPORTE RECIBIDO",
        "CAMBIO", "DEVUELT", "RESTO", "EFECTIVO "
    )

    /**
     * Phrases that semantically label an amount even without a
     * "TOTAL" keyword ("Has recibido 25,00", "Has gastado 3,08").
     */
    private val AMOUNT_CONTEXT = listOf(
        "HAS RECIBIDO", "TE HAN ENVIADO", "HAS GASTADO",
        "TE HAN COBRADO", "PAGASTE", "INGRESO"
    )
    private val RECEIPT_HINTS = listOf("TOTAL", "IMPORTE", "TICKET", "FACTURA", "IVA", "COMPRA")
    private val INCOME_HINTS = listOf(
        "HAS RECIBIDO", "TE HAN ENVIADO", "REMITENTE", "INGRESO",
        "ABONO", "DEVOLUCION", "REEMBOLSO", "COBRO RECIBIDO"
    )
    private val INSTALLMENT_HINTS = listOf("PLAZO", "CUOTA", "INSTALLMENT", "PAY IN")

    private val ACCENTS: Map<Char, Char> = buildMap {
        mapOf(
            'a' to "áàäâÁÀÄÂ",
            'e' to "éèëêÉÈËÊ",
            'i' to "íìïîÍÌÏÎ",
            'o' to "óòöôÓÒÖÔ",
            'u' to "úùüûÚÙÜÛ",
            'n' to "ñÑ",
            'c' to "çÇ"
        ).forEach { (plain, accented) ->
            accented.forEach {
                put(it, if (it.isUpperCase()) plain.uppercaseChar() else plain)
            }
        }
    }

    fun stripAccents(s: String): String =
        s.map { ACCENTS[it] ?: it }.joinToString("")

    private fun cleanAmount(s: String): String =
        s.replace('O', '0').replace('o', '0').replace('l', '1').replace('I', '1')

    private fun toCents(intPart: String, decPart: String): Long? {
        val intClean = intPart.replace(Regex("[.,\\s]"), "")
        val cents = (intClean.toLongOrNull() ?: return null) * 100 +
            (cleanAmount(decPart).toLongOrNull() ?: return null)
        return cents
    }

    private fun amountsIn(line: String): List<Long> =
        AMOUNT.findAll(line)
            .mapNotNull { toCents(it.groupValues[1], it.groupValues[2]) }
            .toList()

    /** Currency symbols/codes present in a single line. */
    private fun currenciesIn(line: String): Set<String> {
        val u = stripAccents(line.uppercase())
        val out = mutableSetOf<String>()
        if (u.contains("€") || u.contains("EUR")) out += "EUR"
        if (u.contains("$") || u.contains("USD")) out += "USD"
        if (u.contains("£") || u.contains("GBP")) out += "GBP"
        return out
    }

    private val CURRENCY_TOK = Regex("""€|\$|£|\bEUR\b|\bUSD\b|\bGBP\b""")

    private fun tokToCurrency(tok: String): String? = when (tok) {
        "€", "EUR" -> "EUR"
        "$", "USD" -> "USD"
        "£", "GBP" -> "GBP"
        else -> null
    }

    /**
     * Currency tokens DIRECTLY adjacent to an amount: only whitespace
     * may separate the token from its figure. A token separated by an
     * unrelated label word does NOT cross it — in
     * "TOTAL 39,49 SALDO € 1500,00" the € binds to 1500,00 (prefix of
     * the balance), never to 39,49.
     */
    private fun adjacentCurrencies(seg: String, side: String): Set<String> {
        val u = stripAccents(seg.uppercase())
        val toks = CURRENCY_TOK.findAll(u).toList()
        if (toks.isEmpty()) return emptySet()
        return if (side == "left") {
            // segment right of the amount: FIRST token binds if only
            // whitespace lies between the amount's end and the token.
            val m = toks.first()
            if (u.substring(0, m.range.first).trim().isEmpty())
                setOfNotNull(tokToCurrency(u.substring(m.range)))
            else emptySet()
        } else {
            // segment left of the amount: LAST token binds if only
            // whitespace lies between the token and the amount's start.
            val m = toks.last()
            if (u.substring(m.range.last + 1).trim().isEmpty())
                setOfNotNull(tokToCurrency(u.substring(m.range)))
            else emptySet()
        }
    }

    /**
     * Currencies attached to a specific amount within its line: a
     * token binds only when directly adjacent — before it
     * ("USD 39,49") or right after it ("39,49 €") — bounded by the
     * neighbouring amounts.
     *
     * [beforeFloor] is the earliest position the "before" region may
     * start: for a labeled amount it is the end of ITS label, so a
     * currency from an earlier figure ("1500,00 € SALDO TOTAL 39,49
     * USD") can never leak across the label onto the total. Bounds
     * are clamped — valid OCR text can never produce an invalid
     * substring range.
     */
    private fun currenciesAroundAmount(
        line: String,
        matches: List<MatchResult>,
        index: Int,
        beforeFloor: Int
    ): Set<String> {
        val m = matches[index]
        val prevEnd = matches.getOrNull(index - 1)?.range?.last?.plus(1) ?: 0
        val start = maxOf(prevEnd, beforeFloor.coerceIn(0, line.length))
        val before =
            if (start >= m.range.first) "" else line.substring(start, m.range.first)
        val nextStart = matches.getOrNull(index + 1)?.range?.first ?: line.length
        val after =
            if (m.range.last + 1 >= nextStart) ""
            else line.substring(m.range.last + 1, nextStart)
        return adjacentCurrencies(before, "right") +
               adjacentCurrencies(after, "left")
    }

    /**
     * Ranges of every amount label in the line, overlapping matches
     * merged ("TOTAL" inside "TOTAL A PAGAR" is one label). A line may
     * carry several labels — each names its own following amount.
     */
    private fun labelRanges(u: String): List<IntRange> {
        val raw = mutableListOf<IntRange>()
        for (label in TOTAL_LINES + AMOUNT_CONTEXT) {
            var idx = u.indexOf(label)
            while (idx >= 0) {
                raw += idx until idx + label.length
                idx = u.indexOf(label, idx + 1)
            }
        }
        return raw.sortedBy { it.first }.fold(mutableListOf()) { acc, r ->
            val last = acc.lastOrNull()
            if (last != null && r.first <= last.last + 1) {
                acc[acc.lastIndex] = last.first..maxOf(last.last, r.last)
            } else acc += r
            acc
        }
    }

    private fun parseInternal(
        raw: String,
        categories: List<String>,
        today: LocalDate
    ): ParsedTicket {
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val upper = stripAccents(raw.uppercase())

        // Total: only a line explicitly labeled as the amount due counts as
        // confirmed evidence. SUBTOTAL / cash tendered / change lines are
        // excluded. Without a labeled line we fall back to the largest
        // amount, but that is a guess — it is marked INFERRED, never VALUE.
        // Each labeled candidate keeps the currencies attached to ITS
        // amount so a conflicting second figure cannot inherit them.
        val labeledAmounts = mutableListOf<Pair<Long, Set<String>>>()
        val unlabeledAmounts = mutableListOf<Long>()
        val amountLineCurrencies = mutableSetOf<String>()
        val boundElsewhereCurrencies = mutableSetOf<String>()
        // OCR/terminals often print the label and its amount on
        // SEPARATE lines ("TOTAL" \n "39,49 EUR"): a label-only line
        // labels the first amount on the next amount-bearing line.
        var labelPending = false
        for (line in lines) {
            val u = stripAccents(line.uppercase())
            val amounts = amountsIn(line)
            val hasNonTotal = NON_TOTAL_LABELS.any { u.contains(it) }
            if (amounts.isEmpty()) {
                // A label-only line labels ONLY the first amount on the
                // IMMEDIATELY following line — an unrelated line in
                // between ("TOTAL" / "SALDO DISPONIBLE" / "1500,00 EUR")
                // expires it, so a stray balance can never inherit a
                // stale total label.
                labelPending = !hasNonTotal && labelRanges(u).isNotEmpty()
                continue
            }
            amountLineCurrencies += currenciesIn(line)
            if (hasNonTotal) { labelPending = false; continue }
            val labels = labelRanges(u)
            val matches = AMOUNT.findAll(line).toList()
            val labeledIdxs = mutableSetOf<Int>()
            var lineHadLabel = false
            if (labels.isNotEmpty()) {
                // Every label names the amount that follows it ("PAGASTE
                // 15,00", "TOTAL 43,20") — a line may carry several
                // labeled totals ("TOTAL 39,49 USD TOTAL 42,00 EUR") and
                // ALL are collected; conflicting ones resolve to UNKNOWN.
                labelPending = false
                for (labelRange in labels) {
                    val labeled = matches.withIndex().firstOrNull {
                        it.value.range.first >= labelRange.last + 1
                    } ?: continue
                    labeledIdxs += labeled.index
                }
                lineHadLabel = labeledIdxs.isNotEmpty()
            } else if (labelPending) {
                // The label sat on the previous line: its amount is the
                // first figure here. Repeated matching lines ("TARJETA
                // 39,49" echoing "TOTAL 39,49") stay consistent — equal
                // values never conflict, different ones resolve to
                // UNKNOWN.
                labeledIdxs += 0
                labelPending = false
                lineHadLabel = true
            }
            // A masked amount ("******5,00EUR" — terminal emphasis on
            // the amount due) is labeled evidence on its own.
            for ((i, m) in matches.withIndex()) {
                if (i !in labeledIdxs &&
                    line.substring(0, m.range.first).trimEnd().endsWith("*")
                ) {
                    labeledIdxs += i
                    lineHadLabel = true
                }
            }
            for (i in labeledIdxs) {
                toCents(
                    matches[i].groupValues[1],
                    matches[i].groupValues[2]
                )?.let { cents ->
                    labeledAmounts += cents to currenciesAroundAmount(
                        line, matches, i, 0
                    )
                }
            }
            // A currency attached to a NON-labeled amount ON A LABELED
            // LINE belongs to that other figure ("TOTAL 39,49 SALDO
            // 1500,00 €" → the € is the balance's): it is conflicting
            // context, not inferable evidence for the total. Currencies
            // on fully unlabeled lines stay context — a single one is
            // inferred ("PAGADO CON TARJETA 39,49 €").
            matches.forEachIndexed { i, _ ->
                if (i !in labeledIdxs) {
                    unlabeledAmounts += amounts[i]
                    if (lineHadLabel) {
                        boundElsewhereCurrencies += currenciesAroundAmount(
                            line, matches, i, 0
                        )
                    }
                }
            }
        }

        // Amounts explicitly labeled as the total due — used to tell a
        // bare product price from the receipt total itself: a line
        // above a bare price is a product description, but when that
        // price is the labeled total ("COLMADO" / "4,25" / "TOTAL
        // 4,25 EUR", also with the label on its own line) the line
        // above may be the merchant after all.
        val labeledTotals = labeledAmounts.map { it.first }.toSet()

        // The merchant is a heuristic, not verified text — it is marked
        // INFERRED so the review dialog flags it as a guess the user
        // should check. Receipt boilerplate, card/EMV data, masked or
        // amount-bearing lines, product descriptions (price on the
        // next line) and street addresses are rejected, and among the
        // survivors the most NAME-LIKE line wins. The header lines are
        // tried first; only when they hold pure boilerplate is the
        // whole text scanned — OCR block order is not reading order:
        // on a rotated photo of the real TPV ticket the lines came
        // back bottom-up and the name sat at index 19 of 25.
        val merchant = lines.indices
            .filter { i ->
                val l = lines[i]
                val u = stripAccents(l.uppercase())
                val letters = l.count { it.isLetter() }
                val next = lines.getOrNull(i + 1)?.trim().orEmpty()
                letters >= 3 &&
                    l.count { it.isDigit() } <= letters &&
                    !l.contains('*') &&
                    !AMOUNT.containsMatchIn(l) &&
                    !(PRICE_LINE.matches(next) &&
                        amountsIn(next).none { it in labeledTotals }) &&
                    !ADDRESS_LINE.containsMatchIn(u) &&
                    !DATE_FULL.containsMatchIn(l) && !DATE_ISO.containsMatchIn(l) &&
                    !TOTAL_LINES.any { u.contains(it) } &&
                    MERCHANT_REJECT.none { u.contains(it) } &&
                    MERCHANT_REJECT_WORDS.none { containsWord(u, it) } &&
                    ISSUER_WORDS.none { containsWord(u, it) }
            }
            .let { idx -> idx.filter { it < HEAD_LINES }.ifEmpty { idx } }
            .map { lines[it] }
            .maxByOrNull { merchantScore(it) }
        val merchantField =
            merchant?.let { TicketField.inferred(it) } ?: TicketField.unknown()

        // Multiple labeled totals with DIFFERENT values are conflicting
        // evidence — never silently keep the last one.
        val ambiguousLabeled =
            labeledAmounts.map { it.first }.distinct().size > 1
        val totalLabeled =
            if (ambiguousLabeled) null else labeledAmounts.lastOrNull()?.first
        // No labeled evidence -> UNKNOWN primary result. The largest
        // unlabeled amount is kept as a heuristic candidate, reported
        // separately and never scored as an extraction.
        val totalField = totalLabeled?.let { TicketField.of(it) }
            ?: TicketField.unknown()
        val totalCandidate = if (totalLabeled == null && !ambiguousLabeled) {
            unlabeledAmounts.maxOrNull()
        } else null

        // Currency is only direct evidence when it is attached to the
        // labeled amount itself — not merely somewhere on the same line.
        // A single currency on other amount-bearing lines is context —
        // INFERRED — unless it is bound to a different amount on the
        // labeled line. Conflicting or ambiguous evidence stays UNKNOWN
        // and the user chooses (never silently attach a currency).
        val labeledCurrencies = labeledAmounts.flatMap { it.second }.toSet()
        val contextCurrencies = amountLineCurrencies - boundElsewhereCurrencies
        val currencyField = when {
            ambiguousLabeled -> TicketField.unknown()
            totalLabeled != null && labeledCurrencies.size == 1 ->
                TicketField.of(labeledCurrencies.first())
            totalLabeled != null && labeledCurrencies.size > 1 ->
                TicketField.unknown()
            contextCurrencies.size == 1 ->
                TicketField.inferred(contextCurrencies.first())
            else -> TicketField.unknown()
        }

        val (dateField, timeField) = parseDateAndTime(lines, today)

        val payMethod = when {
            upper.contains("PAYPAL") -> "paypal"
            upper.contains("BIZUM") -> "bizum"
            else -> null
        }
        val payField = payMethod?.let { TicketField.of(it) } ?: TicketField.unknown()

        // Weak evidence (bare amounts, generic receipt hints) still
        // suggests a receipt — EXPENSE is offered but marked inferred.
        // Strong semantic verbs ("has recibido", "has gastado") and a
        // labeled total are direct evidence.
        val direction: Pair<String, Boolean>? = when {
            INCOME_HINTS.any { upper.contains(it) } -> "INCOME" to false
            totalLabeled != null -> "EXPENSE" to false
            RECEIPT_HINTS.any { upper.contains(it) } -> "EXPENSE" to true
            unlabeledAmounts.isNotEmpty() -> "EXPENSE" to true
            else -> null
        }
        val dirField = direction?.let { (v, inf) ->
            if (inf) TicketField.inferred(v) else TicketField.of(v)
        } ?: TicketField.unknown()

        // Installments: a hint word is direct evidence; its ABSENCE is
        // only an inference — not a confirmed "no".
        val installment = INSTALLMENT_HINTS.any { upper.contains(it) }

        // Category is matched by a loose name-substring heuristic —
        // useful, but not verified evidence: always INFERRED.
        val normText = stripAccents(raw.lowercase())
        val category = categories.firstOrNull { c ->
            c.isNotBlank() && normText.contains(stripAccents(c.lowercase()))
        }
        val catField =
            category?.let { TicketField.inferred(it) } ?: TicketField.unknown()

        return ParsedTicket(
            merchant = merchantField,
            totalCents = totalField,
            currency = currencyField,
            date = dateField,
            time = timeField,
            category = catField,
            payMethod = payField,
            direction = dirField,
            installment = if (installment) TicketField.of(true)
            else TicketField.inferred(false),
            totalCandidateCents = totalCandidate
        )
    }

    /**
     * Shared date+time extraction — the receipt parser and the banking
     * screenshot parser consume the same formats and the same honesty
     * contract: a two-digit or missing year is INFERRED, anything
     * unparseable stays UNKNOWN, and time is only accepted on the date
     * line or an adjacent line (a stray clock — e.g. a screenshot's
     * status bar — is rejected).
     */
    internal fun parseDateAndTime(
        lines: List<String>,
        today: LocalDate
    ): Pair<TicketField<String>, TicketField<String>> {
        var date: String? = null
        var dateInferred = false
        var dateLineIdx = -1
        for ((idx, line) in lines.withIndex()) {
            if (date != null) break
            val u = stripAccents(line.uppercase())
            val iso = DATE_ISO.find(line)
            if (iso != null) {
                val (y, m, d) = iso.destructured
                date = validDate(y.toInt(), m.toInt(), d.toInt(), today)
                if (date != null) dateLineIdx = idx
                continue
            }
            for (m in DATE_FULL.findAll(line)) {
                if (m.range.first > 0 &&
                    SKIP_DATE_NEAR.containsMatchIn(
                        u.substring(0, m.range.first).takeLast(24)
                    )
                ) continue
                var y = m.groupValues[3].toInt()
                val inferred = y <= 99
                if (inferred) {
                    val yy = today.year % 100
                    y = if (y <= yy) 2000 + y else 1900 + y
                }
                date = validDate(y, m.groupValues[2].toInt(), m.groupValues[1].toInt(), today)
                if (date != null) { dateInferred = inferred; dateLineIdx = idx; break }
            }
            if (date == null) {
                // A numeric date-ish token that failed the full-date
                // check ("27/11/20266") poisons the line — re-reading
                // "27/11" as a short date would silently reinterpret a
                // malformed year.
                if (NUMERIC_DATE_YEAR_RUN.containsMatchIn(u)) continue
                var malformedYear = false
                for (m in DATE_TEXT.findAll(u)) {
                    val mon = MONTHS[m.groupValues[2].take(3)] ?: continue
                    val yearText = m.groupValues[3]
                    // A year token must be exactly 2 or 4 digits —
                    // anything else ("20266", "202x", "824") is OCR
                    // noise: the date stays UNKNOWN for manual review
                    // rather than falling back to the current year.
                    if (yearText.isNotEmpty() &&
                        !(yearText.all { it.isDigit() } &&
                            (yearText.length == 2 || yearText.length == 4))
                    ) {
                        malformedYear = true
                        break
                    }
                    // A two-digit token immediately followed by ':' is
                    // a clock hour ("27 nov 16:02"), not a year — the
                    // year is absent, honestly inferred. A four-digit
                    // token is never a clock ("2016: 16:02" stays a
                    // valid explicit year).
                    var y = yearText.takeIf { it.isNotEmpty() }?.toInt()
                    if (y != null && yearText.length == 2 &&
                        u.drop(m.range.last + 1).trimStart().startsWith(':')
                    ) {
                        y = null
                    }
                    val inferred = y == null || y <= 99
                    if (y != null && y <= 99) {
                        val yy = today.year % 100
                        y = if (y <= yy) 2000 + y else 1900 + y
                    }
                    date = validDate(
                        y ?: today.year, mon,
                        m.groupValues[1].toInt(), today
                    )
                    if (date != null) {
                        dateInferred = inferred
                        dateLineIdx = idx
                        break
                    }
                }
                if (malformedYear) continue
            }
            if (date == null) {
                for (m in DATE_SHORT.findAll(line)) {
                    if (m.range.first > 0 &&
                        SKIP_DATE_NEAR.containsMatchIn(
                            u.substring(0, m.range.first).takeLast(24)
                        )
                    ) continue
                    if (m.value.contains(':')) continue
                    date = validDate(
                        today.year, m.groupValues[2].toInt(),
                        m.groupValues[1].toInt(), today
                    )
                    if (date != null) { dateInferred = true; dateLineIdx = idx; break }
                }
            }
        }
        val dateField = when {
            date == null -> TicketField.unknown()
            dateInferred -> TicketField.inferred(date!!)
            else -> TicketField.of(date!!)
        }

        // Time is only accepted on the date line or an adjacent line —
        // stray clocks (e.g. a status bar in a screenshot) are rejected.
        val time = if (dateLineIdx < 0) null else
            (dateLineIdx - 1..dateLineIdx + 1)
                .mapNotNull { lines.getOrNull(it) }
                .firstNotNullOfOrNull { l ->
                    TIME.find(l)?.let {
                        String.format(
                            "%02d:%02d",
                            it.groupValues[1].toInt(), it.groupValues[2].toInt()
                        )
                    }
                }
        return dateField to (time?.let { TicketField.of(it) } ?: TicketField.unknown())
    }

    private fun validDate(y: Int, m: Int, d: Int, today: LocalDate): String? {
        if (y < 1900 || m !in 1..12 || d !in 1..31) return null
        val date = runCatching { LocalDate.of(y, m, d) }.getOrNull() ?: return null
        if (date.isAfter(today)) return null
        return date.toString()
    }

    fun parse(
        ocrText: String,
        categories: List<String> = emptyList(),
        today: LocalDate = LocalDate.now()
    ): ParsedTicket = parseInternal(ocrText, categories, today)
}
