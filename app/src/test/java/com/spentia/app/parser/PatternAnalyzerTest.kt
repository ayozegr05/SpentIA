package com.spentia.app.parser

import com.spentia.app.data.analysis.PatternAnalyzer
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

class PatternAnalyzerTest {

    private val zone: ZoneId = ZoneId.systemDefault()

    private fun expense(
        date: LocalDate,
        hour: Int,
        amountCents: Long,
        categoryId: Long = 1L,
        currency: String = "EUR",
        type: String? = ExpenseType.EXPENSE,
        merchant: String = "TEST"
    ): ExpenseEntity =
        ExpenseEntity(
            amountCents = amountCents,
            currency = currency,
            merchant = merchant,
            categoryId = categoryId,
            sourcePackage = "test",
            rawText = null,
            type = type,
            timestamp = date.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
        )

    /** eurValue that simulates a missing FX rate for USD movements. */
    private val eurValueMissingUsd: (ExpenseEntity) -> Long? = {
        if (it.currency == "USD") null else it.amountCents
    }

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

    // ---- missing FX rates: no definitive insights (FX-01) ----

    @Test
    fun `tipo pendiente en la categoria suprime el insight de crecimiento`() {
        val today = LocalDate.now(zone)
        val yesterday = today.minusMonths(1)
        // Current month doubles the previous one, but part of it is
        // unconvertible USD — the +X% figure would be fabricated.
        val current = listOf(
            expense(today, 12, 1500, categoryId = 2L),
            expense(today, 12, 900, categoryId = 2L, currency = "USD")
        )
        val previous = listOf(expense(yesterday, 12, 1000, categoryId = 2L))
        val categories = mapOf(2L to CategoryEntity(2L, "Ocio", "icon", "#FFF"))

        val insights = PatternAnalyzer.analyze(
            current, previous, categories, "este mes", zone,
            eurValue = eurValueMissingUsd
        )
        assertTrue(insights.none { it.text.contains("respecto al mes anterior") })
    }

    @Test
    fun `reintegro sin tipo difiere el insight de presupuesto`() {
        val today = LocalDate.now(zone)
        // 90% known + a USD refund without a rate — the crossing can
        // be invalidated, so no definitive budget insight.
        val expenses = listOf(
            expense(today, 12, 500, categoryId = 1L),
            expense(today, 13, 400, categoryId = 1L),
            expense(
                today, 14, 200, categoryId = 1L,
                currency = "USD", type = ExpenseType.REFUND
            )
        )
        val categories = mapOf(
            1L to CategoryEntity(1L, "Gasolina", "icon", "#FFF", budgetCents = 1000)
        )
        val insights = PatternAnalyzer.analyze(
            expenses, emptyList(), categories, "este mes", zone,
            eurValue = eurValueMissingUsd
        )
        assertTrue(insights.none { it.text.contains("presupuesto de Gasolina") })
    }

    @Test
    fun `gasto sin tipo bajo el umbral difiere el insight de presupuesto`() {
        val today = LocalDate.now(zone)
        // 20% known + USD spend without a rate that may cross it.
        val expenses = listOf(
            expense(today, 12, 200, categoryId = 1L),
            expense(today, 13, 700, categoryId = 1L, currency = "USD")
        )
        val categories = mapOf(
            1L to CategoryEntity(1L, "Gasolina", "icon", "#FFF", budgetCents = 1000)
        )
        val insights = PatternAnalyzer.analyze(
            expenses, emptyList(), categories, "este mes", zone,
            eurValue = eurValueMissingUsd
        )
        assertTrue(insights.none { it.text.contains("presupuesto") })
    }

    @Test
    fun `cruce cierto con gasto sin tipo se marca parcial`() {
        val today = LocalDate.now(zone)
        // 90% known — the crossing is certain even with a pending USD
        // expense; the insight fires but is labelled partial.
        val expenses = listOf(
            expense(today, 12, 500, categoryId = 1L),
            expense(today, 13, 400, categoryId = 1L),
            expense(today, 14, 300, categoryId = 1L, currency = "USD")
        )
        val categories = mapOf(
            1L to CategoryEntity(1L, "Gasolina", "icon", "#FFF", budgetCents = 1000)
        )
        val insights = PatternAnalyzer.analyze(
            expenses, emptyList(), categories, "este mes", zone,
            eurValue = eurValueMissingUsd
        )
        assertTrue(
            insights.any {
                it.text.contains("presupuesto de Gasolina") &&
                    it.text.contains("(parcial)")
            }
        )
    }

    @Test
    fun `ticket medio excluye comercios con tipo pendiente`() {
        val today = LocalDate.now(zone)
        val expenses = listOf(
            expense(today, 12, 400, categoryId = 1L, merchant = "EURShop"),
            expense(today, 13, 300, categoryId = 1L, merchant = "EURShop"),
            expense(today, 14, 900, categoryId = 1L,
                currency = "USD", merchant = "UsdShop"),
            expense(today, 15, 800, categoryId = 1L,
                currency = "USD", merchant = "UsdShop")
        )
        val insights = PatternAnalyzer.analyze(
            expenses, emptyList(), emptyMap(), "este mes", zone,
            eurValue = eurValueMissingUsd
        )
        // UsdShop would win on raw sums but cannot be converted.
        assertTrue(
            insights.none { it.text.contains("UsdShop") }
        )
        assertTrue(insights.any { it.text.contains("EURShop") })
    }
}
