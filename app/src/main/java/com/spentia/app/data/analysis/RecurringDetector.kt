package com.spentia.app.data.analysis

import com.spentia.app.data.local.entity.ExpenseEntity
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs

data class RecurringCandidate(
    val merchant: String,
    val avgAmountCents: Long,
    val occurrences: Int,
    val monthsCovered: Int,
    val avgIntervalDays: Long
)

/**
 * Detecta posibles suscripciones/gastos recurrentes: mismo comercio
 * repetido en al menos 2 meses distintos con intervalo medio ~mensual
 * (20-40 días) e importes similares (±20%).
 */
object RecurringDetector {

    fun detect(
        expenses: List<ExpenseEntity>,
        zone: ZoneId = ZoneId.systemDefault()
    ): List<RecurringCandidate> =
        // FX-01: mismo comercio EN LA MISMA MONEDA — una suscripción
        // USD y un cargo EUR suelto nunca forman serie.
        expenses
            .groupBy { it.merchant to it.currency }
            .mapNotNull { (key, list) -> analyzeMerchant(key.first, list, zone) }
            .sortedByDescending { it.avgAmountCents }

    private fun analyzeMerchant(
        merchant: String?,
        expenses: List<ExpenseEntity>,
        zone: ZoneId
    ): RecurringCandidate? {
        if (merchant == null || expenses.size < 2) return null

        val sorted = expenses.sortedBy { it.timestamp }
        val months = sorted.map {
            Instant.ofEpochMilli(it.timestamp).atZone(zone).let { z ->
                YearMonth.of(z.year, z.monthValue)
            }
        }.toSet()
        if (months.size < 2) return null

        val intervals = sorted.zipWithNext { a, b ->
            ChronoUnit.DAYS.between(
                Instant.ofEpochMilli(a.timestamp).atZone(zone).toLocalDate(),
                Instant.ofEpochMilli(b.timestamp).atZone(zone).toLocalDate()
            )
        }
        val avgInterval = intervals.average().toLong()
        if (avgInterval !in 20..40) return null

        val amounts = sorted.map { it.amountCents }
        val min = amounts.min()
        val max = amounts.max()
        if (min <= 0 || max > min * 1.20) return null

        return RecurringCandidate(
            merchant = merchant,
            avgAmountCents = amounts.average().toLong(),
            occurrences = expenses.size,
            monthsCovered = months.size,
            avgIntervalDays = avgInterval
        )
    }
}
