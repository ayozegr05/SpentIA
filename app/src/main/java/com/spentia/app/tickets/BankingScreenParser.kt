package com.spentia.app.tickets

import com.spentia.app.data.parser.NotificationParser
import java.time.LocalDate

/**
 * Deterministic parser for a banking app's SINGLE-TRANSACTION detail
 * screenshot (observed Spanish UI: "Has gastado", "Has recibido",
 * "Pago con tarjeta", "Comercio", "Total", "Bizum", "Remitente",
 * "Saveback"). The screen layout is not a receipt: the amount is a
 * signed headline, the merchant sits at the top, and secondary figures
 * (Saveback, interest, fees) must never become the primary total.
 *
 * Same honesty contract as [TicketParser]: fields are VALUE only on
 * direct evidence, heuristic guesses are INFERRED, anything unclear
 * stays UNKNOWN — the review dialog is the authority before saving.
 */
object BankingScreenParser {

    /**
     * Vocabulary only a transaction-detail screen produces — a receipt
     * never says "Has gastado" or "Remitente". At least one strong
     * marker is mandatory for classification.
     */
    private val STRONG_MARKERS = listOf(
        "HAS GASTADO", "HAS RECIBIDO", "HAS ENVIADO", "TE HAN ENVIADO",
        "PAGO CON TARJETA", "PAGO REALIZADO", "TRANSFERENCIA RECIBIDA",
        "TRANSFERENCIA ENVIADA", "REMITENTE", "SAVEBACK"
    )

    /**
     * Corroborating app-UI vocabulary — never sufficient alone (a
     * receipt also prints "TOTAL" or "TARJETA").
     */
    private val WEAK_MARKERS = listOf(
        "COMERCIO", "BIZUM", "VISA", "MASTERCARD", "TARJETA",
        "TRADE REPUBLIC", "CASHBACK", "CARD ••"
    )

    /** Signed headline amount: "−12,34", "+25,00 €" — decimals required
     * so a date hyphen ("29-11-2026") never counts as a sign. */
    private val SIGNED_AMOUNT =
        Regex("""([+\-−‐])\s*\d{1,3}(?:[.,\s]\d{3})*[.,]\d{2}""")

    /**
     * Conservative classification: a strong marker alone is not enough
     * — it must be corroborated by a weak marker or a signed amount.
     * Anything short of that routes to the receipt parser, the safe
     * default (its honest UNKNOWNs are already reviewed manually).
     */
    fun looksLike(lines: List<String>): Boolean {
        val uppers = lines.map { TicketParser.stripAccents(it.uppercase()) }
        val strong = uppers.count { u -> STRONG_MARKERS.any { u.contains(it) } }
        if (strong == 0) return false
        val weak = uppers.count { u -> WEAK_MARKERS.any { u.contains(it) } }
        val signed = lines.count { SIGNED_AMOUNT.containsMatchIn(it) }
        return strong + weak + signed >= 2
    }

    /**
     * Lines whose amounts describe secondary figures — rewards,
     * interest, fees, rates — never the transaction total.
     */
    private val SECONDARY_MARKERS = listOf(
        "SAVEBACK", "CASHBACK", "INTERES", "INTEREST", "RENDIMIENTO",
        "COMISION", "FEE", "RECOMPENSA", "REWARD", "ROUND UP", "%"
    )

    private val INCOME_VERBS = listOf(
        "HAS RECIBIDO", "TE HAN ENVIADO", "REMITENTE",
        "TRANSFERENCIA RECIBIDA", "BIZUM RECIBIDO", "ABONO"
    )
    private val EXPENSE_VERBS = listOf(
        "HAS GASTADO", "PAGO CON TARJETA", "HAS ENVIADO",
        "PAGO REALIZADO", "HAS PAGADO", "TRANSFERENCIA ENVIADA",
        "TE HAN COBRADO"
    )

    /**
     * App chrome and entities that can never be the merchant: bank
     * branding, card labels, the screen's own field labels and the
     * detail screen's section headers ("Resumen", "Detalles"…).
     */
    private val MERCHANT_REJECT = listOf(
        "TRADE REPUBLIC", "SAVEBACK", "VISA", "MASTERCARD", "TARJETA",
        "CARD", "COMERCIO", "REMITENTE", "TOTAL", "PAGO", "BIZUM",
        "GASTADO", "RECIBIDO", "ENVIADO", "TRANSFERENCIA", "INGRESO",
        "ABONO", "CASHBACK", "INTERES", "COMISION",
        "RESUMEN", "DETALLE", "COMPARTIR", "DESCARGAR", "DOCUMENTO",
        "DESGLOSE", "INFORMACION", "CONCEPTO", "CATEGORIA",
        "MOVIMIENTO", "ESTADO", "FECHA", "DESTINATARIO", "BENEFICIARIO",
        "INICIO", "IMPORTE", "SALDO", "DISPONIBLE",
        // Payment-method and status rows ("Pagado con → Google Pay",
        // "Efectivo", "Completada") — "PAGO" alone cannot cover them:
        // it is not a substring of "PAGADO". Seen leaking into the
        // merchant on a real card-payment screen.
        "PAGADO", "EFECTIVO", "GOOGLE PAY", "APPLE PAY",
        "COMPLETADA", "CANCELADA", "PENDIENTE", "BENEFICIOS",
        "NUMERO", "IBAN",
        // Document section labels, the help footer and abbreviated
        // wallet names seen in real OCR output.
        "COMPROBANTE", "CONTACTO", "AYUDA", "G PAY",
        // Field headings and free-text note rows — never the merchant,
        // whether they follow a bare label or sit beside the amount.
        "NOTA", "DESCRIPCION", "OBSERVACION", "COMENTARIO",
        "MENSAJE", "ASUNTO", "REFERENCIA", "MOTIVO"
    )

    /** "Comercio Epic Games" / "Remitente Ana" — labeled entity lines.
     * Matched on the RAW line so the captured value keeps its original
     * casing; accent-free label means no normalization is needed. */
    private val COMERCIO_LABEL =
        Regex("""^COMERCIO\b[:\s]*(.+)$""", RegexOption.IGNORE_CASE)
    private val REMITENTE_LABEL =
        Regex("""^REMITENTE\b[:\s]*(.+)$""", RegexOption.IGNORE_CASE)

    /** Recipient labels on outgoing Bizum/transfer screens. */
    private val RECIPIENT_LABEL = Regex(
        """^(?:DESTINATARIO|BENEFICIARIO)\b[:\s]*(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val TOTAL_LABEL = Regex("""\bTOTAL\b""")
    private val NON_TOTAL = listOf("SUBTOTAL", "SALDO", "BALANCE")

    /** Bare label words — a line that is ONLY a label delegates its
     *  value to the following line (the app renders them as rows). */
    private val LABEL_WORDS = setOf(
        "COMERCIO", "REMITENTE", "TOTAL", "DESTINATARIO", "BENEFICIARIO"
    )

    /**
     * Free-text field headings ("Nota", "Descripción"…) — the line
     * below them is user prose OWNED by that row, never a merchant,
     * in either extraction path. Matches the heading alone, as a
     * row title ("Nota personal") or inline ("Nota: regalo…") —
     * the inline form also owns the name-run that continues below.
     */
    private val FREETEXT_HEADINGS = setOf(
        "NOTA", "DESCRIPCION", "OBSERVACION", "COMENTARIO",
        "MENSAJE", "ASUNTO", "REFERENCIA", "MOTIVO", "CONCEPTO"
    )

    private fun isFreeTextHeading(upper: String): Boolean {
        val t = upper.trimEnd(':')
        return FREETEXT_HEADINGS.any {
            t == it || t.startsWith("$it ") || t.startsWith("$it:")
        }
    }

    private data class Candidate(val cents: Long, val currency: String, val idx: Int)

    /** Sign adjacent to a decimal amount: "+" → incoming, else outgoing. */
    private fun signOf(line: String): Int? =
        SIGNED_AMOUNT.find(line)?.let { if (it.groupValues[1] == "+") 1 else -1 }

    fun parse(
        ocrText: String,
        categories: List<String> = emptyList(),
        today: LocalDate = LocalDate.now()
    ): ParsedTicket {
        val lines = ocrText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val uppers = lines.map { TicketParser.stripAccents(it.uppercase()) }

        fun amountOf(i: Int) = NotificationParser.extractAmount(lines[i])
        fun isSecondary(i: Int) =
            SECONDARY_MARKERS.any { uppers[i].contains(it) }
        /** A secondary label rendered alone on its line ("Saveback")
         *  makes the amount row below it secondary too. */
        fun isBareSecondary(i: Int) = isSecondary(i) && amountOf(i) == null
        fun isBareTotal(i: Int) =
            TOTAL_LABEL.containsMatchIn(uppers[i]) &&
                NON_TOTAL.none { uppers[i].contains(it) } &&
                amountOf(i) == null
        fun isVerb(i: Int) =
            (INCOME_VERBS + EXPENSE_VERBS).any { uppers[i].contains(it) }

        // ---------- Primary amount ----------
        // EVERY candidate is collected: a later "Total" conflicting
        // with an earlier one is a conflict, not a fallback — and the
        // currencies must agree as well. Split rows are honoured both
        // ways: a bare "Total"/verb label delegates to the amount line
        // below it, while a bare secondary label marks the amount line
        // below as secondary — it can never become the total.
        val candidates = mutableListOf<Candidate>()
        for (i in lines.indices) {
            if (isSecondary(i)) continue
            if (i > 0 && isBareSecondary(i - 1)) continue
            val parsed = amountOf(i) ?: continue
            val isLabeled = (TOTAL_LABEL.containsMatchIn(uppers[i]) &&
                NON_TOTAL.none { uppers[i].contains(it) }) ||
                (i > 0 && isBareTotal(i - 1))
            val isVerb = isVerb(i) ||
                (i > 0 && isVerb(i - 1) && !isSecondary(i - 1) &&
                    amountOf(i - 1) == null)
            if (isLabeled || isVerb || signOf(lines[i]) != null) {
                candidates += Candidate(parsed.cents, parsed.currency, i)
            }
        }
        val distinctCents = candidates.map { it.cents }.distinct()
        val distinctCcy = candidates.map { it.currency }.distinct()

        // ---------- Direction ----------
        // Verbs and the sign on candidate lines are direct evidence;
        // income and expense signals together are a conflict -> UNKNOWN.
        // Secondary lines never vote — and a BARE verb line delegating
        // to a secondary amount row below it ("Has recibido" /
        // "0,24 € de Saveback") belongs to that secondary figure, so
        // it cannot vote either.
        fun isBareVerbToSecondary(i: Int) =
            isVerb(i) && amountOf(i) == null &&
                i + 1 < lines.size && isSecondary(i + 1)
        val incomeHit = lines.indices.any { i ->
            !isSecondary(i) && !isBareVerbToSecondary(i) &&
                INCOME_VERBS.any { uppers[i].contains(it) }
        } || candidates.any { signOf(lines[it.idx]) == 1 }
        val expenseHit = lines.indices.any { i ->
            !isSecondary(i) && !isBareVerbToSecondary(i) &&
                EXPENSE_VERBS.any { uppers[i].contains(it) }
        } || candidates.any { signOf(lines[it.idx]) == -1 }

        // ---------- Merchant / sender ----------
        // Explicit labels are direct evidence (VALUE) and win over the
        // headline guess — but only when the captured text survives the
        // same gate as a headline: a label line followed by chrome
        // ("Comercio" / "Resumen"), a date, an amount or another field
        // heading yields no VALUE, never a chrome merchant.
        fun merchantCandidateValue(raw: String): String? {
            val v = raw.trim().take(40)
            if (v.length < 2 || v.count { it.isLetter() } < 2) return null
            // A display-truncated name ("S&P 500 Information Tech US...")
            // is not the full merchant — skip it rather than save a
            // clipped string or a Saveback product label.
            if (v.endsWith("...") || v.endsWith('…')) return null
            // Mostly digits ("G 25100)", phone ids) is not a name.
            if (v.count { it.isDigit() } > v.count { it.isLetter() } / 2)
                return null
            val u = TicketParser.stripAccents(v.uppercase())
            if (u.trimEnd(':') in LABEL_WORDS) return null
            if (NotificationParser.extractAmount(v) != null) return null
            if (MERCHANT_REJECT.any { u.contains(it) }) return null
            if (INCOME_VERBS.any { u.contains(it) }) return null
            if (EXPENSE_VERBS.any { u.contains(it) }) return null
            if (SECONDARY_MARKERS.any { u.contains(it) }) return null
            if (!TicketParser.parseDateAndTime(listOf(v), today).first.isUnknown)
                return null
            return v
        }

        /**
         * First non-secondary amount line after the bare "Total" label —
         * observed anchor of the value block: ML Kit emits every label
         * first, then every value in the same order, so the labeled
         * name sits right above its sibling amount row.
         */
        fun labeledAmountAnchor(from: Int): Int? {
            val bareTotalIdx =
                (from..lines.lastIndex).firstOrNull { isBareTotal(it) }
                    ?: return null
            for (i in bareTotalIdx + 1..lines.lastIndex) {
                if (isSecondary(i) || (i > 0 && isBareSecondary(i - 1)))
                    continue
                if (amountOf(i) != null) return i
            }
            return null
        }

        /**
         * End of the label cluster in labels-first ordering: the first
         * line after `from` that is a plausible value or an amount.
         */
        fun labelClusterEnd(from: Int): Int {
            for (i in from + 1 until lines.size)
                if (amountOf(i) != null ||
                    merchantCandidateValue(lines[i]) != null)
                    return i
            return lines.size
        }

        /**
         * Lines identified as free-text note content. In labels-first
         * ordering a note heading inside the label cluster pairs with
         * the LAST name-like value of the block — that content can
         * never be promoted to merchant through any fallback.
         */
        fun isLabelLikeLine(i: Int): Boolean =
            amountOf(i) == null && merchantCandidateValue(lines[i]) == null

        /** Inside a contiguous run of label-like lines that contains
         *  a bare LABEL_WORDS label — i.e. part of the label cluster. */
        fun inLabelCluster(h: Int): Boolean {
            var a = h
            while (a - 1 >= 0 && isLabelLikeLine(a - 1)) a--
            var b = h
            while (b + 1 < lines.size && isLabelLikeLine(b + 1)) b++
            return (a..b).any { uppers[it].trimEnd(':') in LABEL_WORDS }
        }

        /**
         * Lines owned by STANDALONE free-text blocks anywhere in the
         * input — before, between or after the labels. A heading
         * outside the label cluster owns the contiguous run of
         * name-like lines below it; that content can never reach a
         * merchant fallback. Cluster headings are handled by the
         * labels-first pairing in [noteContentIndices] instead.
         */
        fun standaloneNoteContent(): Set<Int> {
            val owned = mutableSetOf<Int>()
            for (h in lines.indices) {
                if (!isFreeTextHeading(uppers[h]) || inLabelCluster(h))
                    continue
                var j = h + 1
                while (j < lines.size &&
                    merchantCandidateValue(lines[j]) != null) {
                    owned += j
                    j++
                }
            }
            return owned
        }
        val ownedContent = standaloneNoteContent()

        fun noteContentIndices(bareIdx: Int, clusterEnd: Int): Set<Int> {
            if (bareIdx < 0) return emptySet()
            if ((bareIdx until clusterEnd).none { isFreeTextHeading(uppers[it]) })
                return emptySet()
            val names = (clusterEnd until lines.size).filter {
                merchantCandidateValue(lines[it]) != null
            }
            if (names.isEmpty()) return emptySet()
            val anchor = labeledAmountAnchor(bareIdx)
            val above = if (anchor == null) emptyList()
                else names.filter { it < anchor }
            val below = if (anchor == null) names
                else names.filter { it > anchor }
            // Every name below the Total amount is note content. Above
            // it, a SINGLE name is the label's value only when the
            // note content is already accounted for below — any other
            // arrangement is ambiguous ownership, never a merchant.
            val eligible = if (above.size == 1 && below.isNotEmpty())
                setOf(above.single()) else emptySet()
            return names.toSet() - eligible
        }

        /** value to `true` when it is direct inline/next-line evidence. */
        fun labeledName(labels: Set<String>, re: Regex): Pair<String, Boolean>? {
            var bareIdx = -1
            for (i in lines.indices) {
                re.find(lines[i])?.groupValues?.get(1)
                    ?.let { merchantCandidateValue(it) }
                    ?.let { return it to true }
                if (uppers[i].trimEnd(':') in labels) {
                    if (bareIdx < 0) bareIdx = i
                    lines.getOrNull(i + 1)
                        ?.let { merchantCandidateValue(it) }
                        ?.let { return it to true }
                }
            }
            // Labels-first ordering (real TR screens): the bare label's
            // value is the nearest valid name above the Total amount —
            // positional association, honest INFERRED. The scan stops
            // at another bare label: values never cross field headings.
            if (bareIdx >= 0) {
                val labelClusterEnd = labelClusterEnd(bareIdx)
                val noteContentIdx = noteContentIndices(bareIdx, labelClusterEnd)
                labeledAmountAnchor(bareIdx)?.let { anchor ->
                    for (j in anchor - 1 downTo bareIdx + 1) {
                        if (uppers[j].trimEnd(':') in LABEL_WORDS) break
                        if (j in noteContentIdx || j in ownedContent)
                            continue
                        // A free-text heading inside the VALUE block
                        // owns the line below it — that content is not
                        // this label's value. (Inside the label cluster
                        // the next line is another row's value.)
                        if (j - 1 >= labelClusterEnd &&
                            isFreeTextHeading(uppers[j - 1])) continue
                        merchantCandidateValue(lines[j])
                            ?.let { return it to false }
                    }
                }
            }
            return null
        }
        val labeledMerchant =
            labeledName(setOf("COMERCIO"), COMERCIO_LABEL)
        val sender = labeledName(setOf("REMITENTE"), REMITENTE_LABEL)
        val recipient =
            labeledName(setOf("DESTINATARIO", "BENEFICIARIO"), RECIPIENT_LABEL)

        // Headline: first name-like line that is not app chrome — a
        // heuristic, marked INFERRED; labeled "Comercio"/"Remitente"
        // lines are direct evidence (VALUE) used only as fallback.
        val headlineBare = lines.indices.firstOrNull {
            uppers[it].trimEnd(':') in LABEL_WORDS
        } ?: -1
        val headlineNoteIdx =
            noteContentIndices(headlineBare, labelClusterEnd(headlineBare))
        val headline = lines.indices.firstOrNull { idx ->
            val l = lines[idx]
            val u = uppers[idx]
            val letters = l.count { it.isLetter() }
            letters >= 3 &&
                l.count { it.isDigit() } <= letters / 2 &&
                !l.contains('*') && !l.contains('•') &&
                !l.endsWith("...") && !l.endsWith('…') &&
                idx !in headlineNoteIdx &&
                // Content owned by a free-text block — anywhere in the
                // input — is user prose, not a headline merchant.
                idx !in ownedContent &&
                (idx == 0 || !isFreeTextHeading(uppers[idx - 1])) &&
                NotificationParser.extractAmount(l) == null &&
                !TOTAL_LABEL.containsMatchIn(u) &&
                !INCOME_VERBS.any { u.contains(it) } &&
                !EXPENSE_VERBS.any { u.contains(it) } &&
                !SECONDARY_MARKERS.any { u.contains(it) } &&
                !MERCHANT_REJECT.any { u.contains(it) } &&
                !COMERCIO_LABEL.containsMatchIn(u) &&
                !REMITENTE_LABEL.containsMatchIn(u) &&
                TicketParser.parseDateAndTime(listOf(l), today).first.isUnknown
        }?.let { lines[it] }

        // Inline/next-line label values are VALUE; the positional
        // value-block match is INFERRED — but still beats the bare
        // headline guess.
        val inlineMerchant = labeledMerchant?.takeIf { it.second }?.first
            ?: sender?.takeIf { it.second }?.first
            ?: recipient?.takeIf { it.second }?.first
        val inferredLabeled = labeledMerchant?.first
            ?: sender?.first ?: recipient?.first
        val merchantField = when {
            inlineMerchant != null -> TicketField.of(inlineMerchant)
            inferredLabeled != null ->
                TicketField.inferred(inferredLabeled.take(40))
            headline != null -> TicketField.inferred(headline.take(40))
            else -> TicketField.unknown()
        }

        // ---------- Pay method ----------
        val upper = uppers.joinToString(" ")
        val payMethod = when {
            upper.contains("BIZUM") -> "bizum"
            upper.contains("TARJETA") || upper.contains("VISA") ||
                upper.contains("MASTERCARD") || upper.contains("CARD") -> "tarjeta"
            else -> null
        }

        val (dateField, timeField) = TicketParser.parseDateAndTime(lines, today)

        // Category: same loose name-substring heuristic as the receipt
        // parser — useful, but not verified evidence: always INFERRED.
        val normText = TicketParser.stripAccents(ocrText.lowercase())
        val category = categories.firstOrNull { c ->
            c.isNotBlank() &&
                normText.contains(TicketParser.stripAccents(c.lowercase()))
        }

        return ParsedTicket(
            merchant = merchantField,
            totalCents = if (distinctCents.size == 1)
                TicketField.of(distinctCents.single()) else TicketField.unknown(),
            currency = if (distinctCcy.size == 1)
                TicketField.of(distinctCcy.single()) else TicketField.unknown(),
            date = dateField,
            time = timeField,
            category = category?.let { TicketField.inferred(it) }
                ?: TicketField.unknown(),
            payMethod = payMethod?.let { TicketField.of(it) }
                ?: TicketField.unknown(),
            direction = when {
                incomeHit && !expenseHit -> TicketField.of("INCOME")
                expenseHit && !incomeHit -> TicketField.of("EXPENSE")
                else -> TicketField.unknown()
            },
            installment = TicketField.inferred(false),
            documentKind = DocumentKind.BANK_SCREEN,
            totalCandidateCents = null
        )
    }
}
