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
        InstallmentReminders.schedule(this)
    }
}
