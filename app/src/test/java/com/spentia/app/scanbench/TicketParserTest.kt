package com.spentia.app.scanbench

import com.spentia.app.tickets.FieldStatus
import com.spentia.app.tickets.TicketParser
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketParserTest {

    private val today = LocalDate.of(2026, 12, 14)

    @Test
    fun `standard receipt parses all fields`() {
        val p = TicketParser.parse(
            """
            SUPERMERCADO LUNA S.A.
            PAN BARRA            0,95
            TOTAL               43,20 €
            12/03/2025   18:45
            """.trimIndent(),
            today = today
        )
        assertEquals("SUPERMERCADO LUNA S.A.", p.merchant.value)
        assertEquals(4320L, p.totalCents.value)
        assertEquals("EUR", p.currency.value)
        assertEquals("2025-03-12", p.date.value)
        assertEquals("18:45", p.time.value)
        assertEquals("EXPENSE", p.direction.value)
        assertEquals(false, p.installment.value)
    }

    @Test
    fun `missing fields stay unknown not default`() {
        val p = TicketParser.parse(
            "KIOSCO PRENSA\nREVISTA 3,50\nEFECTIVO",
            today = today
        )
        assertTrue(p.date.isUnknown)
        assertTrue(p.time.isUnknown)
        assertTrue(p.currency.isUnknown)
        assertTrue(p.payMethod.isUnknown)
        assertFalse(p.installment.isUnknown)
    }

    @Test
    fun `total picks keyword line not subtotal`() {
        val p = TicketParser.parse(
            """
            RESTAURANTE LA OLA
            SUBTOTAL            30,00
            IVA 10%              3,30
            TOTAL               33,30 €
            """.trimIndent(),
            today = today
        )
        assertEquals(3330L, p.totalCents.value)
    }

    @Test
    fun `two digit year keeps explicit century rule`() {
        val p = TicketParser.parse(
            "CAFETERIA SOL\nTOTAL 4,00 €\n15/06/26",
            today = today
        )
        assertEquals("2026-06-15", p.date.value)
    }

    @Test
    fun `missing year infers current and marks inferred`() {
        val p = TicketParser.parse(
            "PANADERIA NORTE\nTOTAL 1,10 €\n12/03",
            today = today
        )
        assertEquals("2026-03-12", p.date.value)
        assertTrue(p.date.inferred)
    }

    @Test
    fun `invalid date stays unknown`() {
        val p = TicketParser.parse(
            "TECH STORE\nTOTAL USD 19.99\n11/20/2026",
            today = today
        )
        assertTrue(p.date.isUnknown)
    }

    @Test
    fun `income and bizum detected`() {
        val p = TicketParser.parse(
            "MARIA PEREZ\nBizum - Has recibido 25,00 EUR",
            today = today
        )
        assertEquals("INCOME", p.direction.value)
        assertEquals("bizum", p.payMethod.value)
        assertEquals(2500L, p.totalCents.value)
    }

    @Test
    fun `installment detected from plazos`() {
        val p = TicketParser.parse(
            "TIENDA ROJA\nPayPal Checkout\nPaga en 3 plazos de 50,00 €\nTOTAL 150,00 €",
            today = today
        )
        assertEquals(true, p.installment.value)
        assertEquals("paypal", p.payMethod.value)
        assertEquals(15000L, p.totalCents.value)
    }

    @Test
    fun `category matched against user list`() {
        val p = TicketParser.parse(
            "CAFETERIA OCIO\nTOTAL 3,00 €",
            categories = listOf("Ocio", "Alimentación"),
            today = today
        )
        assertEquals("Ocio", p.category.value)
    }

    @Test
    fun `textual month parses and marks inferred`() {
        val p = TicketParser.parse(
            "EPIC GAMES\nHas gastado 3,08 €\n29 nov · 1:18\nTotal 3,08 €",
            today = today
        )
        assertEquals("2026-11-29", p.date.value)
        assertTrue(p.date.inferred)
        assertEquals("01:18", p.time.value)
    }

    @Test
    fun `textual month with year is not inferred`() {
        val p = TicketParser.parse(
            "TIENDA X\nTOTAL 10,00 €\n29 noviembre 2025",
            today = today
        )
        assertEquals("2025-11-29", p.date.value)
        assertFalse(p.date.inferred)
    }

    @Test
    fun `time without nearby date stays unknown`() {
        val p = TicketParser.parse(
            "TALLER RAPIDO\nTOTAL 89,00 €\n8:18",
            today = today
        )
        assertTrue(p.date.isUnknown)
        assertTrue(p.time.isUnknown)
    }

    @Test
    fun `month-like product name does not parse as date`() {
        val p = TicketParser.parse(
            "MERCADO X\n15 MAYONESAS\nTOTAL 5,00 €",
            today = today
        )
        assertTrue(p.date.isUnknown)
    }

    @Test
    fun `no amounts yields unknown total`() {
        val p = TicketParser.parse("FLORISTERIA VERDE\nRAMO SURTIDO\nGRACIAS", today = today)
        assertTrue(p.totalCents.isUnknown)
    }

    @Test
    fun `long spanish date with de year is not inferred`() {
        val p = TicketParser.parse(
            "MUEBLES RIVERA\nTOTAL 60,00 €\n29 de noviembre de 2025 13:05",
            today = today
        )
        assertEquals("2025-11-29", p.date.value)
        assertFalse(p.date.inferred)
        assertEquals("13:05", p.time.value)
    }

    @Test
    fun `card expiry mm yy is not mistaken for ticket date`() {
        val p = TicketParser.parse(
            """
            TALLER CENTRO
            CAMBIO ACEITE        45,00
            TOTAL                45,00 €
            TARJETA **** 1234 CADUCA 11/12
            05/11/2026 12:30
            """.trimIndent(),
            today = today
        )
        assertEquals("2026-11-05", p.date.value)
        assertFalse(p.date.inferred)
    }

    @Test
    fun `card expiry full date near keyword is skipped`() {
        val p = TicketParser.parse(
            "SHOP\nTOTAL 20,00 €\nCADUCIDAD TARJETA 12/11/2030\n05/11/2026",
            today = today
        )
        assertEquals("2026-11-05", p.date.value)
    }

    @Test
    fun `total a pagar wins over tendered and change`() {
        val p = TicketParser.parse(
            """
            BAR EL PUERTO
            TOTAL A PAGAR        21,50 €
            ENTREGADO            50,00
            CAMBIO               28,50
            """.trimIndent(),
            today = today
        )
        assertEquals(2150L, p.totalCents.value)
        assertFalse(p.totalCents.inferred)
    }

    @Test
    fun `importe recibido is not picked as total`() {
        val p = TicketParser.parse(
            """
            ESTANCO SUR
            TOTAL                21,50 €
            IMPORTE RECIBIDO     50,00
            CAMBIO               28,50
            """.trimIndent(),
            today = today
        )
        assertEquals(2150L, p.totalCents.value)
    }

    @Test
    fun `unlabeled largest amount is candidate not confirmed`() {
        val p = TicketParser.parse(
            "VERDULERIA LA HUERTA\nTOMATES 3,40\nCEBOLLAS 2,10\nGRACIAS",
            today = today
        )
        assertTrue(p.totalCents.isUnknown)
        assertEquals(340L, p.totalCandidateCents)
    }

    @Test
    fun `weak evidence still yields inferred expense direction`() {
        val p = TicketParser.parse(
            "VERDULERIA LA HUERTA\nTOMATES 3,40\nGRACIAS",
            today = today
        )
        assertEquals("EXPENSE", p.direction.value)
        assertTrue(p.direction.inferred)
    }

    @Test
    fun `time on non adjacent line is rejected`() {
        val p = TicketParser.parse(
            """
            TALLER SOL
            08:18 APERTURA
            REVISION             45,00
            TOTAL                45,00 €
            05/11/2026 12:30
            """.trimIndent(),
            today = today
        )
        assertEquals("12:30", p.time.value)
    }

    @Test
    fun `installment phrase labels the verb amount not the last one`() {
        val p = TicketParser.parse(
            "PAGASTE 15,00 EUR EN 3 PLAZOS DE 5,00 EUR",
            today = today
        )
        assertEquals(1500L, p.totalCents.value)
        assertFalse(p.totalCents.inferred)
        assertEquals(true, p.installment.value)
    }

    @Test
    fun `contextual multi amount line picks amount after verb`() {
        val p = TicketParser.parse(
            "TE HAN COBRADO 12,00 EUR DE 60,00 EUR EN 5 PLAZOS",
            today = today
        )
        assertEquals(1200L, p.totalCents.value)
    }

    @Test
    fun `bizum received line labels the amount as confirmed`() {
        val p = TicketParser.parse(
            "MARIA PEREZ\nBizum - Has recibido 25,00 EUR",
            today = today
        )
        assertEquals(2500L, p.totalCents.value)
        assertFalse(p.totalCents.inferred)
        assertEquals("INCOME", p.direction.value)
    }

    @Test
    fun `merchant heuristic is marked inferred not verified`() {
        val p = TicketParser.parse(
            "SUPERMERCADO LUNA\nTOTAL 10,00 €",
            today = today
        )
        assertEquals("SUPERMERCADO LUNA", p.merchant.value)
        assertTrue(p.merchant.inferred)
    }

    @Test
    fun `currency on a different amount line does not attach to the total`() {
        // The labeled amount names its own currency (USD); the EUR on
        // the balance line must NOT be attached to it.
        val p = TicketParser.parse(
            "Saldo disponible 1.500,00 €\nImporte 39,49 USD",
            today = today
        )
        assertEquals(3949L, p.totalCents.value)
        assertEquals("USD", p.currency.value)
        assertEquals(FieldStatus.VALUE, p.currency.status)
    }

    @Test
    fun `single context currency without labeled evidence is inferred`() {
        val p = TicketParser.parse(
            "TIENDA\nTOTAL 39,49\nPAGADO CON TARJETA 39,49 €",
            today = today
        )
        assertEquals(3949L, p.totalCents.value)
        assertEquals("EUR", p.currency.value)
        assertTrue(p.currency.inferred)
    }

    @Test
    fun `conflicting currencies force user choice`() {
        // EUR and USD both appear on amount-bearing lines and the
        // labeled total names neither — ambiguous: must stay UNKNOWN
        // so the review dialog makes the user pick.
        val p = TicketParser.parse(
            "TIENDA\nTOTAL 39,49\n10,00 €\n5,00 $",
            today = today
        )
        assertEquals(3949L, p.totalCents.value)
        assertTrue(p.currency.isUnknown)
        assertNull(p.currency.value)
    }

    @Test
    fun `currency on the labeled total line is direct evidence`() {
        val p = TicketParser.parse(
            "TIENDA\nTOTAL 39,49 USD\nOTRA LINEA 1.500,00 €",
            today = today
        )
        assertEquals("USD", p.currency.value)
        assertEquals(FieldStatus.VALUE, p.currency.status)
    }

    @Test
    fun `currency bound to a different amount on the labeled line stays unknown`() {
        // "TOTAL 39,49 SALDO 1500,00 €": the € is attached to the
        // balance figure, not to the 39,49 total — it must NOT be
        // assigned as confirmed, nor inferred from context it does
        // not support.
        val p = TicketParser.parse(
            "TIENDA\nTOTAL 39,49 SALDO 1500,00 €",
            today = today
        )
        assertEquals(3949L, p.totalCents.value)
        assertEquals(FieldStatus.VALUE, p.totalCents.status)
        assertTrue(p.currency.isUnknown)
        assertNull(p.currency.value)
    }

    @Test
    fun `conflicting labeled totals never silently resolve`() {
        // Two labeled totals with different values are contradictory
        // evidence — the amount AND its currency stay UNKNOWN and the
        // user resolves them in review.
        val p = TicketParser.parse(
            "TIENDA\nTOTAL 39,49 USD\nTOTAL 42,00 EUR",
            today = today
        )
        assertTrue(p.totalCents.isUnknown)
        assertNull(p.totalCents.value)
        assertTrue(p.currency.isUnknown)
        assertNull(p.currency.value)
    }

    @Test
    fun `amount without labeled evidence and without hints keeps honest status`() {
        // No installment hints -> inferred "no", never a confirmed
        // false. Category substring matches are heuristic guesses ->
        // INFERRED, not VALUE.
        val p = TicketParser.parse(
            "TIENDA\nTOTAL 10,00 €",
            categories = listOf("Ocio"),
            today = today
        )
        assertEquals(false, p.installment.value)
        assertTrue(p.installment.inferred)
    }

    private val NL = "\n"

    @Test
    fun `two labeled totals on the same line conflict`() {
        // "TOTAL 39,49 USD TOTAL 42,00 EUR": each TOTAL labels its own
        // amount — contradictory evidence, both fields UNKNOWN.
        val p = TicketParser.parse(
            "TIENDA" + NL + "TOTAL 39,49 USD TOTAL 42,00 EUR",
            today = today
        )
        assertTrue(p.totalCents.isUnknown)
        assertNull(p.totalCents.value)
        assertTrue(p.currency.isUnknown)
        assertNull(p.currency.value)
    }

    @Test
    fun `amount before the label cannot leak its currency onto the total`() {
        // "1500,00 € SALDO TOTAL 39,49 USD": the € binds to the balance
        // figure BEFORE the label — the labeled total keeps its own USD.
        val p = TicketParser.parse(
            "TIENDA" + NL + "1500,00 € SALDO TOTAL 39,49 USD",
            today = today
        )
        assertEquals(3949L, p.totalCents.value)
        assertEquals(FieldStatus.VALUE, p.totalCents.status)
        assertEquals("USD", p.currency.value)
        assertEquals(FieldStatus.VALUE, p.currency.status)
    }

    @Test
    fun `amount before the label without labeled currency stays unknown`() {
        // Same shape but the labeled total names no currency — the
        // balance's € is bound to another figure: UNKNOWN, not inferred.
        val p = TicketParser.parse(
            "TIENDA" + NL + "1500,00 € SALDO TOTAL 39,49",
            today = today
        )
        assertEquals(3949L, p.totalCents.value)
        assertTrue(p.currency.isUnknown)
        assertNull(p.currency.value)
    }

    // ---- Terminal-receipt findings from physical acceptance ----

    @Test
    fun `terminal receipt boilerplate is rejected as merchant`() {
        // Copy legend came first in OCR order and was picked as the
        // merchant; boilerplate must be skipped for the real name.
        val p = TicketParser.parse(
            "COPIA PARA EL ESTABLECIMIENTO" + NL +
                "PARKING PUERTO SUR" + NL +
                "VENTA" + NL +
                "******5,00EUR" + NL +
                "12-12-26 10:32",
            today = today
        )
        assertEquals("PARKING PUERTO SUR", p.merchant.value)
        assertTrue(p.merchant.inferred)
        assertEquals(500L, p.totalCents.value)
        assertEquals(FieldStatus.VALUE, p.totalCents.status)
        assertEquals("EUR", p.currency.value)
        assertEquals(FieldStatus.VALUE, p.currency.status)
        assertEquals("2026-12-12", p.date.value)
        assertTrue(p.date.inferred) // 2-digit year — honestly inferred
        assertEquals("10:32", p.time.value)
    }

    @Test
    fun `masked terminal total without a label is labeled evidence`() {
        val p = TicketParser.parse(
            "COMERCIO SUR" + NL + "******5,00EUR",
            today = today
        )
        assertEquals(500L, p.totalCents.value)
        assertEquals(FieldStatus.VALUE, p.totalCents.status)
        assertEquals("EUR", p.currency.value)
    }

    @Test
    fun `masked amount keeps its attached currency code`() {
        val p = TicketParser.parse(
            "COMERCIO SUR" + NL + "******5,00USD",
            today = today
        )
        assertEquals(500L, p.totalCents.value)
        assertEquals("USD", p.currency.value)
    }

    @Test
    fun `label and amount on separate lines still extract the total`() {
        // ML Kit splits "TOTAL        39,49 EUR" into two lines —
        // the label-only line labels the next amount line.
        val p = TicketParser.parse(
            "SUPERMERCADO EJEMPLO S.L." + NL +
                "PAN BARRA 1,10" + NL +
                "LECHE 1,35" + NL +
                "TOTAL" + NL +
                "39,49 EUR" + NL +
                "TARJETA" + NL +
                "39,49",
            today = today
        )
        assertEquals(3949L, p.totalCents.value)
        assertEquals(FieldStatus.VALUE, p.totalCents.status)
        assertEquals("EUR", p.currency.value)
        assertEquals(FieldStatus.VALUE, p.currency.status)
    }

    @Test
    fun `separated labels with different amounts stay unknown`() {
        // TOTAL and IMPORTE naming different figures on following
        // lines is genuinely ambiguous — never pick one.
        val p = TicketParser.parse(
            "TIENDA" + NL +
                "TOTAL" + NL +
                "39,49 EUR" + NL +
                "IMPORTE" + NL +
                "42,00 EUR",
            today = today
        )
        assertTrue(p.totalCents.isUnknown)
        assertNull(p.totalCents.value)
        assertTrue(p.currency.isUnknown)
        assertNull(p.currency.value)
    }

    @Test
    fun `conflicting masked totals stay unknown`() {
        val p = TicketParser.parse(
            "TIENDA" + NL +
                "******5,00EUR" + NL +
                "******7,00EUR",
            today = today
        )
        assertTrue(p.totalCents.isUnknown)
        assertNull(p.totalCents.value)
    }

    @Test
    fun `card and terminal metadata lines are not merchant`() {
        val p = TicketParser.parse(
            "NIF B12345678" + NL +
                "VISA DEBIT" + NL +
                "AID A0000000031010" + NL +
                "MERCADO SUR" + NL +
                "TOTAL" + NL +
                "5,00 EUR",
            today = today
        )
        assertEquals("MERCADO SUR", p.merchant.value)
    }

    @Test
    fun `boilerplate only receipt leaves merchant unknown`() {
        val p = TicketParser.parse(
            "COPIA PARA EL ESTABLECIMIENTO" + NL +
                "DUPLICADO" + NL +
                "TOTAL" + NL +
                "5,00 EUR",
            today = today
        )
        assertTrue(p.merchant.isUnknown)
        assertNull(p.merchant.value)
        assertEquals(500L, p.totalCents.value)
    }

    @Test
    fun `acquirer header and account fields are not merchant`() {
        // TPV receipts print the acquiring bank as a header plus
        // account fields ("CCA: <bank>") — neither is the merchant.
        val p = TicketParser.parse(
            "SANTANDER" + NL +
                "CCA: SANTANDER" + NL +
                "PARKING PUERTO SUR" + NL +
                "VENTA" + NL +
                "******5,00EUR" + NL +
                "12-12-26 10:32",
            today = today
        )
        assertEquals("PARKING PUERTO SUR", p.merchant.value)
        assertTrue(p.merchant.inferred)
        assertEquals(500L, p.totalCents.value)
        assertEquals("EUR", p.currency.value)
        assertEquals("2026-12-12", p.date.value)
    }

    @Test
    fun `issuer word boundary does not reject merchant substrings`() {
        // "ING" the bank must be a standalone word — a merchant whose
        // name merely contains those letters survives.
        val p = TicketParser.parse(
            "ING" + NL +
                "TALLER PARKING" + NL +
                "TOTAL 5,00 EUR",
            today = today
        )
        assertEquals("TALLER PARKING", p.merchant.value)
    }

    @Test
    fun `pending label cannot cross an unrelated line`() {
        // "TOTAL" / "SALDO DISPONIBLE" / "1500,00 EUR": the label
        // only reaches the immediately following line — the balance
        // must not become the confirmed total.
        val p = TicketParser.parse(
            "TIENDA" + NL +
                "TOTAL" + NL +
                "SALDO DISPONIBLE" + NL +
                "1500,00 EUR",
            today = today
        )
        assertTrue(p.totalCents.isUnknown)
        assertNull(p.totalCents.value)
    }

    @Test
    fun `signature legend and acquirer lines lose to the merchant`() {
        // Physical receipt shape: acquirer header, account field and
        // "signature not required" legend precede the real name.
        val p = TicketParser.parse(
            "SANTANDER" + NL +
                "CCA: SANTANDER" + NL +
                "FIRMA NO NECESARIA" + NL +
                "PARKING PUERTO SUR" + NL +
                "VENTA" + NL +
                "******5,00EUR" + NL +
                "12-12-26 10:32",
            today = today
        )
        assertEquals("PARKING PUERTO SUR", p.merchant.value)
    }

    @Test
    fun `multi word merchant outranks a single clean word`() {
        // OCR order is not visual order: a lone clean word surfacing
        // first must lose to the more credible multi-word name.
        val p = TicketParser.parse(
            "KIOSKO" + NL +
                "PARKING PUERTO SUR" + NL +
                "TOTAL 5,00 EUR",
            today = today
        )
        assertEquals("PARKING PUERTO SUR", p.merchant.value)
    }

    @Test
    fun `ocr mangled legend loses to a clean name`() {
        // Digit noise and case-breaks mark an OCR-garbled line that
        // survives the reject lists; a clean name still scores higher.
        val p = TicketParser.parse(
            "C0MPROBANTE ERR0R" + NL +
                "PANADERIA DEL SUR" + NL +
                "TOTAL 5,00 EUR",
            today = today
        )
        assertEquals("PANADERIA DEL SUR", p.merchant.value)
    }

    @Test
    fun `pending label still pairs with the immediate next line`() {
        // Regression guard: the valid split case keeps working.
        val p = TicketParser.parse(
            "TIENDA" + NL +
                "TOTAL" + NL +
                "39,49 EUR",
            today = today
        )
        assertEquals(3949L, p.totalCents.value)
        assertEquals("EUR", p.currency.value)
    }

    @Test
    fun `merchant survives an OCR line order that is bottom up`() {
        // Observed on a rotated photo of a real TPV ticket: ML Kit
        // returned the blocks bottom-up and the name sat at index 19
        // of 25 — outside any fixed head window. All lines must be
        // considered and the most name-like survivor must win.
        val p = TicketParser.parse(
            "DUPLICADO" + NL +
                "AID: A0000000031010" + NL +
                "FIRMA NO NECESARIA" + NL +
                "VERIF.EN DISPOSITIV" + NL +
                "******5,00EUR" + NL +
                "16-12-26 10:32" + NL +
                "VENTA" + NL +
                "AUT:137072" + NL +
                "REF:991971540497" + NL +
                "EURO6000 - BANCO: 2080" + NL +
                "VISA" + NL +
                "ADEJE" + NL +
                "PARKING PUERTO SUR" + NL +
                "CCA: SANTANDER" + NL +
                "SANTANDER",
            today = today
        )
        assertEquals("PARKING PUERTO SUR", p.merchant.value)
        assertTrue(p.merchant.inferred)
        assertEquals(500L, p.totalCents.value)
        assertEquals("EUR", p.currency.value)
    }

    @Test
    fun `product description with price on next line is not the merchant`() {
        // Supermarket layout: a single-word merchant in the header
        // competes with longer product descriptions whose prices sit
        // on their own lines — the description must not outscore it.
        val p = TicketParser.parse(
            "VERDULERIA" + NL +
                "TOMATE PERA SUELTO" + NL +
                "1,25" + NL +
                "PAN BARRA" + NL +
                "0,60" + NL +
                "TOTAL 1,85",
            today = today
        )
        assertEquals("VERDULERIA", p.merchant.value)
        assertEquals(185L, p.totalCents.value)
    }

    @Test
    fun `long street address does not outscore a short name`() {
        // Header addresses are multi-word and score well — they are
        // where the shop is, never what it is called.
        val p = TicketParser.parse(
            "FRUTERIA SOL" + NL +
                "AV DE LA CONSTITUCION 45" + NL +
                "TOTAL 3,40",
            today = today
        )
        assertEquals("FRUTERIA SOL", p.merchant.value)
    }

    @Test
    fun `standalone price matching the labeled total keeps the merchant`() {
        // "COLMADO" / "4,25" / "TOTAL 4,25 EUR": the bare price IS the
        // total, not a product price — the line above must not be
        // discarded solely because a standalone price follows.
        val p = TicketParser.parse(
            "COLMADO" + NL +
                "4,25" + NL +
                "TOTAL 4,25 EUR",
            today = today
        )
        assertEquals("COLMADO", p.merchant.value)
        assertTrue(p.merchant.inferred)
        assertEquals(425L, p.totalCents.value)
    }

    @Test
    fun `product rejection survives a split labeled total`() {
        // Guard: a bare price that is NOT the labeled total keeps the
        // product-line rejection even when the label sits on its own
        // line ("TOTAL" / "1,60").
        val p = TicketParser.parse(
            "COLMADO" + NL +
                "LECHE ENTERA BRICK" + NL +
                "1,10" + NL +
                "PAN" + NL +
                "0,50" + NL +
                "TOTAL" + NL +
                "1,60",
            today = today
        )
        assertEquals("COLMADO", p.merchant.value)
        assertEquals(160L, p.totalCents.value)
    }

    @Test
    fun `bare price matching a split labeled total keeps the merchant`() {
        // "COLMADO" / "4,25" / "TOTAL" / "4,25 EUR": the bare price is
        // labeled by the pending "TOTAL" — the line above must not be
        // discarded solely because a standalone price follows.
        val p = TicketParser.parse(
            "COLMADO" + NL +
                "4,25" + NL +
                "TOTAL" + NL +
                "4,25 EUR",
            today = today
        )
        assertEquals("COLMADO", p.merchant.value)
        assertTrue(p.merchant.inferred)
        assertEquals(425L, p.totalCents.value)
        assertEquals("EUR", p.currency.value)
    }
}
