package com.spentia.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.spentia.app.SpentIAApp
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.widget.SpentIAWidget
import kotlinx.coroutines.flow.StateFlow

class AjustesViewModel(
    private val app: SpentIAApp,
    private val settings: SettingsRepository
) : ViewModel() {

    val packages: StateFlow<Set<String>> = settings.paymentPackages

    val ignoreKeywords: StateFlow<Set<String>> = settings.ignoreKeywords

    fun toggle(packageName: String, enabled: Boolean) =
        settings.setPackageEnabled(packageName, enabled)

    fun addCustom(packageName: String) = settings.addCustomPackage(packageName)

    fun addIgnore(keyword: String) = settings.addIgnoreKeyword(keyword)

    fun removeIgnore(keyword: String) = settings.removeIgnoreKeyword(keyword)

    suspend fun exportBackup(): String = BackupManager.export(app.database)

    suspend fun restoreBackup(json: String): Boolean {
        val ok = BackupManager.restore(app.database, json)
        if (ok) SpentIAWidget.updateAll(app)
        return ok
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as SpentIAApp
                AjustesViewModel(app, app.settingsRepository)
            }
        }
    }
}
