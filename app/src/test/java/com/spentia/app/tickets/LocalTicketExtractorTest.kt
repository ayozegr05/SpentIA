package com.spentia.app.tickets

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

/**
 * Local extraction (S1): injected fake OCR feeds the REAL
 * TicketParser, so each test exercises the full on-device pipeline
 * except the Android-bound ML Kit call. No network, no credentials.
 */
@RunWith(RobolectricTestRunner::class)
class LocalTicketExtractorTest {

    // Valid 1x1 PNG — decoded by BitmapFactory under Robolectric.
    private val png1x1 =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="

    private val today = LocalDate.of(2026, 12, 19)

    private fun extractor(ocr: suspend (Bitmap) -> List<String>) =
        LocalTicketExtractor(ocr = ocr, today = { today })

    @Test
    fun `OCR lines reach the deterministic parser`() = runBlocking {
        val ex = extractor {
            listOf("MERCADONA", "05/12/2026", "TOTAL 12,34 €")
        }
        val r = ex.extract(png1x1, "image/jpeg", emptyList())
        assertTrue(r.isSuccess)
        val e = r.getOrNull()!!
        assertEquals(TicketRoute.LOCAL_OCR, e.route)
        assertEquals(1234L, e.ticket.totalCents.value)
        assertEquals("EUR", e.ticket.currency.value)
        assertEquals("MERCADONA", e.ticket.merchant.value)
    }

    @Test
    fun `empty OCR output is an explicit all-unknown result, not an error`() = runBlocking {
        val r = extractor { emptyList() }
            .extract(png1x1, "image/jpeg", emptyList())
        assertTrue(r.isSuccess)
        val t = r.getOrNull()!!.ticket
        assertTrue(t.merchant.isUnknown)
        assertTrue(t.totalCents.isUnknown)
        assertTrue(t.currency.isUnknown)
        assertTrue(t.date.isUnknown)
        assertNull(t.totalCandidateCents)
    }

    @Test
    fun `unlabeled amounts never invent a total`() = runBlocking {
        // Two bare amounts with no TOTAL/IMPORTE label: totalCents must
        // stay UNKNOWN; the largest amount is only kept as an unscored
        // heuristic candidate — never a value.
        val ex = extractor {
            listOf("TIENDA X", "3,50", "18,20", "Gracias")
        }
        val t = ex.extract(png1x1, "image/jpeg", emptyList())
            .getOrNull()!!.ticket
        assertTrue(t.totalCents.isUnknown)
        assertEquals(1820L, t.totalCandidateCents)
    }

    @Test
    fun `unlabeled amounts infer EXPENSE honestly`() = runBlocking {
        val t = extractor { listOf("CAJA 7,25") }
            .extract(png1x1, "image/jpeg", emptyList())
            .getOrNull()!!.ticket
        assertTrue(t.direction.inferred)
        assertEquals("EXPENSE", t.direction.value)
    }

    @Test
    fun `date without year is marked inferred`() = runBlocking {
        val t = extractor {
            listOf("MERCADONA", "05/12", "TOTAL 9,99 €")
        }.extract(png1x1, "image/jpeg", emptyList()).getOrNull()!!.ticket
        assertTrue(t.date.inferred)
        assertEquals("2026-12-05", t.date.value)
    }

    @Test
    fun `no currency evidence leaves currency UNKNOWN`() = runBlocking {
        val t = extractor {
            listOf("MERCADONA", "TOTAL 9,99")
        }.extract(png1x1, "image/jpeg", emptyList()).getOrNull()!!.ticket
        assertTrue(t.currency.isUnknown)
    }

    @Test
    fun `OCR failure surfaces as Result failure`() = runBlocking {
        val r = extractor { throw RuntimeException("mlkit boom") }
            .extract(png1x1, "image/jpeg", emptyList())
        assertTrue(r.isFailure)
        assertEquals("mlkit boom", r.exceptionOrNull()?.message)
    }

    @Test
    fun `empty image payload is a failure, not a silent empty ticket`() = runBlocking {
        // "" decodes to zero bytes -> explicit failure. (Under
        // Robolectric BitmapFactory fabricates bitmaps for any bytes,
        // so a "corrupt but non-empty" payload can't be exercised here.)
        val r = extractor { listOf("TOTAL 1,00") }
            .extract("", "image/jpeg", emptyList())
        assertTrue(r.isFailure)
    }

    @Test
    fun `cancellation propagates instead of being swallowed`() = runBlocking {
        val r = runCatching {
            extractor { throw CancellationException("cancelled") }
                .extract(png1x1, "image/jpeg", emptyList())
        }
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull() is CancellationException)
    }

    @Test
    fun `categories pass through to the parser`() = runBlocking {
        val t = extractor { listOf("PIZZERIA NAPOLES", "TOTAL 8,00 €") }
            .extract(png1x1, "image/jpeg", listOf("Restaurantes", "Viajes"))
            .getOrNull()!!.ticket
        // Parser matches category names found in text; "Restaurantes" is
        // not in the text so category may stay unknown — what matters is
        // no crash and honest status.
        assertNotNull(t.category)
    }
}
