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

    @Inject
    lateinit var fxRates: com.spentia.app.data.repository.FxRateRepository

    override fun onCreate() {
        super.onCreate()
        // GMAIL-01c §4.5/§4.5.1: coexistence probes against the real
        // connection state. The API-active check reads the durable
        // flag; the consent is the explicit user mode decision.
        PaymentCapture.gmailApiConnectedProbe = {
            applicationContext.getSharedPreferences(
                "gmail_connection", MODE_PRIVATE
            ).getBoolean("connected", false)
        }
        PaymentCapture.gmailAutoCaptureConsentedProbe = {
            com.spentia.app.data.gmail.GmailNotifConsent.isConsented(applicationContext)
        }
        PaymentCapture.gmailApiEraProbe = {
            com.spentia.app.data.gmail.GmailEra.wasEverConnected(applicationContext)
        }
    }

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

        val logId = NotificationLogger.log(applicationContext, sbn.packageName, title, text)

        scope.launch {
            val result = try {
                PaymentCapture.process(
                    db, sbn.packageName, title, text,
                    settings.ignoreKeywords.value, sbn.key, sbn.postTime
                )
            } catch (e: Exception) {
                NotificationLogger.setResult(
                    applicationContext, logId,
                    "✗ error interno: ${e.javaClass.simpleName}"
                )
                return@launch
            }
            val summary = when (result) {
                is PaymentCapture.CaptureResult.Inserted ->
                    "✓ capturado #${result.expense.id}"
                is PaymentCapture.CaptureResult.Merged ->
                    "⇄ fusionado #${result.expense.id}"
                is PaymentCapture.CaptureResult.Adjusted ->
                    "↕ liquidado #${result.expense.id}"
                is PaymentCapture.CaptureResult.Released ->
                    "⊘ liberado #${result.expense.id}"
                is PaymentCapture.CaptureResult.Discarded -> "✗ ${result.reason}"
                PaymentCapture.CaptureResult.Replayed -> "↻ reenvío (ya procesado)"
            }
            when (result) {
                is PaymentCapture.CaptureResult.Inserted -> {
                    CaptureNotifier.notify(applicationContext, result.expense)
                    // Una retención PENDING no es gasto definitivo: la
                    // alerta de presupuesto se evalúa al liquidar, con
                    // el importe final (DEDUP-01b, auditoría §6).
                    if (result.expense.chargeState == null) {
                        BudgetAlerts.checkAndNotify(
                            applicationContext, db, settings, fxRates,
                            result.expense
                        )
                    }
                    SpentIAWidget.updateAll(applicationContext)
                    NotificationLogger.setResult(
                        applicationContext, logId,
                        "$summary · push #${result.expense.id}"
                    )
                }
                // Liquidación/liberación tras el commit de Room: la
                // tarjeta del movimiento se actualiza o se retira, sin
                // nueva alerta (DEDUP-01b).
                is PaymentCapture.CaptureResult.Adjusted -> {
                    CaptureNotifier.updateAdjusted(applicationContext, result.expense)
                    BudgetAlerts.checkAndNotify(
                        applicationContext, db, settings, fxRates,
                        result.expense
                    )
                    SpentIAWidget.updateAll(applicationContext)
                    NotificationLogger.setResult(applicationContext, logId, summary)
                }
                is PaymentCapture.CaptureResult.Released -> {
                    CaptureNotifier.cancel(applicationContext, result.expense.id)
                    SpentIAWidget.updateAll(applicationContext)
                    NotificationLogger.setResult(applicationContext, logId, summary)
                }
                // Fusionado: el gasto ya existía (p.ej. Wallet + banco) y se
                // enriqueció con la mejor fuente. Sin notificación duplicada.
                is PaymentCapture.CaptureResult.Merged -> {
                    SpentIAWidget.updateAll(applicationContext)
                    NotificationLogger.setResult(applicationContext, logId, summary)
                }
                else -> NotificationLogger.setResult(applicationContext, logId, summary)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
