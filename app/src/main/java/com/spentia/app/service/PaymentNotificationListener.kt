package com.spentia.app.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class PaymentNotificationListener : NotificationListenerService() {

    companion object {
        /**
         * Paquetes de pago escuchados. "com.spentia.app" permite probar el
         * flujo completo end-to-end con notificaciones del simulador.
         */
        val PAYMENT_PACKAGES = setOf(
            "com.traderepublic.app",
            "com.google.android.apps.walletnfcrel",
            "com.spentia.app"
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in PAYMENT_PACKAGES) return

        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            )?.toString()

        scope.launch {
            PaymentCapture.process(
                SpentIADatabase.get(applicationContext),
                sbn.packageName,
                title,
                text
            )
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
