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
 *
 * El usuario puede forzar manualmente la inclusión de un gasto excluido
 * por PayPal o por comercio recurrente (`tripManual = true`): ese enlace
 * sobrevive al backfill mientras siga dentro de las fechas. Ingresos y
 * plazos no son forzables.
 */
object TripLinker {

    enum class Exclusion { INCOME, INSTALLMENT, PAYPAL, RECURRING }

    /** Why an expense can't be auto-linked, or null when it is eligible. */
    fun exclusionReason(e: ExpenseEntity, recurring: Set<String>): Exclusion? = when {
        e.type == "INCOME" -> Exclusion.INCOME
        e.installmentPlanId != null || e.installmentNo != null -> Exclusion.INSTALLMENT
        e.payMethod.equals("PayPal", ignoreCase = true) -> Exclusion.PAYPAL
        e.merchant?.trim()?.lowercase() in recurring -> Exclusion.RECURRING
        else -> null
    }

    /** Exclusions the user may deliberately override in forms. */
    fun isOverridable(reason: Exclusion?): Boolean =
        reason == Exclusion.PAYPAL || reason == Exclusion.RECURRING

    private fun isEligible(e: ExpenseEntity, recurring: Set<String>): Boolean =
        exclusionReason(e, recurring) == null

    suspend fun recurringMerchants(db: SpentIADatabase): Set<String> =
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
     * viaje no se tocan). Y los que quedaron vinculados pero ya no cumplen
     * (fecha fuera del nuevo rango, convertidos en plazo...): se
     * desvinculan — salvo las inclusiones manuales, que se conservan
     * mientras sigan dentro de las fechas.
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
        expenses
            .filter {
                it.tripId == trip.id &&
                    (it.timestamp !in trip.startDate..trip.endDate ||
                        (!it.tripManual && !isEligible(it, recurring)))
            }
            .forEach { db.expenseDao().update(it.copy(tripId = null)) }
    }
}
