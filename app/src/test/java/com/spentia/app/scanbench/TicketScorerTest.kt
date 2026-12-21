package com.spentia.app.scanbench

import com.spentia.app.tickets.ParsedTicket
import com.spentia.app.tickets.TicketDocument
import com.spentia.app.tickets.TicketField
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketScorerTest {

    private val today = LocalDate.of(2026, 12, 14)

    private fun field(res: CaseResult, name: String) =
        res.fields.first { it.field == name }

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
            ParsedTicket(merchant = TicketField.of("MERCADNOA"))
        )
        assertEquals(FieldOutcome.APPROX, field(res, "merchant").outcome)
    }

    @Test
    fun `exact normalized merchant is a hit`() {
        val res = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(merchant = "Mercadona S.A.")),
            ParsedTicket(merchant = TicketField.of("MERCADONA S.A."))
        )
        assertEquals(FieldOutcome.HIT, field(res, "merchant").outcome)
    }

    @Test
    fun `expected null plus unknown is correct abstention`() {
        val res = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(date = null)),
            ParsedTicket(date = TicketField.unknown())
        )
        assertEquals(FieldOutcome.CORRECT_UNKNOWN, field(res, "date").outcome)
    }

    @Test
    fun `expected null plus value is unsupported`() {
        val res = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(totalCents = null)),
            ParsedTicket(totalCents = TicketField.of(100L))
        )
        assertEquals(FieldOutcome.UNSUPPORTED, field(res, "totalCents").outcome)
    }

    @Test
    fun `expected null plus inferred is reported as inferred`() {
        val res = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(totalCents = null)),
            ParsedTicket(totalCents = TicketField.inferred(340L))
        )
        val f = field(res, "totalCents")
        assertEquals(FieldOutcome.INFERRED, f.outcome)
        assertTrue(f.inferred)
    }

    @Test
    fun `expected value plus unknown is missed extraction`() {
        val res = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(totalCents = 4320L)),
            ParsedTicket(totalCents = TicketField.unknown())
        )
        assertEquals(FieldOutcome.MISS, field(res, "totalCents").outcome)
    }

    @Test
    fun `expected value plus wrong actual is incorrect extraction`() {
        val res = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(totalCents = 4320L)),
            ParsedTicket(totalCents = TicketField.of(1000L))
        )
        assertEquals(FieldOutcome.WRONG_VALUE, field(res, "totalCents").outcome)
    }

    @Test
    fun `inferred correct value hits but tallies separately`() {
        val res = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(totalCents = 340L)),
            ParsedTicket(totalCents = TicketField.inferred(340L))
        )
        val f = field(res, "totalCents")
        assertEquals(FieldOutcome.HIT, f.outcome)
        assertTrue(f.inferred)
        val stats = TicketScorer.scoreAll(listOf(res))
        assertEquals(0, stats["totalCents"]!!.hits)
        assertEquals(1, stats["totalCents"]!!.inferredHits)
    }

    @Test
    fun `inferred wrong value stays an error`() {
        val res = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(totalCents = 340L)),
            ParsedTicket(totalCents = TicketField.inferred(999L))
        )
        val f = field(res, "totalCents")
        assertEquals(FieldOutcome.WRONG_VALUE, f.outcome)
        assertTrue(f.inferred)
        val stats = TicketScorer.scoreAll(listOf(res))
        assertEquals(1, stats["totalCents"]!!.wrongValues)
    }

    @Test
    fun `unprocessed cases do not pollute field stats`() {
        val completed = TicketScorer.scoreCase(
            BenchCase("c", "x", ExpectedFields(totalCents = 100L)),
            ParsedTicket(totalCents = TicketField.of(100L))
        )
        val skipped = TicketScorer.unprocessed(
            "nano_case", CaseStatus.UNAVAILABLE, "UNAVAILABLE"
        )
        val stats = TicketScorer.scoreAll(listOf(completed, skipped))
        assertEquals(1, stats["totalCents"]!!.hits)
        assertEquals(1, stats["totalCents"]!!.total)
    }

    @Test
    fun `full corpus parser only benchmark`() {
        val cases = BenchCorpus.cases(today)
        assertEquals(26, cases.size)
        val results = cases.map {
            TicketScorer.scoreCase(
                it,
                TicketDocument.parse(it.ocrText, it.categories, today)
            )
        }
        val stats = TicketScorer.scoreAll(results)
        assertTrue(stats.isNotEmpty())
        val wrongValues = results.flatMap { it.fields }.count {
            it.outcome == FieldOutcome.WRONG_VALUE
        }
        assertEquals(0, wrongValues)
    }
}
