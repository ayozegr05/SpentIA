package com.spentia.app.scanbench

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketScorerTest {

    private val today = LocalDate.of(2026, 12, 14)

    @Test
    fun `merchant normalization strips accents case and legal suffix`() {
        assertEquals(
            "supermercado luna",
            TicketScorer.normalizeMerchant("  SUPERMERCADO  Lúna S.A. ")
        )
        assertEquals("taller 2000 auto", TicketScorer.normalizeMerchant("TALLER 2000 AUTO S.L."))
    }

    @Test
    fun `date normalization applies explicit century rule`() {
        assertEquals("2026-06-15", TicketScorer.normalizeDate("15/06/26", today))
        assertEquals("1999-01-03", TicketScorer.normalizeDate("03/01/99", today))
        assertEquals("2026-03-12", TicketScorer.normalizeDate("2026-03-12", today))
    }

    @Test
    fun `approx merchant reported separately not counted as hit`() {
        val res = TicketScorer.scoreCase(
            BenchCase(
                "c", "x",
                ExpectedFields(merchant = "MERCADONA")
            ),
            ParsedTicket(merchant = BenchField.of("MERCADNOA"))
        )
        assertEquals(FieldOutcome.APPROX, res.fields[0].outcome)
    }

    @Test
    fun `exact normalized merchant is a hit`() {
        val res = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(merchant = "Mercadona S.A.")),
            ParsedTicket(merchant = BenchField.of("MERCADONA S.A."))
        )
        assertEquals(FieldOutcome.HIT, res.fields[0].outcome)
    }

    @Test
    fun `expected null plus unknown is correct unknown`() {
        val res = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(date = null)),
            ParsedTicket(date = BenchField.unknown())
        )
        val f = res.fields.first { it.field == "date" }
        assertEquals(FieldOutcome.CORRECT_UNKNOWN, f.outcome)
    }

    @Test
    fun `expected null plus value is wrong value invented`() {
        val res = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(totalCents = null)),
            ParsedTicket(totalCents = BenchField.of(100L))
        )
        val f = res.fields.first { it.field == "totalCents" }
        assertEquals(FieldOutcome.WRONG_VALUE, f.outcome)
    }

    @Test
    fun `expected value plus unknown is miss unknown`() {
        val res = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(totalCents = 4320L)),
            ParsedTicket(totalCents = BenchField.unknown())
        )
        val f = res.fields.first { it.field == "totalCents" }
        assertEquals(FieldOutcome.MISS_UNKNOWN, f.outcome)
    }

    @Test
    fun `full corpus parser only benchmark`() {
        val cases = BenchCorpus.cases(today)
        assertEquals(13, cases.size)
        val results = cases.map {
            TicketScorer.scoreCase(it, TicketParser.parse(it.ocrText, it.categories, today))
        }
        val stats = TicketScorer.scoreAll(results)
        assertTrue(stats.isNotEmpty())
        val wrongValues = results.flatMap { it.fields }.count {
            it.outcome == FieldOutcome.WRONG_VALUE
        }
        assertEquals(0, wrongValues)
    }
}
