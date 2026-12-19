package com.spentia.app.data.analysis

import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/**
 * Genera insights locales (sin IA) a partir de los patrones de gasto:
 * horarios, fines de semana, variaciones por categoría y presupuestos.
 */
object PatternAnalyzer {

    data class Insight(val text: String)

    fun analyze(
        monthExpenses: List<ExpenseEntity>,
        prevMonthExpenses: List<ExpenseEntity>,
        categories: Map<Long, CategoryEntity>,
        monthLabel: String,
        zone: ZoneId = ZoneId.systemDefault(),
        // FX-01: los agregados comparan el equivalente EUR; null excluye
        // el movimiento del agregado (nunca lo inventa como EUR).
        eurValue: (ExpenseEntity) -> Long? = { it.amountCents }
    ): List<Insight> {
        if (monthExpenses.isEmpty()) return emptyList()

        val insights = mutableListOf<Insight>()

        // % de gasto entre semana (lunes-viernes)
        val workdayShare = shareOf(monthExpenses, zone) { z ->
            z.dayOfWeek in DayOfWeek.MONDAY..DayOfWeek.FRIDAY
        }
        if (workdayShare >= 0.6) {
            insights += Insight(
                "El ${(workdayShare * 100).toInt()}% de tu gasto de $monthLabel es entre semana."
            )
        }

        // % de gasto en fin de semana
        val weekendShare = shareOf(monthExpenses, zone) { z ->
            z.dayOfWeek in listOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
        }
        if (weekendShare >= 0.5) {
            insights += Insight(
                "El ${(weekendShare * 100).toInt()}% de tu gasto se concentra en el fin de semana."
            )
        }

        // % en horario de mañana laboral (6h-12h entre semana)
        val workMorningShare = shareOf(monthExpenses, zone) { z ->
            z.dayOfWeek in DayOfWeek.MONDAY..DayOfWeek.FRIDAY && z.hour in 6..11
        }
        if (workMorningShare >= 0.4) {
            insights += Insight(
                "El ${(workMorningShare * 100).toInt()}% se da en mañanas laborales (6h-12h) — el típico gasto de camino al trabajo."
            )
        }

        // % nocturno (22h-6h)
        val nightShare = shareOf(monthExpenses, zone) { z -> z.hour >= 22 || z.hour < 6 }
        if (nightShare >= 0.3) {
            insights += Insight(
                "Un ${(nightShare * 100).toInt()}% de tu gasto es nocturno (22h-6h)."
            )
        }

        // Variación por categoría vs mes anterior
        val prevByCat = prevMonthExpenses.groupBy { it.categoryId }
            .mapValues { (_, l) -> l.sumOf { eurValue(it) ?: 0L } }
        val currByCat = monthExpenses.groupBy { it.categoryId }
            .mapValues { (_, l) -> l.sumOf { eurValue(it) ?: 0L } }

        currByCat.forEach { (catId, total) ->
            val prev = prevByCat[catId] ?: return@forEach
            if (prev > 0 && total > prev * 1.25) {
                val name = catId?.let { categories[it]?.name } ?: "Sin categoría"
                val pct = ((total - prev).toFloat() / prev * 100).toInt()
                insights += Insight("$name: +$pct% respecto al mes anterior.")
            }
        }

        // Uso de presupuestos
        currByCat.forEach { (catId, total) ->
            val cat = catId?.let { categories[it] } ?: return@forEach
            val budget = cat.budgetCents ?: return@forEach
            if (budget <= 0) return@forEach
            val ratio = total.toFloat() / budget
            when {
                ratio >= 1f -> insights += Insight(
                    "Presupuesto de ${cat.name} superado (${(ratio * 100).toInt()}%)."
                )
                ratio >= 0.8f -> insights += Insight(
                    "Ya llevas el ${(ratio * 100).toInt()}% del presupuesto de ${cat.name}."
                )
            }
        }

        // Ticket medio del comercio principal
        monthExpenses.groupBy { it.merchant }
            .maxByOrNull { (_, l) -> l.sumOf { eurValue(it) ?: 0L } }
            ?.let { (merchant, list) ->
                if (merchant != null && list.size >= 2) {
                    val avg = list.sumOf { eurValue(it) ?: 0L } / list.size
                    insights += Insight(
                        "Ticket medio en $merchant: ${euros(avg)} (${list.size} veces este mes)."
                    )
                }
            }

        return insights
    }

    private fun shareOf(
        expenses: List<ExpenseEntity>,
        zone: ZoneId,
        predicate: (java.time.ZonedDateTime) -> Boolean
    ): Float {
        if (expenses.isEmpty()) return 0f
        val matching = expenses.count {
            predicate(Instant.ofEpochMilli(it.timestamp).atZone(zone))
        }
        return matching.toFloat() / expenses.size
    }

    private fun euros(cents: Long): String =
        String.format(Locale("es", "ES"), "%.2f €", cents / 100.0)
}
