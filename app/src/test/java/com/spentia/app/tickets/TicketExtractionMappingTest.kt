package com.spentia.app.tickets

import com.google.gson.Gson
import com.spentia.app.data.repository.GeminiRepository.TicketAnalysis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cloud result → shared model mapping (S2). Non-null fields are
 * directly extracted (VALUE); absent fields are UNKNOWN — nothing is
 * invented. The Double total becomes cents for DISPLAY only: the
 * confirm dialog re-parses the user-edited text through MoneyParser
 * before anything is persisted (MON-01).
 */
class TicketExtractionMappingTest {

    @Test
    fun `present fields are marked VALUE`() {
        val t = TicketAnalysis(
            merchant = "Mercadona",
            total = 12.34,
            currency = "EUR",
            date = "2026-12-05",
            time = "18:30",
            category = "Comida",
            payMethod = "paypal",
            direction = "EXPENSE",
            installment = true,
            modelUsed = "gemini-x"
        ).toParsedTicket()
        assertEquals(FieldStatus.VALUE, t.merchant.status)
        assertEquals("Mercadona", t.merchant.value)
        assertEquals(1234L, t.totalCents.value)
        assertEquals(FieldStatus.VALUE, t.totalCents.status)
        assertEquals("EUR", t.currency.value)
        assertEquals("2026-12-05", t.date.value)
        assertEquals("18:30", t.time.value)
        assertEquals("Comida", t.category.value)
        assertEquals("paypal", t.payMethod.value)
        assertEquals("EXPENSE", t.direction.value)
        assertEquals(true, t.installment.value)
    }

    @Test
    fun `absent currency in a real Gson response stays UNKNOWN`() {
        // Gson instantiates data classes bypassing constructors, so a
        // JSON field missing in the model response lands as null — the
        // "EUR" default never applies and the currency gate forces the
        // user to choose (FX-01).
        val analysis = Gson().fromJson(
            """{"merchant":"Tienda","total":12.5,"direction":"EXPENSE"}""",
            TicketAnalysis::class.java
        )
        assertNull(analysis.currency)
        val t = analysis.toParsedTicket()
        assertTrue(t.currency.isUnknown)
        assertNull(t.currency.value)
    }

    @Test
    fun `absent fields are UNKNOWN`() {
        // currency = null explícito: el default "EUR" del data class
        // solo aplica en construcción programática — Gson (respuesta
        // real del modelo) deja null el campo ausente.
        val t = TicketAnalysis(merchant = "Solo comercio", currency = null)
            .toParsedTicket()
        assertTrue(t.totalCents.isUnknown)
        assertTrue(t.currency.isUnknown)
        assertTrue(t.date.isUnknown)
        assertTrue(t.time.isUnknown)
        assertTrue(t.category.isUnknown)
        assertTrue(t.payMethod.isUnknown)
        assertTrue(t.direction.isUnknown)
        assertTrue(t.installment.isUnknown)
        assertNull(t.totalCandidateCents)
    }

    @Test
    fun `unusual currency codes pass through untouched`() {
        // CHF etc. stay as the raw code — the dialog refuses to
        // preselect anything outside EUR/USD/GBP (FX-01 gate), so an
        // unrecognized code lands on the "choose currency" prompt.
        val t = TicketAnalysis(currency = "CHF", total = 5.0).toParsedTicket()
        assertEquals("CHF", t.currency.value)
        assertEquals(FieldStatus.VALUE, t.currency.status)
    }

    @Test
    fun `decimal total converts to cents for display`() {
        // 0.1+0.2 style floats: the cents value is only a prefill for
        // the editable amount field — MoneyParser re-parses user text
        // on save, so exactness at persistence is unchanged (MON-01).
        assertEquals(999L, TicketAnalysis(total = 9.99).toParsedTicket().totalCents.value)
        assertEquals(123456L, TicketAnalysis(total = 1234.56).toParsedTicket().totalCents.value)
        assertEquals(50L, TicketAnalysis(total = 0.50).toParsedTicket().totalCents.value)
    }

    @Test
    fun `fractional-cent cloud totals are rejected not rounded`() {
        // 12.345 would silently round to 1234 or 1235 — corrupting a
        // financial amount. Invalid precision -> UNKNOWN, user types it.
        assertTrue(TicketAnalysis(total = 12.345).toParsedTicket().totalCents.isUnknown)
        assertTrue(TicketAnalysis(total = 0.001).toParsedTicket().totalCents.isUnknown)
    }

    @Test
    fun `invalid cloud totals are rejected`() {
        listOf(-5.0, Double.NaN, Double.POSITIVE_INFINITY, 2_000_000.0)
            .forEach { bad ->
                assertTrue(
                    "total=$bad",
                    TicketAnalysis(total = bad).toParsedTicket().totalCents.isUnknown
                )
            }
    }

    @Test
    fun `whole-cent cloud totals still map`() {
        assertEquals(1234L, TicketAnalysis(total = 12.34).toParsedTicket().totalCents.value)
        assertEquals(0L, TicketAnalysis(total = 0.0).toParsedTicket().totalCents.value)
        assertEquals(99999999L, TicketAnalysis(total = 999999.99).toParsedTicket().totalCents.value)
    }
}
