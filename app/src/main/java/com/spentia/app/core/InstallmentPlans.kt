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
        timestamp: Long,
        number: Int? = null
    ): InstallmentEntity? =
        pending
            .filter {
                it.status == InstallmentStatus.PENDING &&
                    (number == null || it.number == number) &&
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
        val total = expense.installmentTotal ?: DEFAULT_TOTAL

        // Manda la fila real en BD: un objeto "viejo" con planId aún a
        // null no debe reabrir el plan (antes duplicaba los pendientes).
        val fresh = db.expenseDao().getById(expense.id) ?: expense
        if (fresh.installmentPlanId != null) return fresh

        // Si ya existe el mismo pendiente en otro plan (mismo número,
        // importe y fecha), el gasto se enlaza ahí en vez de abrir uno.
        findMatch(
            db.installmentDao().getPending(),
            fresh.amountCents, fresh.currency, fresh.timestamp, no
        // GMAIL-01c §4.3.2: with a Gmail-provenance extreme the
        // amount+date fit never marks PAID — a verifiable common
        // reference is required.
        )?.takeIf { match ->
            MailReconciliation.mayAutoLinkInstallment(db, fresh, match)
        }?.let { match ->
            val linked = fresh.copy(
                installmentPlanId = match.planId,
                installmentNo = match.number,
                installmentTotal = match.total,
                payMethod = fresh.payMethod ?: "PayPal"
            )
            db.expenseDao().update(linked)
            db.installmentDao().update(
                match.copy(status = InstallmentStatus.PAID, expenseId = fresh.id)
            )
            return linked
        }

        val planned = fresh.copy(installmentPlanId = fresh.id, installmentTotal = total)
        db.expenseDao().update(planned)
        val zone = ZoneId.systemDefault()
        val base = Instant.ofEpochMilli(planned.timestamp).atZone(zone).toLocalDate()

        // Idempotente: solo se insertan los números que falten.
        val existing = db.installmentDao().getByPlan(fresh.id).map { it.number }
        db.installmentDao().insertAll(
            dueDates(base, no, total, chargeDay ?: base.dayOfMonth)
                .filter { (n, _) -> n !in existing }
                .map { (n, date) ->
                    InstallmentEntity(
                        planId = fresh.id,
                        number = n,
                        total = total,
                        amountCents = fresh.amountCents,
                        currency = fresh.currency,
                        merchant = fresh.merchant,
                        categoryId = fresh.categoryId,
                        dueDate = dueMillis(date, zone)
                    )
                }
        )
        backfillPast(db, planned)
        return planned
    }

    /**
     * Los pendientes ya vencidos se enlazan con gastos que ya existían
     * en el historial (el cargo ocurrió antes de marcar el plan).
     */
    private suspend fun backfillPast(db: SpentIADatabase, plan: ExpenseEntity) {
        val planId = plan.installmentPlanId ?: return
        val now = System.currentTimeMillis()
        val pendings = db.installmentDao().getByPlan(planId)
            .filter { it.status == InstallmentStatus.PENDING && it.dueDate < now }
        if (pendings.isEmpty()) return
        val from = pendings.minOf { it.dueDate } - MATCH_BEFORE_MS
        val candidates = db.expenseDao().getBetween(from, now)
            .filter {
                it.id != plan.id && it.type == ExpenseType.EXPENSE &&
                    it.installmentPlanId == null
            }
        pendings.forEach { item ->
            val fitting = candidates.filter {
                it.id != item.expenseId &&
                    abs(it.amountCents - item.amountCents) <= CENTS_TOLERANCE &&
                    it.currency == item.currency &&
                    it.timestamp in
                        (item.dueDate - MATCH_BEFORE_MS)..(item.dueDate + MATCH_AFTER_MS)
            }
            // GMAIL-01c §4.3.2: a Gmail-provenance extreme (movement
            // or mail-born plan) never links by amount+date alone —
            // the charge stays its own movement, pair goes to review.
            var match: com.spentia.app.data.local.entity.ExpenseEntity? = null
            for (cand in fitting) {
                if (MailReconciliation.mayAutoLinkInstallment(db, cand, item)) {
                    match = cand
                    break
                }
            }
            if (match == null) return@forEach
            db.expenseDao().update(
                match.copy(
                    installmentPlanId = planId,
                    installmentNo = item.number,
                    installmentTotal = item.total,
                    payMethod = match.payMethod ?: "PayPal",
                    merchant = match.merchant ?: item.merchant,
                    categoryId = match.categoryId ?: item.categoryId
                )
            )
            db.installmentDao().update(
                item.copy(status = InstallmentStatus.PAID, expenseId = match.id)
            )
        }
    }

    /**
     * Limpieza de pendientes duplicados: solo dentro del MISMO plan
     * (mismo planId y número repetido). Nunca se borran pendientes por
     * similitud entre planes distintos — dos planes legítimos pueden
     * compartir comercio, importe, moneda, número y fecha y aun así
     * ser cargos diferentes; decidir eso es DEDUP-01c.
     */
    suspend fun dedupePending(db: SpentIADatabase) {
        db.installmentDao().deleteOrphanPending()
        db.installmentDao().resyncPendingFromPlans()
        val pending = db.installmentDao().getPending()
        pending.groupBy { it.planId to it.number }.values
            .flatMap { group -> group.sortedBy { it.id }.drop(1) }
            .forEach { db.installmentDao().deleteById(it.id) }
    }

    /** Enlaza un gasto nuevo (capturado o a mano) con su plazo pendiente. */
    suspend fun linkIfMatches(db: SpentIADatabase, expense: ExpenseEntity): ExpenseEntity {
        // Las retenciones PENDING y los cargos RELEASED no participan
        // en la asociación de cuotas (DEDUP-01b).
        if (expense.installmentPlanId != null || expense.chargeState != null ||
            expense.type != ExpenseType.EXPENSE
        ) return expense
        // Guarda DEDUP-01a: solo se enlaza con UN único pendiente
        // plausible. Con varios candidatos (dos planes con mismo importe
        // y fechas cercanas) no se elige el más cercano arbitrariamente
        // — la resolución completa es DEDUP-01c; el pendiente queda para
        // el aviso del día de cobro.
        val fitting = db.installmentDao().getPending().filter {
            it.status == InstallmentStatus.PENDING &&
                abs(it.amountCents - expense.amountCents) <= CENTS_TOLERANCE &&
                it.currency == expense.currency &&
                expense.timestamp in
                    (it.dueDate - MATCH_BEFORE_MS)..(it.dueDate + MATCH_AFTER_MS)
        }
        // GMAIL-01c §4.3.2: a movement with Gmail provenance — or a
        // plan born from a mail — never links by amount+date alone
        // (a same-amount independent purchase stays its own movement;
        // the pair reaches review, the installment stays PENDING).
        val pending = fitting.filter {
            MailReconciliation.mayAutoLinkInstallment(db, expense, it)
        }
        val match = pending.singleOrNull() ?: return expense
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
            .filter {
                it.chargeState == null &&
                    abs(it.amountCents - cents) <= CENTS_TOLERANCE &&
                    it.currency == currency &&
                    now in (it.timestamp - MATCH_BEFORE_MS)..(it.timestamp + MATCH_AFTER_MS)
            }
            // Solo con un único confirmado plausible: con varios no se
            // puede saber a cuál corresponde el cargo (guarda DEDUP-01a).
            .singleOrNull() ?: return null
        // GMAIL-01c §4.3.2: a mail-born plan absorbs nothing by
        // amount+date alone — the charge keeps its own movement.
        confirmed.installmentPlanId?.let { planId ->
            val probeItem = InstallmentEntity(
                planId = planId, number = confirmed.installmentNo ?: 1,
                total = confirmed.installmentTotal ?: DEFAULT_TOTAL,
                amountCents = confirmed.amountCents,
                currency = confirmed.currency, dueDate = confirmed.timestamp,
                status = InstallmentStatus.PAID, expenseId = confirmed.id,
                merchant = confirmed.merchant, categoryId = confirmed.categoryId
            )
            val incoming = ExpenseEntity(
                amountCents = cents, currency = currency,
                sourcePackage = packageName, rawText = content,
                timestamp = now, merchant = null, categoryId = null
            )
            if (!MailReconciliation.mayAutoLinkInstallment(db, incoming, probeItem)) {
                return null
            }
        }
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
                installmentTotal = item.total,
                // FX-01: el tipo es el del día previsto del cargo, no el
                // del instante de confirmación.
                fxDate = com.spentia.app.data.money.FxDates.fxDateOf(item.dueDate)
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
