package com.spentia.app.data.money

/**
 * Exact monetary parsing to integer cents. No Double arithmetic.
 *
 * A raw token is digits plus `.`, `,` and space separators (regular space,
 * NBSP U+00A0, narrow NBSP U+202F). The full token is always validated —
 * a malformed or over-limit token is rejected, never reinterpreted as a
 * shorter suffix amount.
 *
 * A single separator followed by exactly three digits is context dependent:
 * `1.234` reads as thousands in [AmountStyle.EUROPEAN] but is ambiguous in
 * [AmountStyle.US]; `1,234` is the mirror image. [AmountStyle.UNSPECIFIED]
 * (manual input) rejects both unless the structure is unambiguous.
 */
object MoneyParser {

    enum class AmountStyle { EUROPEAN, US, UNSPECIFIED }

    /** Result of parsing a monetary token. */
    sealed interface Result {
        /** Valid amount in integer cents (always non-negative). */
        data class Valid(val cents: Long) : Result

        /** Blank or absent input — legitimate for optional fields. */
        data object Empty : Result

        /** Malformed token: bad grouping, bad precision, stray characters. */
        data object Invalid : Result

        /** Structurally plausible under two conventions; needs clarification. */
        data object Ambiguous : Result

        /** Syntactically valid but exceeds the configured unit limit. */
        data object OutOfRange : Result
    }

    /** Capture limit applied to detected and newly entered transactions. */
    const val MAX_TRANSACTION_UNITS = 1_000_000L

    /** Exact representable bound for budgets/filters (no imposed policy cap). */
    private const val MAX_REPRESENTABLE_UNITS = Long.MAX_VALUE / 100 - 1

    /** Parse a user-typed transaction amount. Positive-or-zero, cap applied. */
    fun parseTransactionAmount(raw: String): Result =
        parse(raw, AmountStyle.UNSPECIFIED, MAX_TRANSACTION_UNITS)

    /** Parse a user-typed budget or filter bound. No policy cap. */
    fun parseLimitAmount(raw: String): Result =
        parse(raw, AmountStyle.UNSPECIFIED, MAX_REPRESENTABLE_UNITS)

    /**
     * Parse a monetary token detected in text. [style] resolves the
     * single-separator three-digit ambiguity in favour of the detected
     * currency's convention.
     */
    fun parse(
        raw: String,
        style: AmountStyle = AmountStyle.UNSPECIFIED,
        maxUnits: Long = MAX_TRANSACTION_UNITS
    ): Result {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return Result.Empty
        // Normalize all accepted space separators to a plain space:
        // NBSP (00A0), narrow NBSP (202F), thin space (2009), tab.
        val s = trimmed
            .replace(' ', ' ')
            .replace(' ', ' ')
            .replace(' ', ' ')
            .replace('	', ' ')
        if (!s.all { it.isDigit() || it == ',' || it == '.' || it == ' ' }) {
            return Result.Invalid
        }
        // Space-separated thousands groups: first 1-3 digits, middle groups
        // exactly 3; the last group starts with a 3-digit run (decimal tail
        // may follow and is validated by the separator logic below).
        val spaceGroups = s.split(' ')
        if (spaceGroups.any { it.isEmpty() }) return Result.Invalid
        spaceGroups.forEachIndexed { i, g ->
            when {
                i == 0 && spaceGroups.size > 1 ->
                    if (!g.all { it.isDigit() } || g.length > 3) return Result.Invalid
                i == spaceGroups.lastIndex && spaceGroups.size > 1 ->
                    if (g.takeWhile { it.isDigit() }.length != 3) return Result.Invalid
                i > 0 ->
                    if (!g.all { it.isDigit() } || g.length != 3) return Result.Invalid
            }
        }
        val joined = spaceGroups.joinToString("")
        if (joined.isEmpty() || !joined.first().isDigit()) return Result.Invalid

        val commas = joined.withIndex().filter { it.value == ',' }.map { it.index }
        val dots = joined.withIndex().filter { it.value == '.' }.map { it.index }

        val intDigits: String
        val decDigits: String
        when {
            commas.isNotEmpty() && dots.isNotEmpty() -> {
                // Rightmost separator is decimal; the int part may only
                // contain the other separator in valid 3-digit groups.
                val decPos = maxOf(commas.last(), dots.last())
                val tail = joined.substring(decPos + 1)
                if (tail.isEmpty() || tail.length > 2 || !tail.all { it.isDigit() }) {
                    return Result.Invalid
                }
                val intPart = joined.substring(0, decPos)
                val groupSep = if (joined[decPos] == ',') '.' else ','
                if (intPart.any { it == ',' || it == '.' } &&
                    intPart.any { it == joined[decPos] }) {
                    return Result.Invalid
                }
                if (!validGrouping(intPart, groupSep)) return Result.Invalid
                intDigits = intPart.filter { it.isDigit() }
                decDigits = tail
            }
            commas.size > 1 || dots.size > 1 -> {
                val sep = if (commas.size > 1) ',' else '.'
                if (joined.count { it == ',' || it == '.' } != (if (sep == ',') commas.size else dots.size)) {
                    return Result.Invalid
                }
                if (!validGrouping(joined, sep)) return Result.Invalid
                intDigits = joined.filter { it.isDigit() }
                decDigits = ""
            }
            commas.size == 1 || dots.size == 1 -> {
                val pos = if (commas.size == 1) commas[0] else dots[0]
                val sep = joined[pos]
                val intPart = joined.substring(0, pos)
                val tail = joined.substring(pos + 1)
                if (tail.isEmpty() || !tail.all { it.isDigit() }) return Result.Invalid
                if (intPart.isEmpty() || !intPart.all { it.isDigit() }) return Result.Invalid
                if (intPart.length > 1 && intPart[0] == '0') return Result.Invalid
                when (tail.length) {
                    1, 2 -> {
                        intDigits = intPart
                        decDigits = tail
                    }
                    3 -> {
                        // `X<sep>YYY`: thousands under the style where `sep`
                        // groups, ambiguous where it is the decimal mark.
                        if (intPart == "0") return Result.Invalid
                        if (intPart.length > 3) return Result.Invalid
                        val sepIsGrouping = when (style) {
                            AmountStyle.EUROPEAN -> sep == '.'
                            AmountStyle.US -> sep == ','
                            AmountStyle.UNSPECIFIED -> return Result.Ambiguous
                        }
                        if (!sepIsGrouping) return Result.Ambiguous
                        intDigits = intPart + tail
                        decDigits = ""
                    }
                    else -> return Result.Invalid
                }
            }
            else -> {
                if (!joined.all { it.isDigit() }) return Result.Invalid
                if (joined.length > 1 && joined[0] == '0') return Result.Invalid
                intDigits = joined
                decDigits = ""
            }
        }

        val units = intDigits.toLongOrNull() ?: return Result.OutOfRange
        if (units > (Long.MAX_VALUE - 99) / 100) return Result.OutOfRange
        val dec = if (decDigits.isEmpty()) 0L else decDigits.padEnd(2, '0').toLong()
        // El límite se aplica al importe completo en céntimos:
        // 1.000.000,00 válido; 1.000.000,01 -> OutOfRange.
        val cents = units * 100 + dec
        if (cents > maxUnits * 100) return Result.OutOfRange
        return Result.Valid(cents)
    }

    /** Every separator in [s] must be [sep] between 3-digit groups. */
    private fun validGrouping(s: String, sep: Char): Boolean {
        if (s.isEmpty() || !s.first().isDigit()) return false
        val head = s.substringBefore(sep)
        if (head.isEmpty() || head.length > 3 || !head.all { it.isDigit() }) return false
        if (!s.contains(sep)) return s.all { it.isDigit() }
        val rest = s.substringAfter(sep)
        var remainder = rest
        while (true) {
            val group = remainder.substringBefore(sep)
            if (group.length != 3 || !group.all { it.isDigit() }) return false
            if (!remainder.contains(sep)) return true
            remainder = remainder.substringAfter(sep)
        }
    }
}
