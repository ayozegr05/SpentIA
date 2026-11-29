package com.spentia.app.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.spentia.app.SpentIAApp
import com.spentia.app.core.BudgetAlerts
import com.spentia.app.core.CaptureNotifier
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.repository.NotificationLogger
import com.spentia.app.widget.SpentIAWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class PaymentNotificationListener : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val settings = (application as? SpentIAApp)?.settingsRepository ?: return
        if (!settings.isPackageEnabled(sbn.packageName)) return

        // Las notificaciones propias de captura/alerta llevan importe y se
        // recapturarian en bucle: se descartan antes de procesar nada.
        if (sbn.packageName == packageName &&
            sbn.notification.channelId in setOf(
                CaptureNotifier.CHANNEL_ID,
                BudgetAlerts.CHANNEL_ID
            )
        ) return

        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            )?.toString()

        NotificationLogger.log(applicationContext, sbn.packageName, title, text)

        scope.launch {
            val db = SpentIADatabase.get(applicationContext)
            PaymentCapture.process(db, sbn.packageName, title, text)
                ?.let {
                    CaptureNotifier.notify(applicationContext, it)
                    BudgetAlerts.checkAndNotify(applicationContext, db, it)
                    SpentIAWidget.updateAll(applicationContext)
                }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
