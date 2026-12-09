package com.spentia.app.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.spentia.app.data.repository.SettingsRepository
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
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

@AndroidEntryPoint
class PaymentNotificationListener : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Inject
    lateinit var settings: SettingsRepository

    @Inject
    lateinit var db: SpentIADatabase

    override fun onNotificationPosted(sbn: StatusBarNotification) {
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

        // De Gmail solo interesan los correos de PayPal: el resto ni se
        // registra para no llenar la bitácora de correo personal.
        if (sbn.packageName == PaymentCapture.GMAIL_PKG &&
            !PaymentCapture.isPaypalMail(sbn.packageName, title)
        ) return

        val logTs = NotificationLogger.log(applicationContext, sbn.packageName, title, text)

        scope.launch {
            val result = try {
                PaymentCapture.process(
                    db, sbn.packageName, title, text, settings.ignoreKeywords.value
                )
            } catch (e: Exception) {
                NotificationLogger.setResult(
                    applicationContext, logTs,
                    "✗ error interno: ${e.javaClass.simpleName}"
                )
                return@launch
            }
            NotificationLogger.setResult(
                applicationContext, logTs,
                when (result) {
                    is PaymentCapture.CaptureResult.Inserted -> "✓ capturado"
                    is PaymentCapture.CaptureResult.Merged -> "⇄ fusionado"
                    is PaymentCapture.CaptureResult.Discarded -> "✗ ${result.reason}"
                }
            )
            when (result) {
                is PaymentCapture.CaptureResult.Inserted -> {
                    CaptureNotifier.notify(applicationContext, result.expense)
                    BudgetAlerts.checkAndNotify(applicationContext, db, result.expense)
                    SpentIAWidget.updateAll(applicationContext)
                }
                // Fusionado: el gasto ya existía (p.ej. Wallet + banco) y se
                // enriqueció con la mejor fuente. Sin notificación duplicada.
                is PaymentCapture.CaptureResult.Merged ->
                    SpentIAWidget.updateAll(applicationContext)
                else -> Unit
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
