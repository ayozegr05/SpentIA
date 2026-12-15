package com.spentia.app.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.spentia.app.R
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import java.util.Calendar
import java.util.Locale

/**
 * Alertas locales de presupuesto: notifica exactamente una vez cuando el
 * gasto mensual de una categoría cruza el 80% o el 100% de su presupuesto.
 */
object BudgetAlerts {

    const val CHANNEL_ID = "spentia_budget_alerts"

    suspend fun checkAndNotify(context: Context, db: SpentIADatabase, expense: ExpenseEntity) {
        if (expense.type == "INCOME") return
        val categoryId = expense.categoryId ?: return
        val category = db.categoryDao().getById(categoryId) ?: return
        val budget = category.budgetCents?.takeIf { it > 0 } ?: return

        val (from, to) = currentMonthRange()
        val total = db.expenseDao().sumCategoryBetween(categoryId, from, to)
        val previous = total - expense.amountCents

        val alert = when {
            previous < budget && total >= budget ->
                "Has superado el presupuesto de ${category.name}: " +
                    "${euros(total)} de ${euros(budget)} este mes."
            previous < budget * 4 / 5 && total >= budget * 4 / 5 ->
                "Llevas el 80% del presupuesto de ${category.name}: " +
                    "${euros(total)} de ${euros(budget)}."
            else -> null
        } ?: return

        notify(context, category.name, alert, categoryId.toInt())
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

    private fun currentMonthRange(): Pair<Long, Long> {
        val cal = Calendar.getInstance()
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val from = cal.timeInMillis
        cal.add(Calendar.MONTH, 1)
        return from to cal.timeInMillis - 1
    }
}
