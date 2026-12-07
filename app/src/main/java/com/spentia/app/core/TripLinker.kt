package com.spentia.app.core

import com.spentia.app.data.analysis.RecurringDetector
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.TripEntity

/**
 * Decide qué gastos cuentan para un viaje: solo el gasto discrecional de
 * esos días. Fuera quedan los cargos que caen por calendario y no por el
 * viaje: ingresos, plazos, cargos vía PayPal (casi siempre cuotas) y
 * comercios detectados como recurrentes (Netflix, gimnasio...).
 */
object TripLinker {

    private fun isEligible(e: ExpenseEntity, recurring: Set<String>): Boolean =
        e.type != "INCOME" &&
            e.installmentPlanId == null &&
            e.installmentNo == null &&
            !e.payMethod.equals("PayPal", ignoreCase = true) &&
            (e.merchant?.trim()?.lowercase() !in recurring)

    private suspend fun recurringMerchants(db: SpentIADatabase): Set<String> =
        RecurringDetector.detect(
            db.expenseDao().getAll().filter { it.type != "INCOME" }
        ).mapTo(mutableSetOf()) { it.merchant.trim().lowercase() }

    /** Viaje activo en la fecha del gasto si el gasto es elegible. */
    suspend fun autoTripId(db: SpentIADatabase, expense: ExpenseEntity): Long? {
        val trip = db.tripDao().activeAt(expense.timestamp) ?: return null
        if (!isEligible(expense, recurringMerchants(db))) return null
        return trip.id
    }

    /**
     * Al crear/editar un viaje se enlazan los gastos ya registrados que
     * caen dentro de su rango y cumplen la regla (los que ya tenían otro
     * viaje no se tocan).
     */
    suspend fun backfill(db: SpentIADatabase, trip: TripEntity) {
        val expenses = db.expenseDao().getAll()
        val recurring = RecurringDetector.detect(
            expenses.filter { it.type != "INCOME" }
        ).mapTo(mutableSetOf()) { it.merchant.trim().lowercase() }
        expenses
            .filter {
                it.tripId == null &&
                    it.timestamp in trip.startDate..trip.endDate &&
                    isEligible(it, recurring)
            }
            .forEach { db.expenseDao().update(it.copy(tripId = trip.id)) }
        // Y los que quedaron vinculados pero ya no cumplen (fecha fuera
        // del nuevo rango, convertidos en plazo...): se desvinculan.
        expenses
            .filter {
                it.tripId == trip.id &&
                    (it.timestamp !in trip.startDate..trip.endDate || !isEligible(it, recurring))
            }
            .forEach { db.expenseDao().update(it.copy(tripId = null)) }
    }
}
