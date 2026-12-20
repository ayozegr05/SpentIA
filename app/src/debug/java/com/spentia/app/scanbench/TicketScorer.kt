package com.spentia.app.scanbench

import com.spentia.app.tickets.FieldStatus
import com.spentia.app.tickets.ParsedTicket
import com.spentia.app.tickets.TicketParser
import com.spentia.app.tickets.TicketField

import java.time.LocalDate

object TicketScorer {

    /** Financially critical fields, reported first in the totals. */
    val CRITICAL_FIELDS = listOf("totalCents", "currency", "direction")

    private val LEGAL_SUFFIXES = Regex(
        """\b(s\.?\s?a\.?|s\.?\s?l\.?|inc\.?|ltd\.?|gmbh|s\.?\s?l\.?\s?u\.?)\b\.?"""
    )
    private val DATE_FULL = Regex("""\b(\d{1,2})[/.-](\d{1,2})[/.-](\d{2,4})\b""")
    private val DATE_ISO = Regex("""\b(20\d{2})[/.-](\d{1,2})[/.-](\d{1,2})\b""")

    fun normalizeMerchant(s: String): String =
        TicketParser.stripAccents(s.lowercase())
            .replace(LEGAL_SUFFIXES, "")
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun normalizeDate(s: String, today: LocalDate = LocalDate.now()): String? {
        DATE_ISO.find(s)?.let {
            return "%04d-%02d-%02d".format(
                it.groupValues[1].toInt(),
                it.groupValues[2].toInt(),
                it.groupValues[3].toInt()
            )
        }
        DATE_FULL.find(s)?.let {
            var y = it.groupValues[3].toInt()
            if (y <= 99) y = if (y <= today.year % 100) 2000 + y else 1900 + y
            return "%04d-%02d-%02d".format(
                y, it.groupValues[2].toInt(), it.groupValues[1].toInt()
            )
        }
        return null
    }

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(
                    prev[j] + 1,
                    cur[j - 1] + 1,
                    prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                )
            }
            prev = cur
        }
        return prev[b.length]
    }

    private fun verdict(
        field: String,
        expectedPresent: Boolean,
        actual: TicketField<*>,
        onCompare: () -> FieldResult
    ): FieldResult {
        if (!expectedPresent) {
            return when {
                actual.isUnknown ->
                    FieldResult(field, FieldOutcome.CORRECT_UNKNOWN, "-")
                actual.inferred ->
                    FieldResult(
                        field, FieldOutcome.INFERRED,
                        "${actual.value} (inferred, no ground truth)",
                        inferred = true
                    )
                else ->
                    FieldResult(field, FieldOutcome.UNSUPPORTED, "${actual.value}")
            }
        }
        if (actual.isUnknown || actual.value == null) {
            return FieldResult(field, FieldOutcome.MISS, "expected value")
        }
        return onCompare()
    }

    private fun scoreString(
        field: String, expected: String?, actual: TicketField<String>,
        normalize: (String) -> String = { it.trim().lowercase() }
    ): FieldResult = verdict(field, expected != null, actual) {
        val e = normalize(expected!!)
        val a = normalize(actual.value!!)
        val suffix = if (actual.inferred) " (inferred)" else ""
        when {
            e == a -> FieldResult(
                field, FieldOutcome.HIT, actual.value + suffix,
                inferred = actual.inferred
            )
            field == "merchant" && levenshtein(e, a) <= 2 ->
                FieldResult(
                    field, FieldOutcome.APPROX,
                    "'${actual.value}' vs '$expected'",
                    inferred = actual.inferred
                )
            else -> FieldResult(
                field, FieldOutcome.WRONG_VALUE,
                "'${actual.value}' vs '$expected'",
                inferred = actual.inferred
            )
        }
    }

    private fun <T> scoreExact(
        field: String, expected: T?, actual: TicketField<T>
    ): FieldResult = verdict(field, expected != null, actual) {
        if (expected == actual.value) {
            FieldResult(
                field, FieldOutcome.HIT,
                "${actual.value}" + if (actual.inferred) " (inferred)" else "",
                inferred = actual.inferred
            )
        } else {
            FieldResult(
                field, FieldOutcome.WRONG_VALUE,
                "${actual.value} vs $expected",
                inferred = actual.inferred
            )
        }
    }

    fun scoreCase(c: BenchCase, p: ParsedTicket): CaseResult {
        val e = c.expected
        return CaseResult(
            c.name,
            fields = listOf(
                scoreExact("totalCents", e.totalCents, p.totalCents),
                scoreString("currency", e.currency, p.currency) {
                    it.uppercase().trim()
                },
                scoreString("direction", e.direction, p.direction) {
                    it.trim().uppercase()
                },
                scoreString("merchant", e.merchant, p.merchant, ::normalizeMerchant),
                scoreString("date", e.date, p.date) {
                    normalizeDate(it) ?: it
                },
                scoreString("time", e.time, p.time) { it.trim() },
                scoreString("category", e.category, p.category) {
                    it.trim().lowercase()
                },
                scoreString("payMethod", e.payMethod, p.payMethod) {
                    it.trim().lowercase()
                },
                scoreExact("installment", e.installment, p.installment)
            )
        )
    }

    /** Only COMPLETED cases contribute field verdicts to the stats. */
    fun scoreAll(results: List<CaseResult>): Map<String, BenchStats> {
        val stats = linkedMapOf<String, BenchStats>()
        for (r in results) {
            if (r.status != CaseStatus.COMPLETED) continue
            for (f in r.fields) {
                stats[f.field] = (stats[f.field] ?: BenchStats()).add(f)
            }
        }
        // Financially critical fields first.
        return stats.toList()
            .sortedBy { (name, _) ->
                CRITICAL_FIELDS.indexOf(name)
                    .let { if (it < 0) Int.MAX_VALUE else it }
            }
            .toMap(linkedMapOf())
    }

    fun unprocessed(caseName: String, status: CaseStatus, detail: String) =
        CaseResult(caseName, status, detail)

    fun formatField(f: TicketField<*>): String = when (f.status) {
        FieldStatus.UNKNOWN -> "desconocido"
        FieldStatus.INFERRED -> "${f.value} (inferido)"
        FieldStatus.VALUE -> "${f.value}"
    }
}
