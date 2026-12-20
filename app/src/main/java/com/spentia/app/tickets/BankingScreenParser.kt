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
     * branding, card labels and the screen's own field labels.
     */
    private val MERCHANT_REJECT = listOf(
        "TRADE REPUBLIC", "SAVEBACK", "VISA", "MASTERCARD", "TARJETA",
        "CARD", "COMERCIO", "REMITENTE", "TOTAL", "PAGO", "BIZUM",
        "GASTADO", "RECIBIDO", "ENVIADO", "TRANSFERENCIA", "INGRESO",
        "ABONO", "CASHBACK", "INTERES", "COMISION"
    )

    /** "Comercio Epic Games" / "Remitente Ana" — labeled entity lines.
     * Matched on the RAW line so the captured value keeps its original
     * casing; accent-free label means no normalization is needed. */
    private val COMERCIO_LABEL =
        Regex("""^COMERCIO\b[:\s]*(.+)$""", RegexOption.IGNORE_CASE)
    private val REMITENTE_LABEL =
        Regex("""^REMITENTE\b[:\s]*(.+)$""", RegexOption.IGNORE_CASE)

    private val TOTAL_LABEL = Regex("""\bTOTAL\b""")
    private val NON_TOTAL = listOf("SUBTOTAL", "SALDO", "BALANCE")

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

        fun isSecondary(i: Int) =
            SECONDARY_MARKERS.any { uppers[i].contains(it) }

        // ---------- Primary amount ----------
        // Priority: an explicit "Total" label, then the verb-line
        // amount, then a signed headline. Distinct values across
        // sources are conflicting evidence -> UNKNOWN, never a guess.
        var labeledTotal: Candidate? = null
        var verbAmount: Candidate? = null
        var signedAmount: Candidate? = null
        for (i in lines.indices) {
            if (isSecondary(i)) continue
            val parsed = NotificationParser.extractAmount(lines[i]) ?: continue
            val cand = Candidate(parsed.cents, parsed.currency, i)
            val u = uppers[i]
            if (labeledTotal == null && TOTAL_LABEL.containsMatchIn(u) &&
                NON_TOTAL.none { u.contains(it) }
            ) {
                labeledTotal = cand
            }
            if (verbAmount == null &&
                (INCOME_VERBS + EXPENSE_VERBS).any { u.contains(it) }
            ) {
                verbAmount = cand
            }
            if (signedAmount == null && signOf(lines[i]) != null) {
                signedAmount = cand
            }
        }
        val primaries = listOfNotNull(labeledTotal, verbAmount, signedAmount)
        val primary =
            if (primaries.map { it.cents }.distinct().size == 1) primaries.first()
            else null

        // ---------- Direction ----------
        // Verbs and the sign on the primary line are direct evidence;
        // income and expense signals together are a conflict -> UNKNOWN.
        val incomeHit = uppers.any { u -> INCOME_VERBS.any { u.contains(it) } } ||
            primaries.any { signOf(lines[it.idx]) == 1 }
        val expenseHit = uppers.any { u -> EXPENSE_VERBS.any { u.contains(it) } } ||
            primaries.any { signOf(lines[it.idx]) == -1 }

        // ---------- Merchant / sender ----------
        val labeledMerchant = lines.asSequence()
            .mapNotNull { l ->
                COMERCIO_LABEL.find(l)?.groupValues?.get(1)
                    ?.trim()?.take(40)
            }.firstOrNull()?.takeIf { it.length >= 2 }
        val sender = lines.asSequence()
            .mapNotNull { l ->
                REMITENTE_LABEL.find(l)?.groupValues?.get(1)
                    ?.trim()?.take(40)
            }.firstOrNull()?.takeIf { it.length >= 2 }

        // Headline: first name-like line that is not app chrome — a
        // heuristic, marked INFERRED; labeled "Comercio"/"Remitente"
        // lines are direct evidence (VALUE) used only as fallback.
        val headline = lines.firstOrNull { l ->
            val u = TicketParser.stripAccents(l.uppercase())
            val letters = l.count { it.isLetter() }
            letters >= 3 &&
                l.count { it.isDigit() } <= letters / 2 &&
                !l.contains('*') && !l.contains('•') &&
                NotificationParser.extractAmount(l) == null &&
                !TOTAL_LABEL.containsMatchIn(u) &&
                !INCOME_VERBS.any { u.contains(it) } &&
                !EXPENSE_VERBS.any { u.contains(it) } &&
                !SECONDARY_MARKERS.any { u.contains(it) } &&
                !MERCHANT_REJECT.any { u.contains(it) } &&
                !COMERCIO_LABEL.containsMatchIn(u) &&
                !REMITENTE_LABEL.containsMatchIn(u) &&
                TicketParser.parseDateAndTime(listOf(l), today).first.isUnknown
        }

        val merchantField = when {
            headline != null -> TicketField.inferred(headline.take(40))
            sender != null -> TicketField.of(sender)
            labeledMerchant != null -> TicketField.of(labeledMerchant)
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
            totalCents = primary?.let { TicketField.of(it.cents) }
                ?: TicketField.unknown(),
            currency = primary?.let { TicketField.of(it.currency) }
                ?: TicketField.unknown(),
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
            totalCandidateCents = null
        )
    }
}
