package com.spentia.app

import android.app.Application
import com.spentia.app.core.InstallmentReminders
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.GeminiRepository
import com.spentia.app.data.repository.MerchantRuleRepository
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.data.repository.TripRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SpentIAApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database by lazy { SpentIADatabase.get(this) }
    val expenseRepository by lazy { ExpenseRepository(database.expenseDao()) }
    val merchantRuleRepository by lazy { MerchantRuleRepository(database.merchantRuleDao()) }
    val categoryRepository by lazy { CategoryRepository(database, database.categoryDao()) }
    val settingsRepository by lazy { SettingsRepository(this) }
    val tripRepository by lazy { TripRepository(database, database.tripDao()) }
    val geminiRepository by lazy {
        GeminiRepository(expenseRepository, categoryRepository, tripRepository)
    }

    override fun onCreate() {
        super.onCreate()
        appScope.launch { database.expenseDao().clearLegacyScanNotes() }
        appScope.launch {
            com.spentia.app.core.InstallmentPlans.dedupePending(database)
        }
        InstallmentReminders.schedule(this)
    }
}
