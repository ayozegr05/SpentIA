package com.spentia.app.data.gmail

import com.spentia.app.data.parser.NotificationParser
import java.util.Base64

/**
 * GMAIL-01c: interpretation of a candidate PayPal mail fetched in
 * FULL format (design GMAIL-01 §4.2/§4.3).
 *
 * Hard rules implemented here:
 * - The body is parsed IN MEMORY only — never persisted raw. What
 *   survives is the minimal [MailSnapshot] evidence (§4.1).
 * - A plan total never proves an installment amount; missing total,
 *   count or schedule leaves the field NULL — nothing is invented.
 * - Classification reuses the existing PayPal classifier vocabulary
 *   (`NotificationParser.classifyPaypalMessage`) and adds loan/plan
 *   approval detection — an approval is never a performed payment.
 */
object PaypalMailParser {

    /** movementClass value for a requested/announced refund — money
     *  not yet credited, never a movement. */
    const val PENDING_REFUND = "PENDING_REFUND"


    /** What the mail IS, beyond the notification-era classes. */
    enum class MailKind {
        /** Payment already performed/processed ("has realizado un pago",
         *  "se ha procesado"). */
        PERFORMED,

        /** Future installment reminder ("está en camino", "próximo
         *  pago"). Evidence of a plan, never of a charge. */
        UPCOMING,

        /** Plan/payment-plan total vocabulary without reliable
         *  breakdown — or with it (the breakdown decides the
         *  proposal richness, not the kind). */
        PLAN_TOTAL_AMBIGUOUS,

        /** Loan/credit/plan APPROVAL — bitácora only, never a
         *  proposal nor a payment. */
        LOAN_APPROVAL,

        /** Anything else (no review item, no proposal). */
        OTHER
    }

    /** One extracted installment line of a real breakdown. */
    data class InstallmentRow(
        val number: Int,
        val cents: Long?,
        /** ISO date `yyyy-MM-dd` when the mail states one. */
        val date: String? = null
    )

    /** Minimal parsed evidence — persisted as snapshotJson (§4.1)
     *  or scheduleJson (§4.2.1). Everything nullable: only what the
     *  mail literally stated. */
    data class MailSnapshot(
        val kind: MailKind,
        val amountCents: Long? = null,
        val currency: String? = null,
        val merchant: String? = null,
        /** Operation correlators: transaction ids / references stated
         *  in the mail — the ONLY verifiable common-reference material
         *  (§4.3). Bare long alphanumeric tokens count too: they are
         *  cheap to compare literally and never fabricated. */
        val references: List<String> = emptyList(),
        /** "2 de 3" — the installment number when explicit. */
        val installmentNo: Int? = null,
        val installmentTotal: Int? = null,
        /** Plan breakdown — null fields where unreliable. */
        val totalCents: Long? = null,
        val installmentsNo: Int? = null,
        val installmentCents: Long? = null,
        val schedule: List<InstallmentRow> = emptyList(),
        /** internalDate of the message (ms epoch) — the closest thing
         *  to a mail date Gmail attests. */
        val internalDate: Long? = null,
        /** Financial movement classification of the FULL mail text at
         *  process time (audit): EXPENSE / REFUND / INCOME /
         *  REIMBURSEMENT, or PENDING_REFUND for a requested/announced
         *  refund (money not yet credited — never a movement).
         *  Persisting it here is what allows materialize() to honour
         *  it without re-reading Gmail. Null only in legacy snapshots
         *  written before this field existed. */
        val movementClass: String? = null
    )

    // ---------- Body extraction (memory only) ----------

    /**
     * Plain text of the message: the FIRST text/plain part found in
     * MIME order; falling back to stripped text/html. Base64url
     * decode failures yield nothing — an unreadable body is never
     * guessed.
     */
    internal fun plainText(msg: GmailMessage): String? {
        val parts = flatten(msg.payload)
        val plain = parts.firstOrNull {
            it.mimeType.equals("text/plain", ignoreCase = true)
        }?.body?.data?.let { decodeBase64Url(it) }
        if (!plain.isNullOrBlank()) return plain
        val html = parts.firstOrNull {
            it.mimeType.equals("text/html", ignoreCase = true)
        }?.body?.data?.let { decodeBase64Url(it) }
        return html?.let { stripHtml(it) }?.takeIf { it.isNotBlank() }
    }

    private fun flatten(payload: GmailPayload?): List<GmailPayload> {
        if (payload == null) return emptyList()
        val children = payload.parts.orEmpty().flatMap { flatten(it) }
        return listOf(payload) + children
    }

    internal fun decodeBase64Url(data: String): String? =
        runCatching {
            String(Base64.getUrlDecoder().decode(data), Charsets.UTF_8)
        }.getOrNull()

    /** Tags out, entities decoded, structural breaks to newlines. */
    internal fun stripHtml(html: String): String =
        html.replace(Regex("(?i)<(br|/p|/div|/tr|/li|/h[1-6])[^>]*>"), "\n")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex("\\n\\s+"), "\n")
            .trim()

    // ---------- Classification ----------

    /**
     * Loan/credit/plan approval vocabulary (ES/EN) — an approval is
     * evidence of NOTHING executed: bitácora only (§4.2). Checked
     * BEFORE the performed/plan classes because approval mails often
     * embed plan vocabulary ("a plazos", "cuotas").
     */
    private val loanApprovalRegex = Regex(
        """aprobaci[oó]n de (?:tu |el )?(?:pr[ée]stamo|cr[ée]dito)|""" +
            """(?:pr[ée]stamo|cr[ée]dito|loan)[^.]{0,40}aprobad|""" +
            """solicitud de (?:pr[ée]stamo|cr[ée]dito) aceptada|""" +
            """loan application approved|credit approved""",
        RegexOption.IGNORE_CASE
    )

    fun classify(text: String): MailKind {
        if (loanApprovalRegex.containsMatchIn(text)) return MailKind.LOAN_APPROVAL
        return when (NotificationParser.classifyPaypalMessage(text)) {
            NotificationParser.PaypalClass.UPCOMING -> MailKind.UPCOMING
            NotificationParser.PaypalClass.PERFORMED -> MailKind.PERFORMED
            NotificationParser.PaypalClass.PLAN_TOTAL_AMBIGUOUS ->
                MailKind.PLAN_TOTAL_AMBIGUOUS
            NotificationParser.PaypalClass.OTHER -> MailKind.OTHER
        }
    }

    // ---------- Evidence extraction ----------

    /**
     * Amount+currency pair extraction under the MON-01 discipline:
     * the SAME token-boundary rule as the notification pipeline — a
     * token never starts inside another number nor ends before one,
     * so "1234,56" or "1’234,56" are validated WHOLE and never
     * reinterpreted as a shorter suffix amount ("234,56"). Every token
     * is parsed exactly by [MoneyParser] (no Double arithmetic); a
     * malformed or ambiguous currency-adjacent token invalidates the
     * whole extraction — the amount is unknown, never guessed.
     */
    private val TOKEN =
        """(?<![\d.,'’\t])\d(?:[\d., '’\t\u00A0\u202F\u2009]*\d)?(?![\d'’])"""

    private val CURR =
        """€|\bEUR\b|\beuros?\b|\$|\bUSD\b|£|\bGBP\b"""

    private val amountRegex = Regex(
        """($CURR)\s*($TOKEN)|($TOKEN)\s*($CURR)""",
        RegexOption.IGNORE_CASE
    )

    internal data class AmountHit(val cents: Long, val currency: String, val index: Int)

    internal fun amountsIn(text: String): List<AmountHit> {
        val hits = mutableListOf<AmountHit>()
        for (m in amountRegex.findAll(text)) {
            val token: String
            val curr: String
            if (m.groupValues[1].isNotEmpty()) {
                curr = m.groupValues[1]; token = m.groupValues[2]
            } else {
                token = m.groupValues[3]; curr = m.groupValues[4]
            }
            // MON-01 informational context: balances and parenthesised
            // equivalents never compete nor invalidate (same line
            // heuristic as the notification pipeline).
            val lineStart = text.lastIndexOf('\n', m.range.first - 1) + 1
            val ctx = text.substring(lineStart, m.range.first)
            val informational =
                ctx.lastIndexOf('(') > ctx.lastIndexOf(')') ||
                    NotificationParser.balanceContextRegex.containsMatchIn(ctx)
            if (informational) continue
            val currency = normalizeCurrency(curr, "")
                ?: return emptyList()
            val style = if (currency == "EUR") {
                com.spentia.app.data.money.MoneyParser.AmountStyle.EUROPEAN
            } else {
                com.spentia.app.data.money.MoneyParser.AmountStyle.US
            }
            when (val r = com.spentia.app.data.money.MoneyParser.parse(token, style)) {
                is com.spentia.app.data.money.MoneyParser.Result.Valid ->
                    if (r.cents > 0) {
                        hits += AmountHit(r.cents, currency, m.range.first)
                    }
                // An ambiguous/invalid/oversized token anywhere means
                // the real amount could not be read safely — NO hit
                // may stand in for it (MON-01: a valid secondary never
                // substitutes the unreadable primary).
                else -> return emptyList()
            }
        }
        return hits
    }

    private fun normalizeCurrency(sym1: String, sym2: String): String? {
        val raw = (sym1.ifEmpty { sym2 }).trim().lowercase()
        return when {
            raw.startsWith("€") || raw.startsWith("eur") ||
                raw.startsWith("euro") -> "EUR"
            raw.startsWith("$") || raw.startsWith("usd") -> "USD"
            raw.startsWith("£") || raw.startsWith("gbp") -> "GBP"
            else -> null
        }
    }

    /**
     * Exact whole-token parse through MON-01's [MoneyParser] —
     * "1.234,56" / "1,234.56" / "38,63" / "38.63" → cents; malformed,
     * partial or structurally ambiguous tokens yield null, never a
     * shorter reinterpretation.
     */
    internal fun parseAmountToCents(num: String): Long? =
        when (val r = com.spentia.app.data.money.MoneyParser.parse(
            num, com.spentia.app.data.money.MoneyParser.AmountStyle.UNSPECIFIED
        )) {
            is com.spentia.app.data.money.MoneyParser.Result.Valid -> r.cents
            else -> null
        }

    /** Merchant of a payment: "un pago de <importe> <moneda> a|en
     *  <comercio>" — same recognition as the notification pipeline,
     *  plus the object of "correspondiente a tu plan ... en <comercio>". */
    private val merchantRegexes = listOf(
        Regex(
            """(?:un pago de|pago de)\s+[\d.,]+\s*(?:€|EUR|euros?|\$|USD|£|GBP)?\s+""" +
                """(?:a|en)\s+([^\n.,;]{2,60})""",
            RegexOption.IGNORE_CASE
        ),
        Regex(
            """(?:compra en|purchase (?:at|from)|paid)\s+([^\n.,;]{2,60})""",
            RegexOption.IGNORE_CASE
        )
    )

    /** Explicit references: labeled ids first, then bare long mixed
     *  alphanumeric tokens (PayPal-style "8AB12345CD678901E"). */
    private val labeledRefRegex = Regex(
        """(?:id de transacci[oó]n|referencia|reference|transaction id|""" +
            """n[úu]mero de transacci[oó]n)\s*[:#]?\s*([A-Za-z0-9][A-Za-z0-9-]{5,})""",
        RegexOption.IGNORE_CASE
    )

    private val bareRefRegex = Regex(
        """\b(?=[A-Za-z0-9]*[A-Za-z])(?=[A-Za-z0-9]*\d)[A-Z0-9]{9,}\b"""
    )

    internal fun referencesIn(text: String): List<String> {
        val labeled = labeledRefRegex.findAll(text)
            .map { it.groupValues[1] }.toList()
        val bare = bareRefRegex.findAll(text)
            .map { it.value }.filter { it !in labeled }.toList()
        return (labeled + bare).distinct()
    }

    /** "2 de 3" / "cuota 2/3" / "installment 2 of 3". */
    private val installmentNoRegexes = listOf(
        Regex("""(?:cuota|pago|plazo)\s*(\d+)\s*(?:de|/)\s*(\d+)""", RegexOption.IGNORE_CASE),
        Regex("""(?:installment|payment)\s*(\d+)\s*of\s*(\d+)""", RegexOption.IGNORE_CASE),
        Regex("""(\d+)\s*de\s*(\d+)\s*(?:cuotas|plazos)""", RegexOption.IGNORE_CASE)
    )

    /** Plan breakdown lines: "Cuota 1: 38,63 € — 15/02/2027" and
     *  looser shapes. Conservative: a line is only a row when it
     *  carries number AND amount. */
    private val scheduleRowRegex = Regex(
        """(?:cuota|plazo|pago|installment|payment)\s*(\d+)\s*[:.)-]?\s*""" +
            """($TOKEN)\s*(?:€|EUR|euros?|\$|USD|£|GBP)?""" +
            """(?:\s*(?:el|on|vence|due)?\s*(\d{1,2}[/-]\d{1,2}[/-]\d{2,4}))?""",
        RegexOption.IGNORE_CASE
    )

    private val installmentsCountRegex = Regex(
        """(?:en|in)\s*(\d+)\s*(?:cuotas|plazos|installments)""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Full parse of a candidate mail body. Never throws; unknown or
     * contradictory content yields null fields — never invented data.
     */
    fun parse(text: String, internalDate: Long? = null): MailSnapshot {
        val kind = classify(text)
        val hits = amountsIn(text)
        val movementClass = when (val mc = com.spentia.app.data.parser
            .NotificationParser.detectMovementClass(text)
        ) {
            com.spentia.app.data.parser.NotificationParser
                .MovementClass.PendingRefund -> PENDING_REFUND
            is com.spentia.app.data.parser.NotificationParser
                .MovementClass.Classified -> mc.type
        }
        val merchant = merchantRegexes.firstNotNullOfOrNull {
            it.find(text)?.groupValues?.get(1)?.trim()?.take(60)
        }
        val references = referencesIn(text)
        val instPair = installmentNoRegexes.firstNotNullOfOrNull {
            it.find(text)?.let { m ->
                m.groupValues[1].toIntOrNull()?.let { a ->
                    m.groupValues[2].toIntOrNull()?.let { b -> a to b }
                }
            }
        }
        val schedule = scheduleRowRegex.findAll(text).mapNotNull { m ->
            val n = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val cents = parseAmountToCents(m.groupValues[2])
            val date = m.groupValues[3].takeIf { it.isNotBlank() }
                ?.let { normalizeDate(it) }
            InstallmentRow(n, cents, date)
        }.toList().distinctBy { it.number }.sortedBy { it.number }

        return when (kind) {
            MailKind.PERFORMED, MailKind.UPCOMING -> {
                // The payment amount is the one nearest the payment
                // vocabulary — the first amount hit of the mail is a
                // reasonable deterministic choice for recognized
                // single-payment formats; several DIFFERENT amounts
                // make attribution unreliable → null (never guessed).
                val distinct = hits.map { it.cents to it.currency }.distinct()
                val single = distinct.singleOrNull()
                MailSnapshot(
                    kind = kind,
                    amountCents = single?.first,
                    currency = single?.second,
                    merchant = merchant,
                    references = references,
                    installmentNo = instPair?.first,
                    installmentTotal = instPair?.second,
                    internalDate = internalDate,
                    movementClass = movementClass
                )
            }
            MailKind.PLAN_TOTAL_AMBIGUOUS -> {
                // Plan breakdown: total = the largest amount when it is
                // consistent with the schedule sum; count from "en N
                // cuotas" or the schedule size. A total inconsistent
                // with its own schedule is unreliable → null.
                val count = installmentsCountRegex.find(text)
                    ?.groupValues?.get(1)?.toIntOrNull()
                    ?: schedule.size.takeIf { it >= 2 }
                val scheduleSum = schedule.mapNotNull { it.cents }
                    .takeIf { it.size == schedule.size && it.isNotEmpty() }
                    ?.sum()
                val distinct = hits.map { it.cents to it.currency }.distinct()
                val currency = distinct.map { it.second }.distinct().singleOrNull()
                val totalCandidate = distinct.map { it.first }.maxOrNull()
                val total = when {
                    totalCandidate == null -> null
                    scheduleSum != null && scheduleSum == totalCandidate ->
                        totalCandidate
                    schedule.size < 2 -> totalCandidate
                    // Schedule present but inconsistent with every
                    // total → unreliable breakdown, nothing invented.
                    else -> null
                }
                val perInstallment = if (count != null && count > 0 &&
                    schedule.size >= 2
                ) {
                    val amounts = schedule.mapNotNull { it.cents }.distinct()
                    amounts.singleOrNull()
                } else null
                MailSnapshot(
                    kind = kind,
                    amountCents = null,
                    currency = currency,
                    merchant = merchant,
                    references = references,
                    totalCents = total,
                    installmentsNo = count,
                    installmentCents = perInstallment,
                    schedule = schedule,
                    internalDate = internalDate,
                    movementClass = movementClass
                )
            }
            else -> MailSnapshot(
                kind = kind,
                merchant = merchant,
                references = references,
                internalDate = internalDate,
                movementClass = movementClass
            )
        }
    }

    /** dd/mm/yyyy or dd-mm-yyyy → ISO; 2-digit years map to 20xx.
     *  Invalid dates never normalize. */
    internal fun normalizeDate(raw: String): String? {
        val m = Regex("""(\d{1,2})[/-](\d{1,2})[/-](\d{2,4})""").find(raw)
            ?: return null
        val d = m.groupValues[1].toIntOrNull() ?: return null
        val mo = m.groupValues[2].toIntOrNull() ?: return null
        var y = m.groupValues[3].toIntOrNull() ?: return null
        if (y < 100) y += 2000
        if (d !in 1..31 || mo !in 1..12) return null
        return "%04d-%02d-%02d".format(y, mo, d)
    }
}
