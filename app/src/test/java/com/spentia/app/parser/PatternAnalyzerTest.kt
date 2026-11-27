package com.spentia.app.parser

import com.spentia.app.data.analysis.PatternAnalyzer
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

class PatternAnalyzerTest {

    private val zone: ZoneId = ZoneId.systemDefault()

    private fun expense(date: LocalDate, hour: Int, amountCents: Long, categoryId: Long = 1L): ExpenseEntity =
        ExpenseEntity(
            amountCents = amountCents,
            merchant = "TEST",
            categoryId = categoryId,
            sourcePackage = "test",
            rawText = null,
            timestamp = date.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
        )

    @Test
    fun `detecta patron de mañana laboral`() {
        val monday = LocalDate.now(zone)
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val expenses = listOf(
            expense(monday, 8, 240),
            expense(monday.plusDays(1), 9, 240),
            expense(monday.plusDays(2), 7, 240)
        )
        val insights = PatternAnalyzer.analyze(
            expenses, emptyList(), emptyMap(), "este mes", zone
        )
        assertTrue(insights.any { it.text.contains("mañanas laborales") })
        assertTrue(insights.any { it.text.contains("entre semana") })
    }

    @Test
    fun `detecta presupuesto casi agotado`() {
        val today = LocalDate.now(zone)
        val expenses = listOf(
            expense(today, 12, 500, categoryId = 1L),
            expense(today, 13, 400, categoryId = 1L)
        )
        val categories = mapOf(
            1L to CategoryEntity(1L, "Gasolina", "icon", "#FFF", budgetCents = 1000)
        )
        val insights = PatternAnalyzer.analyze(expenses, emptyList(), categories, "este mes", zone)
        assertTrue(insights.any { it.text.contains("presupuesto de Gasolina") && it.text.contains("90%") })
    }

    @Test
    fun `detecta categoria que crece respecto al mes anterior`() {
        val today = LocalDate.now(zone)
        val yesterday = today.minusMonths(1)
        val current = listOf(expense(today, 12, 1500, categoryId = 2L))
        val previous = listOf(expense(yesterday, 12, 1000, categoryId = 2L))
        val categories = mapOf(2L to CategoryEntity(2L, "Ocio", "icon", "#FFF"))

        val insights = PatternAnalyzer.analyze(current, previous, categories, "este mes", zone)
        assertTrue(insights.any { it.text.contains("Ocio") && it.text.contains("+50%") })
    }
}
