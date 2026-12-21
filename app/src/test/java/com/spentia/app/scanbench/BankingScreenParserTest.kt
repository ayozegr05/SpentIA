package com.spentia.app.scanbench

import com.spentia.app.tickets.BankingScreenParser
import com.spentia.app.tickets.TicketDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Redacted synthetic fixtures modelling the observed Spanish banking
 * app detail screen — never real screenshots or personal data.
 */
class BankingScreenParserTest {

    private val today = LocalDate.of(2026, 12, 20)

    // ---------- Classifier ----------

    @Test
    fun `ordinary receipt never classifies as a bank screen`() {
        val lines = listOf(
            "SUPERMERCADO LUNA S.A.",
            "C/ MAYOR 12, MADRID",
            "TOTAL               43,20 €",
            "TARJETA **** 4532"
        )
        assertFalse(BankingScreenParser.looksLike(lines))
        val p = TicketDocument.parse(lines.joinToString("\n"), today = today)
        assertEquals("SUPERMERCADO LUNA S.A.", p.merchant.value)
        assertEquals(4320L, p.totalCents.value)
    }

    @Test
    fun `a lone strong marker without corroboration is not enough`() {
        // "Has gastado" appears but nothing else suggests an app screen
        // — the safe default is the receipt parser.
        val lines = listOf("FLORISTERIA VERDE", "Has gastado 12,00 €", "GRACIAS")
        assertFalse(BankingScreenParser.looksLike(lines))
    }

    @Test
    fun `screen without a visible bank name still classifies`() {
        // Real screenshots may not show "Trade Republic": the verb +
        // card vocabulary + signed amount corroborate each other.
        val lines = listOf(
            "PLENERGY",
            "−150,00 €",
            "Pago con tarjeta",
            "Visa •• 1234",
            "29 nov · 1:18"
        )
        assertTrue(BankingScreenParser.looksLike(lines))
    }

    // ---------- Card payment ----------

    @Test
    fun `card charge detail extracts all fields`() {
        val p = TicketDocument.parse(
            "PLENERGY\n" +
                "−150,00 €\n" +
                "Pago con tarjeta\n" +
                "Visa •• 1234\n" +
                "29 nov · 1:18\n" +
                "Total 150,00 €",
            today = today
        )
        assertEquals("PLENERGY", p.merchant.value)
        assertTrue(p.merchant.inferred)
        assertEquals(15000L, p.totalCents.value)
        assertEquals("EUR", p.currency.value)
        assertEquals("2026-11-29", p.date.value)
        assertTrue(p.date.inferred) // year missing -> inferred
        assertEquals("01:18", p.time.value)
        assertEquals("EXPENSE", p.direction.value)
        assertEquals("tarjeta", p.payMethod.value)
    }

    @Test
    fun `verb-only amount with no sign still yields direction`() {
        val p = TicketDocument.parse(
            "CAFETERIA NORTE\n" +
                "Has gastado 4,50 €\n" +
                "Pago con tarjeta\n" +
                "Total 4,50 €",
            today = today
        )
        assertEquals(450L, p.totalCents.value)
        assertEquals("EXPENSE", p.direction.value)
    }

    @Test
    fun `bank header is never the merchant`() {
        val p = TicketDocument.parse(
            "TRADE REPUBLIC\n" +
                "Has gastado 3,08 €\n" +
                "29 nov · 1:18\n" +
                "Comercio Epic Games\n" +
                "Total 3,08 €",
            today = today
        )
        assertEquals("Epic Games", p.merchant.value)
        assertFalse(p.merchant.inferred) // "Comercio X" is labeled evidence
        assertEquals(308L, p.totalCents.value)
    }

    @Test
    fun `realistic layout - label and value on separate lines`() {
        // Observed ordering: section headers and labels are their own
        // rows, values sit on the following line.
        val p = TicketDocument.parse(
            "Resumen\n" +
                "Pago con tarjeta\n" +
                "Comercio\n" +
                "Epic Games\n" +
                "Total\n" +
                "3,08 €",
            today = today
        )
        assertEquals("Epic Games", p.merchant.value)
        assertFalse(p.merchant.inferred)
        assertEquals(308L, p.totalCents.value)
        assertEquals("EXPENSE", p.direction.value)
    }

    @Test
    fun `label followed by chrome yields no merchant`() {
        // "Comercio" bare + "Resumen" below: the value fails the same
        // gate as a headline — no chrome VALUE, no fallback to it.
        val p = TicketDocument.parse(
            "Comercio\n" +
                "Resumen\n" +
                "Has gastado 3,08 €\n" +
                "Pago con tarjeta\n" +
                "Total 3,08 €",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
    }

    @Test
    fun `label-captured chrome never becomes the merchant`() {
        // "Comercio Resumen" on one line: the captured value is chrome
        // — the labeled path yields nothing and the real headline wins.
        val p = TicketDocument.parse(
            "FLORISTERIA VERDE\n" +
                "Comercio Resumen\n" +
                "Has gastado 3,08 €\n" +
                "Pago con tarjeta\n" +
                "Total 3,08 €",
            today = today
        )
        assertEquals("FLORISTERIA VERDE", p.merchant.value)
        assertTrue(p.merchant.inferred)
    }

    @Test
    fun `label values reject field rows and nav chrome`() {
        // "Importe 39,49", "Saldo disponible 1.500,00", "Inicio" —
        // none of these can ever be a merchant, whatever label they
        // sit under.
        for (value in listOf(
            "Importe 39,49", "Saldo disponible 1.500,00", "Inicio"
        )) {
            val p = TicketDocument.parse(
                "Comercio\n" +
                    "$value\n" +
                    "Has gastado 3,08 €\n" +
                    "Pago con tarjeta\n" +
                    "Total 3,08 €",
                today = today
            )
            assertTrue("value=$value", p.merchant.isUnknown)
        }
    }

    @Test
    fun `payment-method rows never become the merchant`() {
        // Real card-payment screen (Adidas): the "Pagado con → …" row
        // passed every gate because "PAGO" is not a substring of
        // "PAGADO" — it must be rejected in both extraction paths.
        val p = TicketDocument.parse(
            "Resumen\n" +
                "Pago con tarjeta\n" +
                "Pagado con → Google Pay\n" +
                "Comercio\n" +
                "ADIDAS SANTA CRUZ\n" +
                "Total\n" +
                "75,00 €\n" +
                "Beneficios\n" +
                "S&P 500 Information Tech US\n" +
                "Saveback - 1%\n" +
                "0,75 €",
            today = today
        )
        assertEquals("ADIDAS SANTA CRUZ", p.merchant.value)
        assertFalse(p.merchant.inferred)
        assertEquals(7500L, p.totalCents.value) // Saveback excluded
        assertEquals("EXPENSE", p.direction.value)
    }

    @Test
    fun `labels-first ordering resolves the comercio value before the total`() {
        // Real Adidas screen: ML Kit emitted every label first, then
        // every value in the same order — the "Comercio" value sits
        // right above the Total amount, after pay-method chrome.
        val p = TicketDocument.parse(
            "8:18\n" +
                "Has gastado 75,00 €\n" +
                "27 nov 18:41\n" +
                "Resumen\n" +
                "Pago con tarjeta\n" +
                "Pagado con >\n" +
                "Comercio\n" +
                "Total\n" +
                "Beneficios\n" +
                "Saveback·1%\n" +
                "Documentos\n" +
                "S&P 500 Information Tech US...\n" +
                "Comprobante\n" +
                "de pago\n" +
                "Completada\n" +
                "Google Pay\n" +
                "ADIDAS SANTA CRUZ\n" +
                "Ponte en contacto con nosotros para obtener ayuda\n" +
                "75,00 €\n" +
                "0,75 €",
            today = today
        )
        assertEquals("ADIDAS SANTA CRUZ", p.merchant.value)
        assertTrue(p.merchant.inferred) // positional association
        assertEquals(7500L, p.totalCents.value)
        assertEquals("EXPENSE", p.direction.value)
        assertEquals("2026-11-27", p.date.value)
        assertEquals("18:41", p.time.value)
    }

    @Test
    fun `labels-first ordering prefers the full labeled value over the headline`() {
        // Real Epic screen: OCR split the header into "EPIC"/"GAMES"
        // while the labeled "Comercio" value "Epic Games" sits intact
        // in the value block above the total.
        val p = TicketDocument.parse(
            "8:18\n" +
                "EPIC\n" +
                "GAMES\n" +
                "Has gastado 3,08 €\n" +
                "29 nov . 1:18\n" +
                "Resumen\n" +
                "Pago con tarjeta\n" +
                "Pagado con >\n" +
                "Comercio\n" +
                "Total\n" +
                "Beneficios\n" +
                "Saveback·1%\n" +
                "Documentos\n" +
                "Comprobante\n" +
                "de pago\n" +
                "G Pay\n" +
                "S&P 500 Information Tech US...\n" +
                "Completada\n" +
                "Ponte en contacto con nosotros para obtener ayuda\n" +
                "Google Pay\n" +
                "Epic Games\n" +
                "3,08 €\n" +
                "0,03 €",
            today = today
        )
        assertEquals("Epic Games", p.merchant.value)
        assertTrue(p.merchant.inferred)
        assertEquals(308L, p.totalCents.value)
    }

    @Test
    fun `labels-first ordering resolves the remitente value above the total`() {
        // Real Bizum screen: bare "Remitente" label, its value in the
        // value block before the amount, after status chrome and a
        // phone row — notes and footers must not win.
        val p = TicketDocument.parse(
            "8:17\n" +
                "27 nov 16:00\n" +
                "Has recibido 118,50 € de\n" +
                "Ana Diaz\n" +
                "Resumen\n" +
                "Transferencia\n" +
                "Remitente\n" +
                "Bizum\n" +
                "Total\n" +
                "graciosa\n" +
                "Ponte en contacto con nosotros para obtener ayuda\n" +
                "Completada\n" +
                "Ana Diaz\n" +
                "+34-600000000\n" +
                "118,50 €",
            today = today
        )
        assertEquals("Ana Diaz", p.merchant.value)
        assertTrue(p.merchant.inferred)
        assertEquals(11850L, p.totalCents.value)
        assertEquals("INCOME", p.direction.value)
        assertEquals("bizum", p.payMethod.value)
    }

    @Test
    fun `truncated product lines never become the merchant`() {
        // A display-truncated row ("S&P 500 Information Tech US...")
        // is not a complete merchant name — without a labeled value
        // the merchant stays UNKNOWN rather than saving clipped text.
        val p = TicketDocument.parse(
            "Has gastado 75,00 €\n" +
                "Pago con tarjeta\n" +
                "Beneficios\n" +
                "S&P 500 Information Tech US...\n" +
                "Saveback·1%\n" +
                "Total 75,00 €",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
        assertEquals(7500L, p.totalCents.value)
    }

    @Test
    fun `field heading after comercio is not its value`() {
        // Audit repro: a bare "Comercio" followed by another field
        // heading ("Nota", "Descripción") yields no merchant at all —
        // containing letters is not enough to be the value.
        for (heading in listOf("Nota", "Descripción")) {
            val p = TicketDocument.parse(
                "Has gastado 39,49 €\n" +
                    "Pago con tarjeta\n" +
                    "Comercio\n" +
                    "$heading\n" +
                    "Total\n" +
                    "39,49 €",
                today = today
            )
            assertTrue("heading=$heading", p.merchant.isUnknown)
        }
    }

    @Test
    fun `note row beside the amount does not shadow the real merchant`() {
        // Audit repro: a free-text note sits between the merchant value
        // and the amount — the note is rejected and the labeled value
        // still resolves, honestly INFERRED.
        val p = TicketDocument.parse(
            "Has gastado 39,49 €\n" +
                "Pago con tarjeta\n" +
                "Comercio\n" +
                "Total\n" +
                "ADIDAS SANTA CRUZ\n" +
                "Nota personal\n" +
                "39,49 €",
            today = today
        )
        assertEquals("ADIDAS SANTA CRUZ", p.merchant.value)
        assertTrue(p.merchant.inferred)
        assertEquals(3949L, p.totalCents.value)
    }

    @Test
    fun `note content below its heading is never the merchant`() {
        // Audit repro: "Nota" owns "Regalo de cumpleaños" — a line
        // under a free-text heading is not Comercio's value, and it
        // must not surface through the headline path either.
        val p = TicketDocument.parse(
            "Has gastado 39,49 €\n" +
                "Pago con tarjeta\n" +
                "Comercio\n" +
                "Total\n" +
                "Nota\n" +
                "Regalo de cumpleaños\n" +
                "39,49 €",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
        assertEquals(3949L, p.totalCents.value)
    }

    @Test
    fun `note row and its content do not shadow a real merchant`() {
        // A complete note row sits between the merchant value and the
        // amount: both its heading and its content are skipped and the
        // labeled value still resolves, honestly INFERRED.
        val p = TicketDocument.parse(
            "Has gastado 39,49 €\n" +
                "Pago con tarjeta\n" +
                "Comercio\n" +
                "Total\n" +
                "ADIDAS SANTA CRUZ\n" +
                "Nota\n" +
                "Regalo de cumpleaños\n" +
                "39,49 €",
            today = today
        )
        assertEquals("ADIDAS SANTA CRUZ", p.merchant.value)
        assertTrue(p.merchant.inferred)
    }

    @Test
    fun `labels-first note content at block end is not the merchant`() {
        // Audit repro: the "Nota" heading sits inside the label
        // cluster — its content is the LAST value of the block
        // ("Regalo de cumpleaños"), while "ADIDAS SANTA CRUZ" is the
        // value stacked above the Total amount. The note must never
        // win through either path.
        val p = TicketDocument.parse(
            "Has gastado 39,49 €\n" +
                "Pago con tarjeta\n" +
                "Comercio\n" +
                "Total\n" +
                "Nota\n" +
                "ADIDAS SANTA CRUZ\n" +
                "39,49 €\n" +
                "Regalo de cumpleaños",
            today = today
        )
        assertEquals("ADIDAS SANTA CRUZ", p.merchant.value)
        assertTrue(p.merchant.inferred)
        assertEquals(3949L, p.totalCents.value)
    }

    @Test
    fun `labels-first note without a merchant stays unknown`() {
        // Same arrangement without a real merchant: the note content
        // is identified and excluded, not promoted — UNKNOWN is the
        // honest answer.
        val p = TicketDocument.parse(
            "Has gastado 39,49 €\n" +
                "Pago con tarjeta\n" +
                "Comercio\n" +
                "Total\n" +
                "Nota\n" +
                "39,49 €\n" +
                "Regalo de cumpleaños",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
    }

    @Test
    fun `multiline note content is never the merchant`() {
        // Audit repro: a two-line note after the amount — every
        // name-like line below the Total belongs to the note block,
        // not just the last one.
        val p = TicketDocument.parse(
            "Has gastado 39,49 €\n" +
                "Pago con tarjeta\n" +
                "Comercio\n" +
                "Total\n" +
                "Nota\n" +
                "39,49 €\n" +
                "Regalo de cumpleaños\n" +
                "Para mamá",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
        assertEquals(3949L, p.totalCents.value)
    }

    @Test
    fun `multiline note above the amount is never the merchant`() {
        // Audit repro: two name-like lines between the "Nota" heading
        // and the amount — which one is the merchant and which is the
        // note is undecidable, so both are note material: UNKNOWN.
        val p = TicketDocument.parse(
            "Has gastado 39,49 €\n" +
                "Pago con tarjeta\n" +
                "Comercio\n" +
                "Total\n" +
                "Nota\n" +
                "Regalo de cumpleaños\n" +
                "Para mamá\n" +
                "39,49 €",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
        assertEquals(3949L, p.totalCents.value)
    }

    @Test
    fun `note block before comercio is never the merchant`() {
        // Audit repro: a standalone free-text block precedes the
        // labels — both content lines are owned by the note heading
        // and cannot reach either fallback.
        val p = TicketDocument.parse(
            "Has gastado 39,49 €\n" +
                "Pago con tarjeta\n" +
                "Nota\n" +
                "Regalo de cumpleaños\n" +
                "Para mamá\n" +
                "Comercio\n" +
                "Total\n" +
                "39,49 €",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
        assertEquals(3949L, p.totalCents.value)
    }

    @Test
    fun `inline note heading owns its continuation lines`() {
        // Audit repro: "Nota: <content>" heading — the colon-inline
        // form must be recognized as a free-text heading so its
        // continuation lines cannot reach the headline fallback.
        val p = TicketDocument.parse(
            "Has gastado 39,49 €\n" +
                "Pago con tarjeta\n" +
                "Nota: Regalo de cumpleaños\n" +
                "Para mamá\n" +
                "Comercio\n" +
                "Total\n" +
                "39,49 €",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
        assertEquals(3949L, p.totalCents.value)
    }

    @Test
    fun `note block after the amount is never the merchant`() {
        // The same standalone block after the value region: still
        // owned by its heading in every path.
        val p = TicketDocument.parse(
            "Has gastado 39,49 €\n" +
                "Pago con tarjeta\n" +
                "Comercio\n" +
                "Total\n" +
                "39,49 €\n" +
                "Nota\n" +
                "Regalo de cumpleaños\n" +
                "Para mamá",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
    }

    @Test
    fun `note never wins over an inline labeled merchant`() {
        // Coexistence: an inline label is direct evidence and the note
        // line beside the amount is simply ignored.
        val p = TicketDocument.parse(
            "Has gastado 39,49 €\n" +
                "Pago con tarjeta\n" +
                "Comercio Adidas Store\n" +
                "Total\n" +
                "Nota personal\n" +
                "39,49 €",
            today = today
        )
        assertEquals("Adidas Store", p.merchant.value)
        assertFalse(p.merchant.inferred)
    }

    @Test
    fun `payment-method row alone leaves the merchant unknown`() {
        // With no credible name at all, "Pagado con >" must surface as
        // UNKNOWN — never as the merchant.
        val p = TicketDocument.parse(
            "Pagado con >\n" +
                "Has gastado 75,00 €\n" +
                "Pago con tarjeta\n" +
                "Total 75,00 €",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
    }

    @Test
    fun `clock digits after a textual month are not the year`() {
        // Real Bizum screen: "27 nov · 16:02" reached OCR as
        // "27 NOV 16:02" — the hour must not become year 2016.
        val p = TicketDocument.parse(
            "Has recibido 118,50 € de Remitente X\n" +
                "27 nov 16:02\n" +
                "Remitente Ana Lopez\n" +
                "Bizum\n" +
                "Total 118,50 €",
            today = today
        )
        assertEquals("2026-11-27", p.date.value)
        assertTrue(p.date.inferred) // no explicit year on screen
        assertEquals("16:02", p.time.value)
        assertEquals("INCOME", p.direction.value)
    }

    @Test
    fun `malformed explicit years stay unknown`() {
        // Codex review: a malformed year token must never be dropped
        // silently (current-year inference) nor reinterpreted through
        // the short-date fallback — the date stays UNKNOWN for manual
        // review.
        for (line in listOf(
            "27 nov 20266", "27 nov 202x", "27/11/20266",
            "27 nov 1602", "27 nov 824", "27/11/0824"
        )) {
            val p = TicketDocument.parse(
                "Has recibido 118,50 € de Remitente X\n" +
                    "$line\n" +
                    "Remitente Ana Lopez\n" +
                    "Bizum\n" +
                    "Total 118,50 €",
                today = today
            )
            assertTrue("line=$line", p.date.isUnknown)
        }
    }

    @Test
    fun `legitimate year forms are preserved`() {
        // Explicit historical year: VALUE, no inference.
        var p = TicketDocument.parse(
            "Has recibido 118,50 € de Remitente X\n" +
                "27 nov 2016\n" +
                "Remitente Ana Lopez\n" +
                "Bizum\n" +
                "Total 118,50 €",
            today = today
        )
        assertEquals("2016-11-27", p.date.value)
        assertFalse(p.date.inferred)
        // A four-digit year followed by ':' is still a year — only a
        // two-digit token before ':' is a clock hour.
        p = TicketDocument.parse(
            "Has recibido 118,50 € de Remitente X\n" +
                "27 nov 2016: 16:02\n" +
                "Remitente Ana Lopez\n" +
                "Bizum\n" +
                "Total 118,50 €",
            today = today
        )
        assertEquals("2016-11-27", p.date.value)
        assertFalse(p.date.inferred)
        assertEquals("16:02", p.time.value)
        // Genuinely absent year: honest inference to the current year.
        p = TicketDocument.parse(
            "Has recibido 118,50 € de Remitente X\n" +
                "27 nov\n" +
                "Remitente Ana Lopez\n" +
                "Bizum\n" +
                "Total 118,50 €",
            today = today
        )
        assertEquals("2026-11-27", p.date.value)
        assertTrue(p.date.inferred)
        // A word after the month is not a malformed year.
        p = TicketDocument.parse(
            "Has recibido 118,50 € de Remitente X\n" +
                "27 nov completada\n" +
                "Remitente Ana Lopez\n" +
                "Bizum\n" +
                "Total 118,50 €",
            today = today
        )
        assertEquals("2026-11-27", p.date.value)
        assertTrue(p.date.inferred)
    }

    @Test
    fun `a wrapped merchant line is consumed verbatim - no joining`() {
        // Real Epic Games screen: OCR emitted "EPIC" alone — the parser
        // returns the line as read and never concatenates a second
        // name line speculatively.
        val p = TicketDocument.parse(
            "EPIC\n" +
                "GAMES\n" +
                "Has gastado 3,08 €\n" +
                "Pago con tarjeta\n" +
                "Total 3,08 €",
            today = today
        )
        assertEquals("EPIC", p.merchant.value)
        assertTrue(p.merchant.inferred)
    }

    @Test
    fun `label followed by a date yields no merchant`() {
        val p = TicketDocument.parse(
            "Comercio\n" +
                "12/03/2026\n" +
                "Has gastado 3,08 €\n" +
                "Pago con tarjeta\n" +
                "Total 3,08 €",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
    }

    @Test
    fun `outgoing bizum uses the destinatario label`() {
        val p = TicketDocument.parse(
            "Has enviado 15,00 €\n" +
                "Bizum\n" +
                "Destinatario\n" +
                "Juan Lopez\n" +
                "Total 15,00 €",
            today = today
        )
        assertEquals("Juan Lopez", p.merchant.value)
        assertFalse(p.merchant.inferred)
        assertEquals("EXPENSE", p.direction.value)
        assertEquals("bizum", p.payMethod.value)
    }

    @Test
    fun `ui chrome is never the merchant`() {
        // Without a label or a name-like headline the merchant must
        // stay UNKNOWN — "Resumen" and friends are screen chrome.
        val p = TicketDocument.parse(
            "Resumen\n" +
                "Has gastado 3,08 €\n" +
                "Pago con tarjeta\n" +
                "Total 3,08 €",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
        assertEquals(308L, p.totalCents.value)
        assertEquals("EXPENSE", p.direction.value)
    }

    // ---------- Bizum ----------

    @Test
    fun `bizum received is income with the sender as merchant`() {
        val p = TicketDocument.parse(
            "MARIA PEREZ\n" +
                "Has recibido 25,00 €\n" +
                "12 dic · 18:05\n" +
                "Remitente Maria Perez\n" +
                "Bizum",
            today = today
        )
        // The explicit "Remitente" label wins over the headline name.
        assertEquals("Maria Perez", p.merchant.value)
        assertFalse(p.merchant.inferred)
        assertEquals(2500L, p.totalCents.value)
        assertEquals("EUR", p.currency.value)
        assertEquals("INCOME", p.direction.value)
        assertEquals("bizum", p.payMethod.value)
        assertEquals("2026-12-12", p.date.value)
    }

    @Test
    fun `bizum sent is expense`() {
        val p = TicketDocument.parse(
            "Has enviado 15,00 €\n" +
                "Bizum\n" +
                "Comercio Juan Lopez\n" +
                "Total 15,00 €",
            today = today
        )
        assertEquals(1500L, p.totalCents.value)
        assertEquals("EXPENSE", p.direction.value)
        assertEquals("bizum", p.payMethod.value)
    }

    @Test
    fun `sender label used when no headline merchant exists`() {
        val p = TicketDocument.parse(
            "Has recibido 25,00 €\n" +
                "Remitente Ana Lopez\n" +
                "Bizum\n" +
                "Total 25,00 €",
            today = today
        )
        assertEquals("Ana Lopez", p.merchant.value)
        assertFalse(p.merchant.inferred)
        assertEquals("INCOME", p.direction.value)
    }

    // ---------- Secondary amounts ----------

    @Test
    fun `saveback amount is never the total nor the direction`() {
        val p = TicketDocument.parse(
            "CAFETERIA NORTE\n" +
                "Has gastado 4,50 €\n" +
                "Pago con tarjeta\n" +
                "Saveback +0,09 €\n" +
                "Comercio Cafeteria Norte\n" +
                "Total 4,50 €",
            today = today
        )
        assertEquals(450L, p.totalCents.value)
        assertEquals("EXPENSE", p.direction.value) // the "+" on Saveback must not flip direction
    }

    @Test
    fun `interest and fee lines are excluded`() {
        val p = TicketDocument.parse(
            "PARKING SUR\n" +
                "Has gastado 5,00 €\n" +
                "Pago con tarjeta\n" +
                "Interes generado +0,02 €\n" +
                "Comision 0,50 €\n" +
                "Total 5,00 €",
            today = today
        )
        assertEquals(500L, p.totalCents.value)
        assertEquals("EXPENSE", p.direction.value)
    }

    @Test
    fun `saveback label split from its amount is still excluded`() {
        // "Saveback" on one line, "+0,24 €" on the next — the pair is
        // secondary and can never reach the total or the direction.
        val p = TicketDocument.parse(
            "CAFETERIA NORTE\n" +
                "Has gastado 4,50 €\n" +
                "Pago con tarjeta\n" +
                "Saveback\n" +
                "+0,24 €\n" +
                "Total 4,50 €",
            today = today
        )
        assertEquals(450L, p.totalCents.value)
        assertEquals("EXPENSE", p.direction.value)
    }

    // ---------- Honesty guards ----------

    @Test
    fun `conflicting labeled and verb amounts stay unknown`() {
        val p = TicketDocument.parse(
            "TIENDA AZUL\n" +
                "Has gastado 3,08 €\n" +
                "Pago con tarjeta\n" +
                "Total 5,00 €",
            today = today
        )
        assertTrue(p.totalCents.isUnknown)
        assertNull(p.totalCents.value)
    }

    @Test
    fun `two different labeled totals stay unknown`() {
        // A second Total row is a conflict, not a fallback pick.
        val p = TicketDocument.parse(
            "TIENDA AZUL\n" +
                "Has gastado 4,50 €\n" +
                "Pago con tarjeta\n" +
                "Total 4,50 €\n" +
                "Total 5,00 €",
            today = today
        )
        assertTrue(p.totalCents.isUnknown)
    }

    @Test
    fun `conflicting currencies stay unknown`() {
        // Same cents in two currencies: the amount survives, the
        // currency cannot be guessed.
        val p = TicketDocument.parse(
            "TIENDA AZUL\n" +
                "Has gastado 4,50 €\n" +
                "Pago con tarjeta\n" +
                "Total 4.50 USD",
            today = today
        )
        assertEquals(450L, p.totalCents.value)
        assertTrue(p.currency.isUnknown)
    }

    @Test
    fun `saveback received verb never votes on direction`() {
        // "Has recibido 0,24 € de Saveback" is a reward line — it must
        // not create an income/expense conflict with the real charge.
        val p = TicketDocument.parse(
            "CAFETERIA NORTE\n" +
                "Has gastado 4,50 €\n" +
                "Pago con tarjeta\n" +
                "Has recibido 0,24 € de Saveback\n" +
                "Total 4,50 €",
            today = today
        )
        assertEquals(450L, p.totalCents.value)
        assertEquals("EXPENSE", p.direction.value)
    }

    @Test
    fun `split verb above a saveback amount does not vote`() {
        // "Has recibido" alone on its row, the Saveback amount below:
        // verb and figure form one secondary pair — no income vote.
        val p = TicketDocument.parse(
            "CAFETERIA NORTE\n" +
                "Has gastado 4,50 €\n" +
                "Pago con tarjeta\n" +
                "Has recibido\n" +
                "0,24 € de Saveback\n" +
                "Total 4,50 €",
            today = today
        )
        assertEquals(450L, p.totalCents.value)
        assertEquals("EXPENSE", p.direction.value)
    }

    @Test
    fun `a saveback-only screen yields unknown direction`() {
        // The only verb lives on a secondary line: nothing votes, so
        // the direction is honestly UNKNOWN (explicit choice in review).
        val p = TicketDocument.parse(
            "SAVEBACK\n" +
                "Has recibido 0,24 € de Saveback\n" +
                "Total 0,24 €",
            today = today
        )
        assertEquals(24L, p.totalCents.value)
        assertTrue(p.direction.isUnknown)
    }

    @Test
    fun `conflicting direction evidence stays unknown`() {
        // Incoming sign but expense verb: nothing may be guessed.
        val p = TicketDocument.parse(
            "PERSONA X\n" +
                "+25,00 €\n" +
                "Has gastado 25,00 €\n" +
                "Pago con tarjeta\n" +
                "Total 25,00 €",
            today = today
        )
        assertTrue(p.direction.isUnknown)
        assertNull(p.direction.value)
    }

    @Test
    fun `screen without amount sign still resolves via labeled total`() {
        val p = TicketDocument.parse(
            "EPIC GAMES\n" +
                "Has gastado 3,08 €\n" +
                "29 nov · 1:18\n" +
                "Comercio Epic Games\n" +
                "Total 3,08 €",
            today = today
        )
        assertEquals("Epic Games", p.merchant.value)
        assertFalse(p.merchant.inferred) // "Comercio X" label is direct evidence
        assertEquals(308L, p.totalCents.value)
        assertEquals("2026-11-29", p.date.value)
        assertEquals("EXPENSE", p.direction.value)
    }
}
