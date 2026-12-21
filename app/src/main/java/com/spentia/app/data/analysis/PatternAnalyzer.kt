package com.spentia.app.data.analysis

import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.local.entity.isSpendOffset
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
        // Net semantics (FX-01): spend offsets reduce the totals and
        // ordinary income or unsettled movements never enter — the
        // same basis as the dashboard category totals and BudgetAlerts.
        val cur = monthExpenses.filter { it.countsInTotals() || it.isSpendOffset() }
        val prev = prevMonthExpenses.filter { it.countsInTotals() || it.isSpendOffset() }
        if (cur.isEmpty()) return emptyList()
        val signed: (ExpenseEntity) -> Long? = { e ->
            eurValue(e)?.let { if (e.isSpendOffset()) -it else it }
        }

        val insights = mutableListOf<Insight>()

        // These shares count MOVEMENTS, not money — the wording says so.
        // % de movimientos entre semana (lunes-viernes)
        val workdayShare = shareOf(cur, zone) { z ->
            z.dayOfWeek in DayOfWeek.MONDAY..DayOfWeek.FRIDAY
        }
        if (workdayShare >= 0.6) {
            insights += Insight(
                "El ${(workdayShare * 100).toInt()}% de tus movimientos de $monthLabel es entre semana."
            )
        }

        // % de movimientos en fin de semana
        val weekendShare = shareOf(cur, zone) { z ->
            z.dayOfWeek in listOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
        }
        if (weekendShare >= 0.5) {
            insights += Insight(
                "El ${(weekendShare * 100).toInt()}% de tus movimientos se concentra en el fin de semana."
            )
        }

        // % en horario de mañana laboral (6h-12h entre semana)
        val workMorningShare = shareOf(cur, zone) { z ->
            z.dayOfWeek in DayOfWeek.MONDAY..DayOfWeek.FRIDAY && z.hour in 6..11
        }
        if (workMorningShare >= 0.4) {
            insights += Insight(
                "El ${(workMorningShare * 100).toInt()}% de tus movimientos se da en mañanas laborales (6h-12h) — el típico gasto de camino al trabajo."
            )
        }

        // % nocturno (22h-6h)
        val nightShare = shareOf(cur, zone) { z -> z.hour >= 22 || z.hour < 6 }
        if (nightShare >= 0.3) {
            insights += Insight(
                "Un ${(nightShare * 100).toInt()}% de tus movimientos es nocturno (22h-6h)."
            )
        }

        // Variación por categoría vs mes anterior (neto por categoría).
        // Solo cuando AMBOS meses están completamente convertidos: un
        // tipo pendiente contado como cero fabricaría la variación.
        val prevByCat = prev.groupBy { it.categoryId }
        val currByCat = cur.groupBy { it.categoryId }

        currByCat.forEach { (catId, list) ->
            val prevList = prevByCat[catId] ?: return@forEach
            if (list.any { signed(it) == null } ||
                prevList.any { signed(it) == null }
            ) {
                return@forEach
            }
            val total = list.sumOf { signed(it)!! }
            val prevTotal = prevList.sumOf { signed(it)!! }
            if (prevTotal > 0 && total > prevTotal * 1.25) {
                val name = catId?.let { categories[it]?.name } ?: "Sin categoría"
                val pct = ((total - prevTotal).toFloat() / prevTotal * 100).toInt()
                insights += Insight("$name: +$pct% respecto al mes anterior.")
            }
        }

        // Uso de presupuestos sobre el neto — la misma evaluación que
        // BudgetAlerts (80% aviso, 100% superado) incluida su deferral
        // asimétrico: un reintegro sin tipo siempre puede invalidar el
        // cruce; el gasto sin tipo difiere hasta que el neto conocido
        // cruce con certeza.
        currByCat.forEach { (catId, list) ->
            val cat = catId?.let { categories[it] } ?: return@forEach
            val budget = cat.budgetCents ?: return@forEach
            if (budget <= 0) return@forEach
            val missing = list.count { signed(it) == null }
            val missingOffsets =
                list.count { it.isSpendOffset() && signed(it) == null }
            val total = list.sumOf { signed(it) ?: 0L }
            val ratio = total.toFloat() / budget
            if (missingOffsets > 0 || (missing > 0 && ratio < 0.8f)) {
                return@forEach
            }
            val suffix = if (missing > 0) " (parcial)" else ""
            when {
                ratio >= 1f -> insights += Insight(
                    "Presupuesto de ${cat.name} superado (${(ratio * 100).toInt()}%)$suffix."
                )
                ratio >= 0.8f -> insights += Insight(
                    "Ya llevas el ${(ratio * 100).toInt()}% del presupuesto de ${cat.name}$suffix."
                )
            }
        }

        // Ticket medio del comercio principal — compra media, solo
        // gastos liquidados (los reintegros no son compras) y solo
        // comercios totalmente convertidos (un tipo pendiente no
        // puede ni ganar ni distorsionar la media).
        cur.filter { it.countsInTotals() }
            .groupBy { it.merchant }
            .filter { (_, l) -> l.all { eurValue(it) != null } }
            .maxByOrNull { (_, l) -> l.sumOf { eurValue(it)!! } }
            ?.let { (merchant, list) ->
                if (merchant != null && list.size >= 2) {
                    val avg = list.sumOf { eurValue(it)!! } / list.size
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
