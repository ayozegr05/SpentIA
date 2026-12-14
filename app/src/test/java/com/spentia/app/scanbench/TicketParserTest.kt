package com.spentia.app.scanbench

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
    fun `no amounts yields unknown total`() {
        val p = TicketParser.parse("FLORISTERIA VERDE\nRAMO SURTIDO\nGRACIAS", today = today)
        assertTrue(p.totalCents.isUnknown)
    }
}
