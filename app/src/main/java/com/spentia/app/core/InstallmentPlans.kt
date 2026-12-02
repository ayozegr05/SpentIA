package com.spentia.app.core

import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.InstallmentStatus
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.math.abs

/**
 * Pagos a plazos (PayPal "Paga en 3 plazos").
 *
 * Al marcar un gasto como plazo N/3 se crean los plazos que faltan como
 * pendientes, el mismo día de cada mes (si el mes no llega a ese día, el
 * último del mes). Cuando llega un cargo que encaja (importe ±1 céntimo y
 * fecha cercana) se enlaza solo; si no llega, se pregunta al usuario.
 */
object InstallmentPlans {

    const val DEFAULT_TOTAL = 3

    /** sourcePackage de los plazos confirmados a mano desde el aviso. */
    const val CONFIRMED_SOURCE = "plazo"

    private const val DAY_MS = 86_400_000L
    private const val MATCH_BEFORE_MS = 3 * DAY_MS
    private const val MATCH_AFTER_MS = 10 * DAY_MS
    private const val CENTS_TOLERANCE = 1

    /** El día del cobro se espera hasta las 20:00 antes de preguntar. */
    private const val ASK_DELAY_MS = 8 * 60 * 60 * 1000L

    /**
     * Fechas de los plazos que faltan. Se calculan siempre desde la fecha
     * base (+1, +2 meses) y no encadenadas, para que un plan del 31 vuelva
     * al 31 tras pasar por un mes de 30 días.
     */
    fun dueDates(
        base: LocalDate,
        thisNo: Int,
        total: Int = DEFAULT_TOTAL,
        chargeDay: Int = base.dayOfMonth
    ): List<Pair<Int, LocalDate>> {
        val anchor = YearMonth.from(base)
        return ((thisNo + 1)..total).map { n ->
            val ym = anchor.plusMonths((n - thisNo).toLong())
            n to ym.atDay(minOf(chargeDay, ym.lengthOfMonth()))
        }
    }

    fun dueMillis(date: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Long =
        date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    fun findMatch(
        pending: List<InstallmentEntity>,
        cents: Long,
        currency: String,
        timestamp: Long
    ): InstallmentEntity? =
        pending
            .filter {
                it.status == InstallmentStatus.PENDING &&
                    abs(it.amountCents - cents) <= CENTS_TOLERANCE &&
                    it.currency == currency &&
                    timestamp in (it.dueDate - MATCH_BEFORE_MS)..(it.dueDate + MATCH_AFTER_MS)
            }
            .minByOrNull { abs(it.dueDate - timestamp) }

    /** Toca preguntar: pasó el día del cobro y no está pospuesto. */
    fun isDue(item: InstallmentEntity, now: Long = System.currentTimeMillis()): Boolean =
        item.status == InstallmentStatus.PENDING &&
            now >= item.dueDate + ASK_DELAY_MS &&
            (item.remindAfter == null || now >= item.remindAfter)

    /** Gasto recién guardado con plazo N/3 y sin plan: crea los pendientes. */
    suspend fun openPlan(
        db: SpentIADatabase,
        expense: ExpenseEntity,
        chargeDay: Int? = null
    ): ExpenseEntity {
        val no = expense.installmentNo ?: return expense
        if (expense.installmentPlanId != null) return expense
        val total = expense.installmentTotal ?: DEFAULT_TOTAL
        val planned = expense.copy(installmentPlanId = expense.id, installmentTotal = total)
        db.expenseDao().update(planned)
        val zone = ZoneId.systemDefault()
        val base = Instant.ofEpochMilli(expense.timestamp).atZone(zone).toLocalDate()
        db.installmentDao().insertAll(
            dueDates(base, no, total, chargeDay ?: base.dayOfMonth).map { (n, date) ->
                InstallmentEntity(
                    planId = expense.id,
                    number = n,
                    total = total,
                    amountCents = expense.amountCents,
                    currency = expense.currency,
                    merchant = expense.merchant,
                    categoryId = expense.categoryId,
                    dueDate = dueMillis(date, zone)
                )
            }
        )
        return planned
    }

    /** Enlaza un gasto nuevo (capturado o a mano) con su plazo pendiente. */
    suspend fun linkIfMatches(db: SpentIADatabase, expense: ExpenseEntity): ExpenseEntity {
        if (expense.installmentPlanId != null || expense.type == ExpenseType.INCOME) return expense
        val match = findMatch(
            db.installmentDao().getPending(),
            expense.amountCents, expense.currency, expense.timestamp
        ) ?: return expense
        val linked = expense.copy(
            merchant = match.merchant ?: expense.merchant,
            categoryId = expense.categoryId ?: match.categoryId,
            payMethod = "PayPal",
            installmentPlanId = match.planId,
            installmentNo = match.number,
            installmentTotal = match.total
        )
        db.expenseDao().update(linked)
        db.installmentDao().update(
            match.copy(status = InstallmentStatus.PAID, expenseId = expense.id)
        )
        return linked
    }

    /**
     * Si el usuario ya confirmó a mano el plazo y luego llega el cargo
     * real, se fusiona con el confirmado en vez de duplicar.
     */
    suspend fun absorbIntoConfirmed(
        db: SpentIADatabase,
        packageName: String,
        content: String,
        cents: Long,
        currency: String
    ): ExpenseEntity? {
        val now = System.currentTimeMillis()
        val confirmed = db.expenseDao()
            .getBySourceSince(CONFIRMED_SOURCE, now - MATCH_AFTER_MS - MATCH_BEFORE_MS)
            .firstOrNull {
                abs(it.amountCents - cents) <= CENTS_TOLERANCE &&
                    it.currency == currency &&
                    now in (it.timestamp - MATCH_BEFORE_MS)..(it.timestamp + MATCH_AFTER_MS)
            } ?: return null
        val merged = confirmed.copy(
            sourcePackage = packageName,
            rawText = content,
            amountCents = cents
        )
        db.expenseDao().update(merged)
        return merged
    }

    /** "Sí, se cobró": se registra el gasto en la fecha prevista. */
    suspend fun confirm(db: SpentIADatabase, item: InstallmentEntity) {
        if (item.status != InstallmentStatus.PENDING) return
        val id = db.expenseDao().insert(
            ExpenseEntity(
                amountCents = item.amountCents,
                currency = item.currency,
                merchant = item.merchant,
                categoryId = item.categoryId,
                sourcePackage = CONFIRMED_SOURCE,
                rawText = null,
                timestamp = item.dueDate,
                payMethod = "PayPal",
                installmentPlanId = item.planId,
                installmentNo = item.number,
                installmentTotal = item.total
            )
        )
        db.installmentDao().update(item.copy(status = InstallmentStatus.PAID, expenseId = id))
    }

    suspend fun snooze(db: SpentIADatabase, item: InstallmentEntity, days: Int) {
        db.installmentDao().update(
            item.copy(remindAfter = System.currentTimeMillis() + days * DAY_MS)
        )
    }

    suspend fun cancel(db: SpentIADatabase, item: InstallmentEntity) {
        db.installmentDao().update(item.copy(status = InstallmentStatus.CANCELLED))
    }
}
