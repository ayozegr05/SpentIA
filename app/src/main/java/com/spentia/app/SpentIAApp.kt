package com.spentia.app

import android.app.Application
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.GeminiRepository
import com.spentia.app.data.repository.MerchantRuleRepository
import com.spentia.app.data.repository.SettingsRepository

class SpentIAApp : Application() {

    val database by lazy { SpentIADatabase.get(this) }
    val expenseRepository by lazy { ExpenseRepository(database.expenseDao()) }
    val merchantRuleRepository by lazy { MerchantRuleRepository(database.merchantRuleDao()) }
    val categoryRepository by lazy { CategoryRepository(database, database.categoryDao()) }
    val settingsRepository by lazy { SettingsRepository(this) }
    val geminiRepository by lazy { GeminiRepository(expenseRepository, categoryRepository) }
}
