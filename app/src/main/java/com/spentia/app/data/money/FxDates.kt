package com.spentia.app.data.money

import com.spentia.app.data.local.entity.ExpenseEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * FX reference dates (FX-01): the calendar day an exchange rate is
 * asked for. Stamped ONCE at write time and persisted in
 * [ExpenseEntity.fxDate], so a backup restored under a different
 * timezone never re-dates a movement and silently changes its
 * historical EUR equivalent. `timestamp` — the true instant — is kept
 * untouched alongside.
 */
object FxDates {

    private val ISO = DateTimeFormatter.ISO_LOCAL_DATE
    private val ISO_PATTERN = Regex("\\d{4}-\\d{2}-\\d{2}")

    /** The shared write-path stamp: local calendar day of [timestamp]. */
    fun fxDateOf(timestamp: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate().format(ISO)

    /**
     * The stored reference date, or — for rows that predate the column
     * — the date derived from `timestamp` in the runtime zone. Reads
     * never block on the column.
     */
    fun of(expense: ExpenseEntity, zone: ZoneId = ZoneId.systemDefault()): String =
        expense.fxDate ?: fxDateOf(expense.timestamp, zone)

    fun isIsoDate(s: String?): Boolean = s != null &&
        ISO_PATTERN.matches(s) &&
        runCatching { LocalDate.parse(s, ISO) }.isSuccess
}
