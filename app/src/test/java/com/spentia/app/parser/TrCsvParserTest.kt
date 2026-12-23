package com.spentia.app.parser

import com.spentia.app.data.parser.TrCsvParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * CSV-01: deterministic parser regressions. Fixtures are synthetic —
 * derived from the anonymized export's shape (headers, quoting, the
 * nine observed `type` values); the owner's real file is never used.
 */
class TrCsvParserTest {

    private val header =
        "\"datetime\",\"date\",\"account_type\",\"category\",\"type\"," +
            "\"asset_class\",\"name\",\"symbol\",\"shares\",\"price\"," +
            "\"amount\",\"fee\",\"tax\",\"currency\",\"original_amount\"," +
            "\"original_currency\",\"fx_rate\",\"description\"," +
            "\"transaction_id\",\"counterparty_name\",\"counterparty_iban\"," +
            "\"payment_reference\",\"mcc_code\""

    private fun row(
        datetime: String = "2026-01-10T12:00:00Z",
        date: String = "2026-01-10",
        type: String = "CARD_TRANSACTION",
        name: String = "MERCADONA",
        amount: String = "-12.340000",
        currency: String = "EUR",
        origAmt: String = "",
        origCcy: String = "",
        fee: String = "",
        tax: String = "",
        fx: String = "",
        desc: String = "MERCADONA",
        txId: String = "aaaaaaaa-0000-0000-0000-000000000001",
        extra: List<String> = List(4) { "" }
    ): String = listOf(
        "\"$datetime\"", "\"$date\"", "\"DEFAULT\"", "\"CASH\"", "\"$type\"",
        "\"\"", "\"$name\"", "\"\"", "\"\"", "\"\"", "\"$amount\"",
        "\"$fee\"", "\"$tax\"", "\"$currency\"", "\"$origAmt\"",
        "\"$origCcy\"", "\"$fx\"", "\"$desc\"", "\"$txId\""
    ).plus(extra.map { "\"$it\"" }).joinToString(",")

    private fun parseOf(vararg lines: String) =
        TrCsvParser.parse(listOf(header, *lines).joinToString("\n"))

    // ---------- headers / quoting ----------

    @Test
    fun `real-shape header and all nine observed types parse`() {
        val types = listOf(
            "CARD_TRANSACTION", "CARD_TRANSACTION_INTERNATIONAL",
            "TRANSFER_INSTANT_INBOUND", "TRANSFER_INSTANT_OUTBOUND",
            "TRANSFER_INBOUND", "BUY", "INTEREST_PAYMENT",
            "BENEFITS_SAVEBACK", "STOCKPERK"
        )
        val rows = types.mapIndexed { i, t ->
            row(type = t, amount = "-1.000000", txId = "id-$i")
        }
        val out = parseOf(*rows.toTypedArray()) as TrCsvParser.Outcome.Ok
        assertEquals(9, out.batch.rows.size)
        assertTrue(out.batch.unknownColumns.isEmpty())
        assertEquals(types, out.batch.rows.map { it.type })
    }

    @Test
    fun `commas and escaped quotes inside quoted fields`() {
        val out = parseOf(
            row(name = "SHOP, S.A.", desc = "Pago \"\"especial\"\", oficina")
        ) as TrCsvParser.Outcome.Ok
        assertEquals("SHOP, S.A.", out.batch.rows[0].name)
        assertEquals("Pago \"especial\", oficina", out.batch.rows[0].description)
    }

    @Test
    fun `utf8 BOM is stripped`() {
        val bytes = ("\uFEFF" + header + "\n" + row()).toByteArray(Charsets.UTF_8)
        val text = TrCsvParser.decode(bytes)!!
        val out = TrCsvParser.parse(text) as TrCsvParser.Outcome.Ok
        assertEquals(1, out.batch.rows.size)
    }

    @Test
    fun `windows-1252 fallback keeps legacy bytes readable`() {
        // É is 0xC3 0xA9 in UTF-8 but 0xE9 alone in cp1252 — the single
        // byte is malformed UTF-8, so the file decodes via the fallback.
        val csvText = header + "\n" + row(name = "CAFÉ")
        val decoded = TrCsvParser.decode(
            csvText.toByteArray(charset("windows-1252"))
        )!!
        val out = TrCsvParser.parse(decoded) as TrCsvParser.Outcome.Ok
        assertEquals("CAFÉ", out.batch.rows[0].name)
        // Valid UTF-8 takes the strict path, never the fallback.
        val utf8 = TrCsvParser.decode(csvText.toByteArray(Charsets.UTF_8))!!
        assertEquals(
            "CAFÉ",
            (TrCsvParser.parse(utf8) as TrCsvParser.Outcome.Ok).batch.rows[0].name
        )
    }

    @Test
    fun `unknown columns reported, required columns mandatory`() {
        val h2 = header + ",\"future_col\",\"other_col\""
        val r2 = row() + ",\"x\",\"y\""
        val out = TrCsvParser.parse("$h2\n$r2") as TrCsvParser.Outcome.Ok
        assertEquals(listOf("future_col", "other_col"), out.batch.unknownColumns)
        assertEquals(1, out.batch.rows.size)

        val noAmount = header.replace("\"amount\",", "")
        val rBad = row().replace("\"-12.340000\",", "")
        val invalid = TrCsvParser.parse("$noAmount\n$rBad")
        assertTrue(invalid is TrCsvParser.Outcome.Invalid)
    }

    @Test
    fun `short and long rows are rejected individually`() {
        val short = row().substringBeforeLast(",\"\"")
        val long = row() + ",\"extra\""
        val out = parseOf(short, row(txId = "ok"), long) as TrCsvParser.Outcome.Ok
        assertEquals(1, out.batch.rows.size)
        assertEquals(2, out.batch.rejected.size)
    }

    @Test
    fun `unterminated quote and empty file are rejected`() {
        assertTrue(TrCsvParser.parse("") is TrCsvParser.Outcome.Invalid)
        assertTrue(
            TrCsvParser.parse(header + "\n" + row().dropLast(1)) is
                TrCsvParser.Outcome.Invalid ||
                TrCsvParser.parse(header + "\n" + row().dropLast(2)) is
                TrCsvParser.Outcome.Invalid
        )
    }

    // ---------- amounts ----------

    @Test
    fun `six-decimal amounts convert to exact signed cents`() {
        val out = parseOf(
            row(amount = "-12.340000"),
            row(amount = "1.000000", txId = "b"),
            row(amount = "1527.600000", txId = "c"),
            row(amount = "0.430000", txId = "d")
        ) as TrCsvParser.Outcome.Ok
        assertEquals(listOf(-1234L, 100L, 152760L, 43L),
            out.batch.rows.map { it.amountCents })
    }

    @Test
    fun `non-representable amounts are honestly rejected`() {
        val out = parseOf(
            row(amount = "1.005"),          // half cent
            row(amount = "abc", txId = "b"),
            row(amount = "2000000.00", txId = "c"), // over cap
            row(amount = "", txId = "d")
        ) as TrCsvParser.Outcome.Ok
        assertEquals(0, out.batch.rows.size)
        assertEquals(4, out.batch.rejected.size)
    }

    @Test
    fun `original amount and currency kept together`() {
        val out = parseOf(
            row(origAmt = "-2.99", origCcy = "USD", fx = "0.866221"),
            row(origAmt = "-3.50", txId = "no-ccy") // currency missing -> both dropped
        ) as TrCsvParser.Outcome.Ok
        assertEquals(-299L, out.batch.rows[0].originalAmountCents)
        assertEquals("USD", out.batch.rows[0].originalCurrency)
        assertNull(out.batch.rows[1].originalAmountCents)
        assertNull(out.batch.rows[1].originalCurrency)
    }

    // ---------- dates ----------

    @Test
    fun `datetime gives exact ms and date stays verbatim`() {
        val out = parseOf(
            row(datetime = "2025-10-15T20:39:38.587699Z", date = "2025-10-15")
        ) as TrCsvParser.Outcome.Ok
        val r = out.batch.rows[0]
        assertEquals(
            Instant.parse("2025-10-15T20:39:38.587699Z").toEpochMilli(),
            r.timestampMs
        )
        assertEquals("2025-10-15", r.date)
    }

    @Test
    fun `missing datetime falls back to local noon of the date`() {
        val out = parseOf(
            row(datetime = "", date = "2026-02-01")
        ) as TrCsvParser.Outcome.Ok
        val ldt = Instant.ofEpochMilli(out.batch.rows[0].timestampMs)
            .atZone(java.time.ZoneId.systemDefault()).toLocalDateTime()
        assertEquals(java.time.LocalDate.of(2026, 2, 1), ldt.toLocalDate())
        assertEquals(12, ldt.hour)
    }

    @Test
    fun `min and max dates come from the file, not the calendar`() {
        val out = parseOf(
            row(date = "2025-10-15", txId = "a"),
            row(date = "2026-12-22", txId = "b"),
            row(date = "2026-01-10", txId = "c")
        ) as TrCsvParser.Outcome.Ok
        assertEquals("2025-10-15", out.batch.minDate)
        assertEquals("2026-12-22", out.batch.maxDate)
    }

    @Test
    fun `transaction_id column is required for the whole file`() {
        // Idempotent reimport depends on row identity — a file
        // without the column is invalid, not partially usable.
        val h = header.replace(",\"transaction_id\"", "")
        val r = row().replace(
            ",\"aaaaaaaa-0000-0000-0000-000000000001\"", ""
        )
        val out = TrCsvParser.parse("$h\n$r")
        assertTrue(out is TrCsvParser.Outcome.Invalid)
        assertTrue((out as TrCsvParser.Outcome.Invalid).reason
            .contains("transaction_id"))
    }

    @Test
    fun `blank or repeated transaction_id rejects the row, never the batch`() {
        val out = parseOf(
            row(txId = "", name = "SIN ID"),
            row(txId = "dup-1", name = "PRIMERA"),
            row(txId = "dup-1", name = "REPETIDA"),
            row(txId = "ok-2", name = "VALIDA")
        ) as TrCsvParser.Outcome.Ok
        assertEquals(2, out.batch.rows.size)
        assertEquals(listOf("dup-1", "ok-2"),
            out.batch.rows.map { it.transactionId })
        assertEquals(2, out.batch.rejected.size)
        assertTrue(out.batch.rejected.all {
            it.reason.contains("transaction_id")
        })
    }

    @Test
    fun `bad date type currency and empty amount rejected with reasons`() {
        val out = parseOf(
            row(date = "15/10/2025"),
            row(type = "", txId = "b"),
            row(currency = "EU", txId = "c")
        ) as TrCsvParser.Outcome.Ok
        assertEquals(0, out.batch.rows.size)
        assertEquals(3, out.batch.rejected.size)
        assertTrue(out.batch.rejected.all { it.reason.isNotBlank() })
    }
}
