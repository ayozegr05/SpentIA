package com.spentia.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import com.spentia.app.core.InstallmentReminders
import com.spentia.app.data.local.SpentIADatabase
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@HiltAndroidApp
class SpentIAApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Inject
    lateinit var database: SpentIADatabase

    @Inject
    lateinit var fxRates: com.spentia.app.data.repository.FxRateRepository

    @Inject
    lateinit var settings: com.spentia.app.data.repository.SettingsRepository

    override fun onCreate() {
        super.onCreate()
        // GMAIL-01c §4.5.1: backup v8 carries the notification
        // auto-capture consent as non-sensitive mode metadata — wired
        // once here so manual exports, auto backups and recovery
        // snapshots all include it, and every restore applies it.
        com.spentia.app.data.repository.BackupManager.gmailNotifConsentProvider = {
            com.spentia.app.data.gmail.GmailNotifConsent.isConsented(this)
        }
        com.spentia.app.data.repository.BackupManager.gmailNotifConsentRestorer = { value ->
            com.spentia.app.data.gmail.GmailNotifConsent.restore(this, value)
        }
        com.spentia.app.data.repository.BackupManager.gmailApiEraProvider = {
            com.spentia.app.data.gmail.GmailEra.wasEverConnected(this)
        }
        com.spentia.app.data.repository.BackupManager.gmailApiEraRestorer = { value ->
            com.spentia.app.data.gmail.GmailEra.restore(this, value)
        }
        appScope.launch { database.expenseDao().clearLegacyScanNotes() }
        appScope.launch {
            com.spentia.app.core.InstallmentPlans.dedupePending(database)
        }
        appScope.launch {
            // Retenciones vencidas (48 h sin ajuste ni liberación) se
            // promueven a liquidadas — no son confirmación del banco,
            // es el fallback documentado para no ocultar dinero
            // reservado de los totales reales (DEDUP-01b).
            com.spentia.app.core.HoldPatterns.settleStaleHolds(database)
        }
        appScope.launch {
            // FX-01: prefetch de las fechas de referencia necesarias y
            // revalidación de tipos provisionales — una pasada por
            // arranque, sin polling.
            fxRates.prefetch(neededFxDates())
        }
        // FX-01 audit r1 — triggers externos de revalidación, cada uno
        // acotado a una pasada por evento y coalescido por fecha:
        // restauración de conectividad y rollover de día.
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
        cm.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    appScope.launch {
                        fxRates.afterExternalEvent(neededFxDates())
                    }
                }
            }
        )
        registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    appScope.launch {
                        fxRates.afterExternalEvent(neededFxDates())
                    }
                }
            },
            IntentFilter(Intent.ACTION_DATE_CHANGED)
        )
        appScope.launch {
            // Cuando un lote de tipos se resuelve, las categorías con
            // evaluación presupuestaria diferida se reevalúan una vez.
            fxRates.changes.collect {
                com.spentia.app.core.BudgetAlerts.evaluatePending(
                    this@SpentIAApp, database, settings, fxRates
                )
            }
        }
        InstallmentReminders.schedule(this)
        com.spentia.app.core.AutoBackups.schedule(this)
        appScope.launch {
            // BAK-02b: resuelve snapshots pre-restore pendientes de una
            // muerte entre commit y promoción — solo mueve/borra
            // ficheros, nunca restaura datos.
            com.spentia.app.core.RestoreRecovery.reconcile(
                this@SpentIAApp, database
            )
        }
    }

    private suspend fun neededFxDates(): Set<String> =
        database.expenseDao().getAll()
            .filter { it.currency != "EUR" }
            .mapTo(mutableSetOf()) {
                com.spentia.app.data.money.FxDates.of(it)
            }
}
