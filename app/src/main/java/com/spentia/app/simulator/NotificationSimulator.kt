package com.spentia.app.simulator

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.spentia.app.R
import com.spentia.app.core.BudgetAlerts
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.widget.SpentIAWidget

/**
 * Dos modos de prueba:
 *  - postFakePayment(): publica una notificación real que el propio
 *    NotificationListenerService captura (test end-to-end, requiere el
 *    permiso de acceso a notificaciones concedido).
 *  - insertDirect(): ejecuta la misma pipeline de captura sin notificación
 *    (funciona siempre, incluso sin permiso).
 */
object NotificationSimulator {

    private const val CHANNEL_ID = "spentia_simulator"

    val samples = listOf(
        Triple("Trade Republic", "Pago de 2,40 € en REPSOL", "de.traderepublic.app"),
        Triple("Google Wallet", "Has pagado 45,20 € en CEPSA", "com.google.android.apps.walletnfcrel"),
        Triple("Trade Republic", "Pago de 60,00 € en CROSSFIT BOX", "de.traderepublic.app"),
        Triple("Google Wallet", "Compra de 12,99 € en CINESA", "com.google.android.apps.walletnfcrel")
    )

    fun postFakePayment(context: Context, title: String, text: String) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Simulador SpentIA", NotificationManager.IMPORTANCE_HIGH)
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        manager.notify((System.currentTimeMillis() % 10_000).toInt(), notification)
    }

    suspend fun insertDirect(
        context: Context,
        packageName: String,
        title: String,
        text: String
    ): Boolean {
        val db = SpentIADatabase.get(context)
        return when (val result = PaymentCapture.process(db, packageName, title, text)) {
            is PaymentCapture.CaptureResult.Inserted -> {
                BudgetAlerts.checkAndNotify(context, db, result.expense)
                SpentIAWidget.updateAll(context)
                true
            }
            is PaymentCapture.CaptureResult.Merged -> {
                SpentIAWidget.updateAll(context)
                true
            }
            else -> false
        }
    }
}
