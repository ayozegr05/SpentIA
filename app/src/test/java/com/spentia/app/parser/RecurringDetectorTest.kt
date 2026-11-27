package com.spentia.app.parser

import com.spentia.app.data.analysis.RecurringDetector
import com.spentia.app.data.local.entity.ExpenseEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class RecurringDetectorTest {

    private val zone: ZoneId = ZoneId.systemDefault()

    private fun expense(daysAgo: Long, amountCents: Long, merchant: String): ExpenseEntity {
        val ts = LocalDate.now(zone).minusDays(daysAgo)
            .atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        return ExpenseEntity(
            amountCents = amountCents,
            merchant = merchant,
            categoryId = 1L,
            sourcePackage = "test",
            rawText = null,
            timestamp = ts
        )
    }

    @Test
    fun `detecta suscripcion mensual`() {
        val expenses = listOf(
            expense(0, 6000, "NETFLIX"),
            expense(30, 6000, "NETFLIX"),
            expense(60, 6000, "NETFLIX")
        )
        val result = RecurringDetector.detect(expenses, zone)
        assertEquals(1, result.size)
        assertEquals("NETFLIX", result[0].merchant)
        assertTrue(result[0].monthsCovered >= 2)
        assertTrue(result[0].avgIntervalDays in 20..40)
    }

    @Test
    fun `no detecta gasto diario`() {
        val expenses = listOf(
            expense(0, 240, "REPSOL"),
            expense(2, 240, "REPSOL"),
            expense(4, 240, "REPSOL")
        )
        assertTrue(RecurringDetector.detect(expenses, zone).isEmpty())
    }

    @Test
    fun `no detecta importes muy diferentes`() {
        val expenses = listOf(
            expense(0, 1000, "TIENDA"),
            expense(30, 9000, "TIENDA"),
            expense(60, 1500, "TIENDA")
        )
        assertTrue(RecurringDetector.detect(expenses, zone).isEmpty())
    }

    @Test
    fun `una sola ocurrencia no es suscripcion`() {
        val expenses = listOf(expense(0, 6000, "NETFLIX"))
        assertTrue(RecurringDetector.detect(expenses, zone).isEmpty())
    }
}
