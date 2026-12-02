package com.spentia.app.parser

import com.spentia.app.core.InstallmentPlans
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.InstallmentStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class InstallmentPlansTest {

    private fun dates(base: LocalDate, no: Int = 1) =
        InstallmentPlans.dueDates(base, no).map { it.second }

    @Test
    fun sameDayEachMonth() {
        assertEquals(
            listOf(LocalDate.of(2026, 10, 8), LocalDate.of(2026, 11, 8)),
            dates(LocalDate.of(2026, 9, 8))
        )
    }

    @Test
    fun day31ClampsTo30AndComesBack() {
        assertEquals(
            listOf(LocalDate.of(2026, 4, 30), LocalDate.of(2026, 5, 31)),
            dates(LocalDate.of(2026, 3, 31))
        )
    }

    @Test
    fun februaryUsesLastDay() {
        assertEquals(
            listOf(LocalDate.of(2027, 2, 28), LocalDate.of(2027, 3, 31)),
            dates(LocalDate.of(2027, 1, 31))
        )
        assertEquals(LocalDate.of(2028, 2, 29), dates(LocalDate.of(2028, 1, 31)).first())
    }

    @Test
    fun startingFromSecondOnlyCreatesThird() {
        val next = InstallmentPlans.dueDates(LocalDate.of(2026, 12, 2), 2)
        assertEquals(listOf(3 to LocalDate.of(2027, 1, 2)), next)
        assertTrue(InstallmentPlans.dueDates(LocalDate.of(2026, 12, 2), 3).isEmpty())
    }

    private val due = InstallmentPlans.dueMillis(LocalDate.of(2026, 10, 8))
    private val pending = InstallmentEntity(
        id = 1, planId = 10, number = 2, total = 3, amountCents = 3333,
        merchant = "Temu", categoryId = null, dueDate = due
    )

    @Test
    fun matchesWithOneCentToleranceNearDueDate() {
        val day = 86_400_000L
        assertEquals(pending, InstallmentPlans.findMatch(listOf(pending), 3334, "EUR", due + day))
        assertEquals(pending, InstallmentPlans.findMatch(listOf(pending), 3333, "EUR", due - 2 * day))
    }

    @Test
    fun noMatchWhenAmountOrDateFar() {
        val day = 86_400_000L
        assertNull(InstallmentPlans.findMatch(listOf(pending), 3340, "EUR", due))
        assertNull(InstallmentPlans.findMatch(listOf(pending), 3333, "EUR", due + 20 * day))
        assertNull(InstallmentPlans.findMatch(listOf(pending), 3333, "USD", due))
        assertNull(
            InstallmentPlans.findMatch(
                listOf(pending.copy(status = InstallmentStatus.PAID)), 3333, "EUR", due
            )
        )
    }

    @Test
    fun asksOnlyAfterDueDayAndSnooze() {
        assertTrue(!InstallmentPlans.isDue(pending, due))
        assertTrue(InstallmentPlans.isDue(pending, due + 9 * 3_600_000L))
        val snoozed = pending.copy(remindAfter = due + 3 * 86_400_000L)
        assertTrue(!InstallmentPlans.isDue(snoozed, due + 86_400_000L))
    }
}
