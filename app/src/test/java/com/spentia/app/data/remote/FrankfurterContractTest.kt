package com.spentia.app.data.remote

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FX-01 audit r1 — contract regression tests against the REAL
 * Frankfurter v2 response shape: a JSON array of rate objects.
 * Fixtures below are verbatim captures of the provider's actual
 * response format for /v2/rates (synthetic parameters only).
 */
class FrankfurterContractTest {

    private val gson = Gson()
    private val listType =
        object : TypeToken<List<FrankfurterApi.RateEntry>>() {}.type

    private fun parse(json: String): List<FrankfurterApi.RateEntry> =
        gson.fromJson(json, listType)

    @Test
    fun `real dated response parses to both quotes`() {
        // Verbatim shape: GET /v2/rates?base=EUR&quotes=USD,GBP&date=...
        val json = """[
            {"date":"2026-12-11","base":"EUR","quote":"GBP","rate":0.83505},
            {"date":"2026-12-11","base":"EUR","quote":"USD","rate":1.082}
        ]"""
        val r = parse(json).toFetchResult()
        assertEquals("2026-12-11", r.effectiveDate)
        assertEquals(1.082, r.rates["USD"]!!, 1e-9)
        assertEquals(0.83505, r.rates["GBP"]!!, 1e-9)
    }

    @Test
    fun `latest response is the same array without a date param`() {
        // GET /v2/rates?base=EUR&quotes=USD,GBP (no date) — the latest
        // ECB publication.
        val json = """[
            {"date":"2026-12-18","base":"EUR","quote":"GBP","rate":0.83648},
            {"date":"2026-12-18","base":"EUR","quote":"USD","rate":1.0704}
        ]"""
        val r = parse(json).toFetchResult()
        assertEquals("2026-12-18", r.effectiveDate)
        assertEquals(2, r.rates.size)
    }

    @Test
    fun `mixed observation dates are rejected atomically`() {
        // Audit r3: one quote effective on the requested date, another
        // later — picking the earliest would silently persist GBP under
        // USD's date. One ECB publication carries ONE observation date;
        // a mixed response is incoherent and fails whole.
        val json = """[
            {"date":"2026-12-11","base":"EUR","quote":"USD","rate":1.08},
            {"date":"2026-12-12","base":"EUR","quote":"GBP","rate":0.83}
        ]"""
        assertThrows(IllegalStateException::class.java) {
            parse(json).toFetchResult()
        }
    }

    @Test
    fun `non-EUR base is rejected`() {
        val json = """[{"date":"2026-12-11","base":"USD","quote":"GBP","rate":0.8}]"""
        assertThrows(IllegalStateException::class.java) {
            parse(json).toFetchResult()
        }
    }

    @Test
    fun `unsupported quote is rejected`() {
        val json = """[{"date":"2026-12-11","base":"EUR","quote":"JPY","rate":160.0}]"""
        assertThrows(IllegalStateException::class.java) {
            parse(json).toFetchResult()
        }
    }

    @Test
    fun `duplicate quote entries are rejected`() {
        val json = """[
            {"date":"2026-12-11","base":"EUR","quote":"USD","rate":1.08},
            {"date":"2026-12-11","base":"EUR","quote":"USD","rate":1.09}
        ]"""
        assertThrows(IllegalStateException::class.java) {
            parse(json).toFetchResult()
        }
    }

    @Test
    fun `malformed entries fail the whole response`() {
        listOf(
            """[{"date":"11-12-2026","base":"EUR","quote":"USD","rate":1.08}]""",  // bad date
            """[{"date":"2026-12-11","base":"EUR","quote":"USD","rate":0.0}]""", // zero rate
            """[{"date":"2026-12-11","base":"EUR","quote":"USD","rate":-1.2}]""",// negative
            """[{"date":"2026-12-11","base":"EUR","quote":"USD"}]""",            // no rate
            """[{"date":"2026-12-11","base":"EUR","rate":1.08}]""",              // no quote
            """[]"""                                                            // empty
        ).forEach { json ->
            assertThrows(Exception::class.java) {
                parse(json).toFetchResult()
            }
        }
    }

    @Test
    fun `object-shaped payload does not match the array contract`() {
        // The old (wrong) contract — must fail deserialization, not
        // silently produce a Missing-shaped null.
        val json = """{"amount":1.0,"base":"EUR","date":"2026-12-11","rates":{"USD":1.082}}"""
        assertThrows(Exception::class.java) { parse(json) }
    }
}
