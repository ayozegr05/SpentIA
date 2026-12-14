package com.spentia.app.scanbench

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Normalizes the Gemini Nano JSON answer to the common ParsedTicket so the
 * same TicketScorer can evaluate both routes (OCR+parser and Nano).
 * Pure JVM + Gson: unit-testable without Android.
 */
object NanoTicketMapper {

    sealed interface Result {
        data class Parsed(val ticket: ParsedTicket, val raw: String) : Result
        data class Invalid(val raw: String, val reason: String) : Result
    }

    fun toParsedTicket(raw: String): Result {
        if (raw.isBlank()) return Result.Invalid(raw, "empty response")
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) {
            return Result.Invalid(raw, "no JSON object found")
        }
        val obj = try {
            JsonParser.parseString(raw.substring(start, end + 1)).asJsonObject
        } catch (e: Exception) {
            return Result.Invalid(raw, "unparseable JSON: ${e.message}")
        }
        return Result.Parsed(fromJson(obj), raw)
    }

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }

    private fun fromJson(o: JsonObject): ParsedTicket {
        val total = o.get("total")?.takeIf { !it.isJsonNull }
            ?.let { runCatching { it.asDouble }.getOrNull() }
            ?.let { Math.round(it * 100) }
        return ParsedTicket(
            merchant = o.str("merchant")?.let { BenchField.of(it) }
                ?: BenchField.unknown(),
            totalCents = total?.let { BenchField.of(it) } ?: BenchField.unknown(),
            currency = o.str("currency")?.let { BenchField.of(it.uppercase()) }
                ?: BenchField.unknown(),
            date = o.str("date")?.let { BenchField.of(it) } ?: BenchField.unknown(),
            time = o.str("time")?.let { BenchField.of(it) } ?: BenchField.unknown(),
            category = o.str("category")?.let { BenchField.of(it) }
                ?: BenchField.unknown(),
            payMethod = o.str("payMethod")?.let { BenchField.of(it.lowercase()) }
                ?: BenchField.unknown(),
            direction = o.str("direction")?.let { BenchField.of(it.uppercase()) }
                ?: BenchField.unknown(),
            installment = o.get("installment")?.takeIf { !it.isJsonNull }
                ?.let { runCatching { it.asBoolean }.getOrNull() }
                ?.let { BenchField.of(it) } ?: BenchField.unknown()
        )
    }
}
