package com.spentia.app.parser

import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.ui.dashboard.MonthStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class MonthStatsTest {

    private val zone: ZoneId = ZoneId.systemDefault()

    private fun expense(dayOfMonth: Int, amountCents: Long): ExpenseEntity {
        val ts = LocalDate.now(zone)
            .withDayOfMonth(dayOfMonth)
            .atTime(12, 0)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        return ExpenseEntity(
            amountCents = amountCents,
            merchant = "TEST",
            categoryId = 1L,
            sourcePackage = "test",
            rawText = null,
            timestamp = ts
        )
    }

    @Test
    fun `weeklyTotals agrupa por semana del mes`() {
        val expenses = listOf(
            expense(1, 100),
            expense(8, 200),
            expense(15, 300),
            expense(22, 400)
        )
        val buckets = MonthStats.weeklyTotals(expenses, 0, zone)
        assertEquals(100L, buckets[0])
        assertEquals(200L, buckets[1])
        assertEquals(300L, buckets[2])
        assertEquals(400L, buckets[3])
    }

    @Test
    fun `weeklyTotals devuelve 4 o 5 semanas segun el mes`() {
        val buckets = MonthStats.weeklyTotals(emptyList(), 0, zone)
        assertTrue(buckets.size in 4..5)
    }

    @Test
    fun `deltaPercent calcula variacion`() {
        assertEquals(20f, MonthStats.deltaPercent(12000, 10000)!!, 0.01f)
        assertEquals(-50f, MonthStats.deltaPercent(5000, 10000)!!, 0.01f)
    }

    @Test
    fun `deltaPercent sin base devuelve null`() {
        assertNull(MonthStats.deltaPercent(10000, 0))
    }

    @Test
    fun `monthlyTotals devuelve N meses terminando en el actual`() {
        val result = MonthStats.monthlyTotals(emptyList(), 6, zone)
        assertEquals(6, result.size)
        assertEquals(0L, result.last().offset)
        assertEquals(-5L, result.first().offset)
    }

    @Test
    fun `monthlyTotals suma en el mes correcto`() {
        val expenses = listOf(expense(5, 700))
        val result = MonthStats.monthlyTotals(expenses, 6, zone)
        assertEquals(700L, result.last().totalCents)
        assertEquals(0L, result.first().totalCents)
    }
}
