package com.spentia.app.scanbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NanoTicketMapperTest {

    private fun fullJson(vararg overrides: String): String {
        val base = mutableMapOf(
            "merchant" to "\"SHOP\"",
            "total" to "43.20",
            "currency" to "\"EUR\"",
            "date" to "\"2025-03-12\"",
            "time" to "\"18:45\"",
            "category" to "null",
            "payMethod" to "null",
            "direction" to "\"EXPENSE\"",
            "installment" to "false"
        )
        overrides.forEach { o ->
            val k = o.substringBefore('=')
            base[k] = o.substringAfter('=')
        }
        return base.entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" }
    }

    @Test
    fun `full json maps every field`() {
        val raw = fullJson(
            "merchant=\"SUPERMERCADO LUNA S.A.\"",
            "category=\"Alimentación\"",
            "payMethod=\"tarjeta\""
        )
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
    fun `null fields are allowed and become unknown`() {
        val r = NanoTicketMapper.toParsedTicket(
            fullJson("merchant=null", "total=null", "date=null", "time=null")
        )
        assertTrue(r is NanoTicketMapper.Result.Parsed)
        val t = (r as NanoTicketMapper.Result.Parsed).ticket
        assertTrue(t.merchant.isUnknown)
        assertTrue(t.totalCents.isUnknown)
        assertTrue(t.date.isUnknown)
        assertTrue(t.time.isUnknown)
        assertEquals("EUR", t.currency.value)
    }

    @Test
    fun `missing key is invalid`() {
        val raw = """{"merchant":"SHOP","total":43.20,"currency":"EUR",
            |"date":"2025-03-12","time":"18:45","category":null,
            |"payMethod":null,"direction":"EXPENSE"}""".trimMargin()
        val r = NanoTicketMapper.toParsedTicket(raw)
        assertTrue(r is NanoTicketMapper.Result.Invalid)
        assertTrue(
            (r as NanoTicketMapper.Result.Invalid).reason.contains("installment")
        )
    }

    @Test
    fun `wrong types are invalid not unknown`() {
        listOf(
            fullJson("total=\"abc\""),
            fullJson("installment=\"yes\""),
            fullJson("merchant=123"),
            fullJson("direction=1")
        ).forEach {
            assertTrue(
                it,
                NanoTicketMapper.toParsedTicket(it) is NanoTicketMapper.Result.Invalid
            )
        }
    }

    @Test
    fun `out of enum values are invalid`() {
        listOf(
            fullJson("currency=\"XXX\""),
            fullJson("direction=\"REFUND\"")
        ).forEach {
            assertTrue(
                it,
                NanoTicketMapper.toParsedTicket(it) is NanoTicketMapper.Result.Invalid
            )
        }
    }

    @Test
    fun `malformed formats are invalid`() {
        listOf(
            fullJson("date=\"12/03/2025\""),
            fullJson("time=\"9pm\"")
        ).forEach {
            assertTrue(
                it,
                NanoTicketMapper.toParsedTicket(it) is NanoTicketMapper.Result.Invalid
            )
        }
    }

    @Test
    fun `empty response is invalid`() {
        assertTrue(NanoTicketMapper.toParsedTicket("") is NanoTicketMapper.Result.Invalid)
    }

    @Test
    fun `non json response is invalid`() {
        assertTrue(
            NanoTicketMapper.toParsedTicket("I cannot read this receipt")
                is NanoTicketMapper.Result.Invalid
        )
    }

    @Test
    fun `truncated json is invalid`() {
        assertTrue(
            NanoTicketMapper.toParsedTicket("""{"merchant": "X", "total": 4""")
                is NanoTicketMapper.Result.Invalid
        )
    }

    @Test
    fun `markdown fenced json still parses`() {
        val r = NanoTicketMapper.toParsedTicket("```json\n${fullJson()}\n```")
        assertTrue(r is NanoTicketMapper.Result.Parsed)
    }

    @Test
    fun `extra keys are tolerated`() {
        val raw = fullJson().dropLast(1) + ",\"confidence\":0.9}"
        val r = NanoTicketMapper.toParsedTicket(raw)
        assertTrue(r is NanoTicketMapper.Result.Parsed)
    }
}
