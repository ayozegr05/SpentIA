package com.spentia.app.core

import com.spentia.app.data.analysis.RecurringDetector
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.local.entity.countsInTotals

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

    /**
     * ¿Sobrevive un enlace existente a un viaje? Reglas:
     * - si la fecha ya no cae dentro del viaje → no;
     * - ingresos y plazos → nunca, ni siquiera con `tripManual = true`
     *   recibido por error;
     * - PayPal/recurrente → solo con marca manual, o si es un enlace
     *   legado cuya selección el usuario no cambió explícitamente
     *   (`unchangedSelection`);
     * - elegible → sí.
     *
     * `coveringTripId` debe ser el id del viaje que cubre la fecha del
     * gasto (null si ninguno lo cubre).
     */
    fun keepLink(
        e: ExpenseEntity,
        coveringTripId: Long?,
        unchangedSelection: Boolean,
        recurring: Set<String>
    ): Boolean {
        if (e.tripId == null || coveringTripId != e.tripId) return false
        val reason = exclusionReason(e, recurring) ?: return true
        return isOverridable(reason) && (e.tripManual || unchangedSelection)
    }

    /**
     * Normaliza el enlace de un gasto nuevo antes de persistirlo:
     * ingresos y plazos nunca se enlazan (la marca manual no los
     * habilita); PayPal/recurrente solo si viene con marca manual; un
     * gasto elegible conserva el enlace y la marca queda limpia.
     */
    fun normalizeNewLink(e: ExpenseEntity, recurring: Set<String>): ExpenseEntity {
        if (e.tripId == null) return e.copy(tripManual = false)
        val reason = exclusionReason(e, recurring)
        return when {
            reason == null -> e.copy(tripManual = false)
            isOverridable(reason) && e.tripManual -> e
            else -> e.copy(tripId = null, tripManual = false)
        }
    }

    private fun isEligible(e: ExpenseEntity, recurring: Set<String>): Boolean =
        exclusionReason(e, recurring) == null

    suspend fun recurringMerchants(db: SpentIADatabase): Set<String> =
        RecurringDetector.detect(
            db.expenseDao().getAll().filter { it.countsInTotals() }
        ).mapTo(mutableSetOf()) { it.merchant.trim().lowercase() }

    /**
     * Devuelve `tripId` si ese viaje existe y su rango cubre la fecha
     * del gasto; null si no existe o la fecha queda fuera. Valida el
     * viaje elegido por ID — `TripDao.activeAt` (LIMIT 1) no sirve con
     * viajes solapados, podría borrar una selección válida.
     */
    suspend fun selectedTripCovering(
        db: SpentIADatabase, tripId: Long, timestamp: Long
    ): Long? {
        val trip = db.tripDao().getById(tripId) ?: return null
        return if (timestamp in trip.startDate..trip.endDate) trip.id else null
    }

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
     * desvinculan — salvo las inclusiones manuales de exclusiones
     * overridables (PayPal/recurrente), que se conservan mientras sigan
     * dentro de las fechas. Ingresos y plazos se desvinculan siempre,
     * aunque llegaran marcados como manuales.
     */
    suspend fun backfill(db: SpentIADatabase, trip: TripEntity) {
        val expenses = db.expenseDao().getAll()
        val recurring = RecurringDetector.detect(
            expenses.filter { it.countsInTotals() }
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
                    !keepLink(
                        it,
                        coveringTripId =
                            if (it.timestamp in trip.startDate..trip.endDate) trip.id
                            else null,
                        unchangedSelection = false,
                        recurring = recurring
                    )
            }
            .forEach {
                db.expenseDao().update(it.copy(tripId = null, tripManual = false))
            }
    }
}
