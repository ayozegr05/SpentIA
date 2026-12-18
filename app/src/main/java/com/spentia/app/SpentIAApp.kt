package com.spentia.app

import android.app.Application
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
            val dates = database.expenseDao().getAll()
                .filter { it.currency != "EUR" }
                .mapTo(mutableSetOf()) {
                    com.spentia.app.data.money.FxDates.of(it)
                }
            fxRates.prefetch(dates)
        }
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
    }
}
