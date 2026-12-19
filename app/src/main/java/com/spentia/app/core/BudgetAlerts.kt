package com.spentia.app.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.spentia.app.R
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.money.convertedNet
import com.spentia.app.data.money.fxKeys
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.SettingsRepository
import java.util.Calendar
import java.util.Locale

/**
 * Alertas locales de presupuesto: notifica exactamente una vez por
 * umbral (80% / 100%) cuando el gasto mensual NETO de una categoría —
 * gasto menos devoluciones y reembolsos convertidos a EUR — lo cruza.
 *
 * Integridad con tipos pendientes (FX-01):
 * - Un movimiento de GASTO sin tipo solo puede profundizar un cruce:
 *   si el conocido ya cruza el umbral la alerta es cierta y dispara
 *   con el sufijo "(parcial)"; si no cruza, se difiere.
 * - Una devolución/reembolso sin tipo PUEDE invalidar el cruce:
 *   se difiere siempre hasta que su tipo se resuelva.
 * - Marcadores persistentes (SharedPreferences): ni alertas perdidas
 *   ni duplicadas tras reinicio de proceso; se limpian en una
 *   restauración exitosa para que ids reutilizados no silencien
 *   alertas legítimas.
 */
object BudgetAlerts {

    const val CHANNEL_ID = "spentia_budget_alerts"
    private const val BIT_80 = 1
    private const val BIT_100 = 2

    suspend fun checkAndNotify(
        context: Context,
        db: SpentIADatabase,
        settings: SettingsRepository,
        fxRates: FxRateRepository,
        expense: ExpenseEntity
    ) {
        if (expense.type == "INCOME") return
        checkCategory(
            context, db, settings, fxRates,
            expense.categoryId, expense.timestamp
        )
    }

    /**
     * Evalúa una categoría en el mes de [timestamp] (alta, edición o
     * borrado manuales también disparan la política — FX-01 audit r1).
     */
    suspend fun checkCategory(
        context: Context,
        db: SpentIADatabase,
        settings: SettingsRepository,
        fxRates: FxRateRepository,
        categoryId: Long?,
        timestamp: Long = System.currentTimeMillis()
    ) {
        val catId = categoryId ?: return
        val cal = Calendar.getInstance().apply { timeInMillis = timestamp }
        evaluate(context, db, settings, fxRates, catId, cal)
    }

    /**
     * Reevaluación diferida: cuando un lote de tipos se resuelve, cada
     * categoría pendiente se evalúa UNA vez contra su total completo —
     * nunca por movimiento resuelto.
     */
    suspend fun evaluatePending(
        context: Context,
        db: SpentIADatabase,
        settings: SettingsRepository,
        fxRates: FxRateRepository
    ) {
        for (key in settings.pendingBudgetKeys()) {
            val parts = key.removePrefix("budget_pending:").split(":")
            val categoryId = parts.getOrNull(0)?.toLongOrNull() ?: continue
            val monthKey = parts.getOrNull(1) ?: continue
            val cal = Calendar.getInstance().apply {
                set(Calendar.YEAR, monthKey.substringBefore('-').toInt())
                set(Calendar.MONTH, monthKey.substringAfter('-').toInt() - 1)
            }
            evaluate(context, db, settings, fxRates, categoryId, cal)
        }
    }

    private suspend fun evaluate(
        context: Context,
        db: SpentIADatabase,
        settings: SettingsRepository,
        fxRates: FxRateRepository,
        categoryId: Long,
        cal: Calendar
    ) {
        val category = db.categoryDao().getById(categoryId) ?: return
        val budget = category.budgetCents?.takeIf { it > 0 } ?: return

        val monthKey = "%04d-%02d".format(
            cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1
        )
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val from = cal.timeInMillis
        cal.add(Calendar.MONTH, 1)
        val to = cal.timeInMillis - 1

        val month = db.expenseDao().getBetween(from, to)
            .filter { it.categoryId == categoryId }
        val rates = fxRates.ratesFor(month.fxKeys().map { it.first }.toSet())
        val totals = month.convertedNet(rates)
        val net = totals.knownCents

        // Deferral: sin tipo de un OFFSET puede invalidar el cruce —
        // se difiere. Sin tipo de gasto sin cruce cierto — también.
        if (totals.missingOffsets > 0 ||
            (totals.missingCount > 0 && net < budget * 4 / 5)
        ) {
            settings.setBudgetPending(categoryId, monthKey, true)
            return
        }
        // Mientras quede ALGÚN importe sin tipo el grupo sigue
        // pendiente: la alerta parcial que dispara no puede cerrar la
        // evaluación — al resolverse el tipo debe reevaluarse el
        // umbral superior (80% parcial -> 100% real, FX-01 audit r2).
        settings.setBudgetPending(categoryId, monthKey, totals.missingCount > 0)

        val partial = totals.missingCount > 0
        val suffix = if (partial) " (parcial: ${totals.missingCount} sin tipo)" else ""
        val mask = settings.budgetAlertMask(categoryId, monthKey)

        val alert: String?
        val bit: Int
        when {
            net >= budget && mask and BIT_100 == 0 -> {
                alert = "Has superado el presupuesto de ${category.name}: " +
                    "${euros(net)} de ${euros(budget)} este mes$suffix."
                bit = BIT_100
            }
            net >= budget * 4 / 5 && mask and BIT_80 == 0 -> {
                alert = "Llevas el 80% del presupuesto de ${category.name}: " +
                    "${euros(net)} de ${euros(budget)}$suffix."
                bit = BIT_80
            }
            else -> return
        }
        settings.setBudgetAlertMask(categoryId, monthKey, mask or bit)
        notify(context, category.name, alert!!, categoryId.toInt())
    }

    private fun notify(context: Context, title: String, text: String, notificationId: Int) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Alertas de presupuesto", NotificationManager.IMPORTANCE_HIGH)
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Presupuesto · $title")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        // Tag propio: los ids de categoría no colisionan con gastos ni
        // plazos (D8).
        manager.notify(TAG, notificationId, notification)
    }

    private const val TAG = "budget"

    private fun euros(cents: Long): String =
        String.format(Locale("es", "ES"), "%.2f €", cents / 100.0)
}
