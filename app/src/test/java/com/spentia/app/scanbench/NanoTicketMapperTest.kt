package com.spentia.app.scanbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NanoTicketMapperTest {

    @Test
    fun `full json maps every field`() {
        val raw = """
            {"merchant": "SUPERMERCADO LUNA S.A.", "total": 43.20,
             "currency": "EUR", "date": "2025-03-12", "time": "18:45",
             "category": "Alimentación", "payMethod": "tarjeta",
             "direction": "EXPENSE", "installment": false}
        """.trimIndent()
        val r = NanoTicketMapper.toParsedTicket(raw)
        assertTrue(r is NanoTicketMapper.Result.Parsed)
        val t = (r as NanoTicketMapper.Result.Parsed).ticket
        assertEquals("SUPERMERCADO LUNA S.A.", t.merchant.value)
        assertEquals(4320L, t.totalCents.value)
        assertEquals("EUR", t.currency.value)
        assertEquals("2025-03-12", t.date.value)
        assertEquals("18:45", t.time.value)
        assertEquals("EXPENSE", t.direction.value)
        assertEquals(false, t.installment.value)
    }

    @Test
    fun `null fields become unknown`() {
        val r = NanoTicketMapper.toParsedTicket(
            """{"merchant": null, "total": null, "currency": "EUR",
               "direction": "EXPENSE"}"""
        ) as NanoTicketMapper.Result.Parsed
        assertTrue(r.ticket.merchant.isUnknown)
        assertTrue(r.ticket.totalCents.isUnknown)
        assertEquals("EUR", r.ticket.currency.value)
        assertTrue(r.ticket.date.isUnknown)
    }

    @Test
    fun `empty response is invalid`() {
        val r = NanoTicketMapper.toParsedTicket("")
        assertTrue(r is NanoTicketMapper.Result.Invalid)
    }

    @Test
    fun `non json response is invalid`() {
        val r = NanoTicketMapper.toParsedTicket("I cannot read this receipt")
        assertTrue(r is NanoTicketMapper.Result.Invalid)
    }

    @Test
    fun `truncated json is invalid`() {
        val r = NanoTicketMapper.toParsedTicket("""{"merchant": "X", "total": 4""")
        assertTrue(r is NanoTicketMapper.Result.Invalid)
    }

    @Test
    fun `markdown fenced json still parses`() {
        val r = NanoTicketMapper.toParsedTicket(
            "```json\n{\"merchant\": \"SHOP\", \"total\": 1.5}\n```"
        )
        assertTrue(r is NanoTicketMapper.Result.Parsed)
        assertEquals("SHOP", (r as NanoTicketMapper.Result.Parsed).ticket.merchant.value)
    }
}
