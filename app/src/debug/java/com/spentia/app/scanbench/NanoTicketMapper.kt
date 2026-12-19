package com.spentia.app.scanbench

import com.spentia.app.tickets.ParsedTicket
import com.spentia.app.tickets.TicketField

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Normalizes the Gemini Nano JSON answer to the common ParsedTicket so the
 * same TicketScorer can evaluate both routes (OCR+parser and Nano).
 * Pure JVM + Gson: unit-testable without Android.
 *
 * Contract: the model must answer with a single JSON object containing ALL
 * nine requested keys. A key may carry JSON null (field unknown) or a value
 * of the declared type:
 *   merchant/category/payMethod : string|null
 *   total                       : number (currency units)|null
 *   currency                    : "EUR"|"USD"|"GBP"|null
 *   date                        : "YYYY-MM-DD"|null
 *   time                        : "HH:MM"|null
 *   direction                   : "INCOME"|"EXPENSE"|null
 *   installment                 : boolean|null
 *
 * A missing key, a wrong type, an out-of-enum value or a malformed format
 * makes the whole response Invalid — wrong shapes are never silently
 * converted into "unknown" fields. No exception escapes the mapper.
 */
object NanoTicketMapper {

    sealed interface Result {
        data class Parsed(val ticket: ParsedTicket, val raw: String) : Result
        data class Invalid(val raw: String, val reason: String) : Result
    }

    private val REQUIRED_KEYS = listOf(
        "merchant", "total", "currency", "date", "time",
        "category", "payMethod", "direction", "installment"
    )
    private val STRING_KEYS = listOf("merchant", "category", "payMethod")
    private val CURRENCIES = setOf("EUR", "USD", "GBP")
    private val DIRECTIONS = setOf("INCOME", "EXPENSE")
    private val DATE_FMT = Regex("""\d{4}-\d{2}-\d{2}""")
    private val TIME_FMT = Regex("""([01]?\d|2[0-3]):[0-5]\d""")

    fun toParsedTicket(raw: String): Result {
        try {
            if (raw.isBlank()) return Result.Invalid(raw, "empty response")
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            if (start < 0 || end <= start) {
                return Result.Invalid(raw, "no JSON object found")
            }
            val element = try {
                JsonParser.parseString(raw.substring(start, end + 1))
            } catch (e: Exception) {
                return Result.Invalid(raw, "unparseable JSON: ${e.message}")
            }
            if (!element.isJsonObject) {
                return Result.Invalid(raw, "root is not a JSON object")
            }
            return validate(element.asJsonObject, raw)
        } catch (e: Exception) {
            return Result.Invalid(raw.take(200), "mapper error: ${e.message}")
        }
    }

    private fun validate(o: JsonObject, raw: String): Result {
        for (key in REQUIRED_KEYS) {
            if (!o.has(key)) return Result.Invalid(raw, "missing key: $key")
        }
        fun invalid(key: String, why: String) =
            Result.Invalid(raw, "field $key: $why")
        fun checkString(key: String): Result? {
            val v = o.get(key)
            if (v.isJsonNull) return null
            if (!v.isJsonPrimitive || !v.asJsonPrimitive.isString) {
                return invalid(key, "expected string|null")
            }
            return null
        }
        for (key in STRING_KEYS) checkString(key)?.let { return it }

        run {
            val v = o.get("total")
            if (!v.isJsonNull &&
                (!v.isJsonPrimitive || !v.asJsonPrimitive.isNumber)
            ) return invalid("total", "expected number|null")
        }
        run {
            val v = o.get("installment")
            if (!v.isJsonNull &&
                (!v.isJsonPrimitive || !v.asJsonPrimitive.isBoolean)
            ) return invalid("installment", "expected boolean|null")
        }
        run {
            val v = o.get("currency")
            if (!v.isJsonNull) {
                val s = v.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString ?: return invalid("currency", "expected string|null")
                if (s.uppercase() !in CURRENCIES) {
                    return invalid("currency", "not in $CURRENCIES")
                }
            }
        }
        run {
            val v = o.get("direction")
            if (!v.isJsonNull) {
                val s = v.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString ?: return invalid("direction", "expected string|null")
                if (s.uppercase() !in DIRECTIONS) {
                    return invalid("direction", "not in $DIRECTIONS")
                }
            }
        }
        run {
            val v = o.get("date")
            if (!v.isJsonNull) {
                val s = v.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString ?: return invalid("date", "expected string|null")
                if (!s.matches(DATE_FMT)) {
                    return invalid("date", "expected YYYY-MM-DD")
                }
            }
        }
        run {
            val v = o.get("time")
            if (!v.isJsonNull) {
                val s = v.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString ?: return invalid("time", "expected string|null")
                if (!s.matches(TIME_FMT)) {
                    return invalid("time", "expected HH:MM")
                }
            }
        }
        return Result.Parsed(fromJson(o), raw)
    }

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }

    private fun fromJson(o: JsonObject): ParsedTicket {
        val total = o.get("total")?.takeIf { !it.isJsonNull }
            ?.let { Math.round(it.asDouble * 100) }
        return ParsedTicket(
            merchant = o.str("merchant")?.let { TicketField.of(it) }
                ?: TicketField.unknown(),
            totalCents = total?.let { TicketField.of(it) } ?: TicketField.unknown(),
            currency = o.str("currency")?.let { TicketField.of(it.uppercase()) }
                ?: TicketField.unknown(),
            date = o.str("date")?.let { TicketField.of(it) } ?: TicketField.unknown(),
            time = o.str("time")?.let { TicketField.of(it) } ?: TicketField.unknown(),
            category = o.str("category")?.let { TicketField.of(it) }
                ?: TicketField.unknown(),
            payMethod = o.str("payMethod")?.let { TicketField.of(it.lowercase()) }
                ?: TicketField.unknown(),
            direction = o.str("direction")?.let { TicketField.of(it.uppercase()) }
                ?: TicketField.unknown(),
            installment = o.get("installment")?.takeIf { !it.isJsonNull }
                ?.asBoolean
                ?.let { TicketField.of(it) } ?: TicketField.unknown()
        )
    }
}
