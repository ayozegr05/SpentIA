package com.spentia.app.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.spentia.app.MainActivity
import com.spentia.app.R
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.ui.util.formatCents

/**
 * Notificación local de confirmación cuando se captura un movimiento:
 * "Nuevo gasto: -45,19 € · Plenergy" / "Nuevo ingreso: +1,00 €".
 * La liquidación de una retención actualiza la tarjeta existente en
 * silencio; la liberación la retira (DEDUP-01b).
 */
object CaptureNotifier {

    const val CHANNEL_ID = "spentia_captures"
    const val EXTRA_EXPENSE_ID = "expense_id"

    fun notify(context: Context, expense: ExpenseEntity) {
        // FX-01: los cuatro tipos tienen nombre propio — una devolución
        // o un reembolso compartido nunca se anuncia como "ingreso".
        val (title, sign) = when (expense.type) {
            "INCOME" -> "Nuevo ingreso" to "+"
            "REFUND" -> "Nueva devolución" to "+"
            "REIMBURSEMENT" -> "Nuevo reembolso" to "+"
            else -> "Nuevo gasto" to "-"
        }
        val amount = sign + formatCents(expense.amountCents, expense.currency)
        post(
            context, expense,
            title = title,
            text = "$amount · ${merchantOf(expense)}",
            onlyAlertOnce = false
        )
    }

    /**
     * Liquidación aplicada: refresca la tarjeta del movimiento con el
     * importe definitivo — silenciosa (sin sonido ni vibración) y solo
     * si la tarjeta original sigue activa (si el usuario ya la
     * descartó, no reaparece).
     */
    fun updateAdjusted(context: Context, expense: ExpenseEntity) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        val active = manager.activeNotifications.any {
            it.tag == TAG && it.id == expense.id.toInt()
        }
        if (!active) return
        post(
            context, expense,
            title = "Gasto actualizado",
            text = "-${formatCents(expense.amountCents, expense.currency)} " +
                "· ${merchantOf(expense)}",
            onlyAlertOnce = true
        )
    }

    /** Retención liberada: retira la tarjeta del movimiento. */
    fun cancel(context: Context, expenseId: Long) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        manager.cancel(TAG, expenseId.toInt())
    }

    private fun post(
        context: Context,
        expense: ExpenseEntity,
        title: String,
        text: String,
        onlyAlertOnce: Boolean
    ) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Movimientos capturados",
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )

        val openApp = PendingIntent.getActivity(
            context,
            expense.id.toInt(),
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_EXPENSE_ID, expense.id)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setOnlyAlertOnce(onlyAlertOnce)
            .build()
        // El tag "capture" aísla el espacio de ids: un expense.id nunca
        // pisa una alerta de presupuesto ni un aviso de plazo (D8).
        manager.notify(TAG, expense.id.toInt(), notification)
    }

    private fun merchantOf(expense: ExpenseEntity): String =
        expense.merchant
            ?: com.spentia.app.data.repository.SettingsRepository.KNOWN_PAYMENT_APPS
                .firstOrNull { it.first == expense.sourcePackage }?.second
            ?: expense.sourcePackage

    private const val TAG = "capture"
}
