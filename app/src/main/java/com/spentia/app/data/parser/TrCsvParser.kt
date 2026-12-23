package com.spentia.app.data.parser

import com.spentia.app.data.money.MoneyParser

import java.io.InputStream
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * Deterministic parser for the Trade Republic account-activity CSV
 * export (CSV-01). Pure Kotlin/JVM — no Android types, no I/O beyond
 * a bounded stream read — so every path is unit-testable.
 *
 * Format contract (observed in the owner export): one header row,
 * comma-separated, every field quoted, UTF-8, dot decimals, six
 * fraction digits on `amount`, ISO-8601 `date` + `datetime` UTC and a
 * UUID `transaction_id` unique per row. Unknown columns are tolerated
 * and REPORTED; rows missing required fields — `transaction_id`
 * included, since source identity depends on it — or carrying
 * non-representable amounts are rejected individually and reported;
 * a second row reusing an id already seen in the same file is
 * rejected too. The batch keeps going instead of failing the whole
 * file — except when a REQUIRED COLUMN is absent entirely, which
 * invalidates the file (idempotent reimport could not be honoured).
 *
 * `amount`/`currency` is the amount actually posted to the account
 * (EUR in the observed file); `original_amount`/`original_currency`
 * keep the merchant-currency context. `fee`/`tax` are informational
 * only — they are never added to or subtracted from `amount`
 * (TR already reports the posted total).
 */
object TrCsvParser {

    /** Cap applied before decoding — a monthly TR export is KBs. */
    const val MAX_FILE_BYTES = 8L * 1024 * 1024

    private const val MAX_ROWS = 50_000

    /** Columns the importer understands. Anything else is unknown. */
    private val KNOWN_COLUMNS = setOf(
        "datetime", "date", "account_type", "category", "type",
        "asset_class", "name", "symbol", "shares", "price",
        "amount", "fee", "tax", "currency",
        "original_amount", "original_currency", "fx_rate",
        "description", "transaction_id",
        "counterparty_name", "counterparty_iban",
        "payment_reference", "mcc_code"
    )

    /** A parsed data row; [amountCents] keeps the file's sign. */
    data class Row(
        val lineNo: Int,
        val timestampMs: Long,
        /** Movement day as reported (`date`), ISO — becomes fxDate. */
        val date: String,
        val type: String,
        val name: String?,
        val amountCents: Long,
        val currency: String,
        val originalAmountCents: Long?,
        val originalCurrency: String?,
        val feeCents: Long?,
        val taxCents: Long?,
        val description: String?,
        /** Source identity — always present: rows lacking it are
         *  rejected at parse time, so a selectable review row can
         *  never reach commit without an id. */
        val transactionId: String
    )

    /** A row that could not be interpreted; line is 1-based. */
    data class RejectedRow(val lineNo: Int, val reason: String)

    data class Batch(
        val rows: List<Row>,
        val rejected: List<RejectedRow>,
        /** Header names not in [KNOWN_COLUMNS] — reported, never fatal. */
        val unknownColumns: List<String>,
        val minDate: String?,
        val maxDate: String?
    )

    sealed interface Outcome {
        data class Ok(val batch: Batch) : Outcome
        data class Invalid(val reason: String) : Outcome
    }

    /** Read at most [maxBytes] from [input]; null stream or over-limit
     *  is reported — a CancellationException propagates. */
    fun readBounded(input: InputStream?, maxBytes: Long = MAX_FILE_BYTES): ByteArray? {
        input ?: return null
        input.use {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    /**
     * Decode the file: UTF-8 BOM stripped; strict UTF-8 first (a
     * malformed sequence fails, never corrupts silently); Windows-1252
     * only as a labelled fallback for legacy exports.
     */
    internal fun decode(bytes: ByteArray): String? {
        val bom = if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) 3 else 0
        val utf8 = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching {
            utf8.decode(ByteBuffer.wrap(bytes, bom, bytes.size - bom)).toString()
        }.getOrElse {
            String(bytes, bom, bytes.size - bom, charset("windows-1252"))
        }
    }

    /** Delimiter sniffing on the header line (quotes honoured). */
    private fun sniffDelimiter(header: String): Char {
        val counts = charArrayOf(',', ';', '\t').map { d ->
            var n = 0
            var inQ = false
            for (c in header) {
                if (c == '"') inQ = !inQ else if (!inQ && c == d) n++
            }
            n
        }
        return listOf(',', ';', '\t').zip(counts).maxBy { it.second }.first
    }

    /**
     * RFC-4180 tokenizer: quoted fields may contain the delimiter,
     * escaped quotes ("") and newlines. Returns the physical line
     * number where each record STARTED so diagnostics stay mappable.
     */
    private fun tokenize(text: String, delim: Char): List<Pair<Int, List<String>>>? {
        val records = mutableListOf<Pair<Int, List<String>>>()
        var fields = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var fieldQuoted = false
        var line = 1
        var recordLine = 1
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                inQuotes -> when {
                    c == '"' && i + 1 < text.length && text[i + 1] == '"' -> {
                        sb.append('"'); i++
                    }
                    c == '"' -> inQuotes = false
                    c == '\n' -> { sb.append(c); line++ }
                    else -> sb.append(c)
                }
                c == '"' && sb.isEmpty() && !fieldQuoted -> {
                    inQuotes = true; fieldQuoted = true
                }
                c == delim -> { fields += sb.toString(); sb.clear(); fieldQuoted = false }
                c == '\r' -> {
                    // CR or CRLF — treat as record terminator unless
                    // followed by more data on the same logical row.
                    if (i + 1 < text.length && text[i + 1] == '\n') i++
                    fields += sb.toString(); sb.clear(); fieldQuoted = false
                    records += recordLine to fields; fields = mutableListOf()
                    line++; recordLine = line
                }
                c == '\n' -> {
                    fields += sb.toString(); sb.clear(); fieldQuoted = false
                    records += recordLine to fields; fields = mutableListOf()
                    line++; recordLine = line
                }
                else -> sb.append(c)
            }
            i++
        }
        // Unterminated quote -> corrupt file, not a partial record.
        if (inQuotes) return null
        if (sb.isNotEmpty() || fields.isNotEmpty() || fieldQuoted) {
            fields += sb.toString()
            records += recordLine to fields
        }
        return records
    }

    /** Exact signed-decimal → cents. Rejects: junk, over-precision
     *  (e.g. 1.005), and amounts above the transaction cap. */
    internal fun signedCents(raw: String): Long? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val bd = runCatching { BigDecimal(s) }.getOrNull() ?: return null
        val cents = runCatching {
            bd.movePointRight(2).toBigIntegerExact().toLong()
        }.getOrNull() ?: return null
        val units = kotlin.math.abs(cents / 100.0)
        if (units > MoneyParser.MAX_TRANSACTION_UNITS) return null
        return cents
    }

    fun parse(text: String): Outcome {
        if (text.isBlank()) return Outcome.Invalid("archivo vacío")
        val delim = sniffDelimiter(text.lineSequence().firstOrNull { it.isNotBlank() } ?: "")
        val records = tokenize(text, delim)
            ?: return Outcome.Invalid("comillas sin cerrar: archivo corrupto")
        if (records.isEmpty()) return Outcome.Invalid("archivo vacío")

        val headers = records.first().second.map { it.trim() }
        val index = headers.mapIndexed { i, h -> h to i }.toMap()
        val required = listOf("date", "type", "amount", "currency", "transaction_id")
        val missing = required.filter { it !in index }
        if (missing.isNotEmpty()) {
            return Outcome.Invalid("columnas requeridas ausentes: ${missing.joinToString()}")
        }
        val unknown = headers.filter { it !in KNOWN_COLUMNS }

        fun cell(f: List<String>, col: String): String =
            index[col]?.let { f.getOrNull(it) }?.trim() ?: ""

        val rows = mutableListOf<Row>()
        val rejected = mutableListOf<RejectedRow>()
        val seenIds = mutableSetOf<String>()
        records.drop(1).forEach { (lineNo, fields) ->
            if (fields.size == 1 && fields[0].isBlank()) return@forEach
            when {
                fields.size < headers.size ->
                    rejected += RejectedRow(lineNo, "fila corta: ${fields.size} de ${headers.size} columnas")
                fields.size > headers.size ->
                    rejected += RejectedRow(lineNo, "fila larga: ${fields.size} de ${headers.size} columnas")
                rows.size >= MAX_ROWS ->
                    rejected += RejectedRow(lineNo, "límite de filas excedido")
                else -> {
                    val date = cell(fields, "date")
                    val type = cell(fields, "type").uppercase()
                    val amount = signedCents(cell(fields, "amount"))
                    val currency = cell(fields, "currency").uppercase()
                    val txId = cell(fields, "transaction_id")
                    val dateOk = runCatching { LocalDate.parse(date) }.isSuccess
                    when {
                        !dateOk ->
                            rejected += RejectedRow(lineNo, "fecha no ISO: '$date'")
                        type.isEmpty() ->
                            rejected += RejectedRow(lineNo, "tipo vacío")
                        amount == null ->
                            rejected += RejectedRow(
                                lineNo, "importe no representable: '${cell(fields, "amount")}'"
                            )
                        !currency.matches(Regex("[A-Z]{3}")) ->
                            rejected += RejectedRow(lineNo, "moneda inválida: '$currency'")
                        txId.isBlank() ->
                            rejected += RejectedRow(lineNo, "transaction_id ausente")
                        !seenIds.add(txId) ->
                            rejected += RejectedRow(
                                lineNo, "transaction_id duplicado en el archivo"
                            )
                        else -> {
                            val ts = timestampOf(
                                cell(fields, "datetime"), date
                            ) ?: run {
                                rejected += RejectedRow(
                                    lineNo, "datetime inválido: '${cell(fields, "datetime")}'"
                                )
                                return@forEach
                            }
                            val origCcy = cell(fields, "original_currency").uppercase()
                            val origAmt = signedCents(cell(fields, "original_amount"))
                            rows += Row(
                                lineNo = lineNo,
                                timestampMs = ts,
                                date = date,
                                type = type,
                                name = cell(fields, "name").ifBlank { null },
                                amountCents = amount,
                                currency = currency,
                                originalAmountCents =
                                    if (origCcy.isNotEmpty()) origAmt else null,
                                originalCurrency =
                                    origCcy.takeIf { it.matches(Regex("[A-Z]{3}")) }
                                        ?.takeIf { origAmt != null },
                                feeCents = signedCents(cell(fields, "fee")),
                                taxCents = signedCents(cell(fields, "tax")),
                                description = cell(fields, "description").ifBlank { null },
                                transactionId = txId
                            )
                        }
                    }
                }
            }
        }
        val dates = rows.map { it.date }
        return Outcome.Ok(
            Batch(
                rows = rows,
                rejected = rejected,
                unknownColumns = unknown,
                minDate = dates.minOrNull(),
                maxDate = dates.maxOrNull()
            )
        )
    }

    /**
     * `datetime` (UTC) is authoritative when present; without it the
     * movement day is placed at local NOON — a synthetic timestamp that
     * keeps `fxDate` honest while signalling the time is unknown.
     */
    private fun timestampOf(datetime: String, date: String): Long? {
        if (datetime.isNotBlank()) {
            return runCatching { Instant.parse(datetime).toEpochMilli() }.getOrNull()
        }
        return LocalDate.parse(date)
            .atTime(LocalTime.NOON)
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
    }

}
