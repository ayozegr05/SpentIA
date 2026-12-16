package com.spentia.app.core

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
 */
object CaptureNotifier {

    const val CHANNEL_ID = "spentia_captures"
    const val EXTRA_EXPENSE_ID = "expense_id"

    fun notify(context: Context, expense: ExpenseEntity) {
        val isIncome = expense.type == "INCOME"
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

        // Formato consciente de la moneda: un gasto en USD no se muestra
        // con símbolo de euro (D13).
        val amount = (if (isIncome) "+" else "-") +
            formatCents(expense.amountCents, expense.currency)
        val merchant = expense.merchant
            ?: com.spentia.app.data.repository.SettingsRepository.KNOWN_PAYMENT_APPS
                .firstOrNull { it.first == expense.sourcePackage }?.second
            ?: expense.sourcePackage

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(if (isIncome) "Nuevo ingreso" else "Nuevo gasto")
            .setContentText("$amount · $merchant")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build()
        // El tag "capture" aísla el espacio de ids: un expense.id nunca
        // pisa una alerta de presupuesto ni un aviso de plazo (D8).
        manager.notify(TAG, expense.id.toInt(), notification)
    }

    private const val TAG = "capture"
}
