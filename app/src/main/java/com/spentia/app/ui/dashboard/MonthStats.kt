package com.spentia.app.ui.dashboard

import com.spentia.app.data.local.entity.ExpenseEntity
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Lógica pura de agregación por meses (sin Android): testeable con JUnit.
 */
object MonthStats {

    private val monthFormatter =
        DateTimeFormatter.ofPattern("MMMM yyyy", Locale("es", "ES"))

    fun month(offset: Long, zone: ZoneId = ZoneId.systemDefault()): YearMonth =
        YearMonth.now(zone).plusMonths(offset)

    fun range(offset: Long, zone: ZoneId = ZoneId.systemDefault()): Pair<Long, Long> {
        val ym = month(offset, zone)
        val from = ym.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val to = ym.atEndOfMonth().atTime(23, 59, 59, 999_999_999)
            .atZone(zone).toInstant().toEpochMilli()
        return from to to
    }

    fun label(offset: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        month(offset, zone).format(monthFormatter)
            .replaceFirstChar { it.uppercaseChar() }

    /**
     * Buckets semanales por día del mes: 1-7, 8-14, 15-21, 22-28 y 29-fin.
     * Devuelve totales en céntimos por semana. [eurValue] aporta el
     * equivalente en EUR del movimiento (FX-01); null = sin tipo —
     * excluido del bucket, nunca sumado como si fuera EUR.
     */
    fun weeklyTotals(
        expenses: List<ExpenseEntity>,
        monthOffset: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        eurValue: (ExpenseEntity) -> Long? = { it.amountCents }
    ): List<Long> {
        val daysInMonth = month(monthOffset, zone).lengthOfMonth()
        val numBuckets = (daysInMonth - 1) / 7 + 1
        val buckets = LongArray(numBuckets)
        expenses.forEach { e ->
            val v = eurValue(e) ?: return@forEach
            val day = Instant.ofEpochMilli(e.timestamp).atZone(zone).dayOfMonth
            buckets[(day - 1).coerceIn(0, daysInMonth - 1) / 7] += v
        }
        return buckets.toList()
    }

    fun weeklyLabels(monthOffset: Long, zone: ZoneId = ZoneId.systemDefault()): List<String> {
        val daysInMonth = month(monthOffset, zone).lengthOfMonth()
        val numBuckets = (daysInMonth - 1) / 7 + 1
        return (0 until numBuckets).map { i ->
            val from = i * 7 + 1
            val to = minOf(i * 7 + 7, daysInMonth)
            "$from-$to"
        }
    }

    /**
     * % de variación respecto al mes anterior. Null si no hay base
     * (mes anterior a 0 o sin datos).
     */
    fun deltaPercent(currentCents: Long, previousCents: Long): Float? =
        if (previousCents > 0) {
            ((currentCents - previousCents).toFloat() / previousCents) * 100f
        } else {
            null
        }

    /**
     * Totales de los últimos [numMonths] meses (el último es el mes actual),
     * con su offset relativo (0 = actual, -5 = hace 5 meses).
     */
    fun monthlyTotals(
        expenses: List<ExpenseEntity>,
        numMonths: Int = 6,
        zone: ZoneId = ZoneId.systemDefault(),
        eurValue: (ExpenseEntity) -> Long? = { it.amountCents }
    ): List<MonthTotal> =
        ((1 - numMonths)..0L).map { offset ->
            val (from, to) = range(offset, zone)
            MonthTotal(
                label = month(offset, zone).month
                    .getDisplayName(
                        java.time.format.TextStyle.SHORT,
                        Locale("es", "ES")
                    ),
                offset = offset,
                totalCents = expenses
                    .filter { it.timestamp in from..to }
                    .sumOf { eurValue(it) ?: 0L }
            )
        }
}

data class MonthTotal(
    val label: String,
    val offset: Long,
    val totalCents: Long
)
