package com.spentia.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.spentia.app.SpentIAApp
import com.spentia.app.data.repository.SettingsRepository
import kotlinx.coroutines.flow.StateFlow

class AjustesViewModel(
    private val settings: SettingsRepository
) : ViewModel() {

    val packages: StateFlow<Set<String>> = settings.paymentPackages

    fun toggle(packageName: String, enabled: Boolean) =
        settings.setPackageEnabled(packageName, enabled)

    fun addCustom(packageName: String) = settings.addCustomPackage(packageName)

    companion object {
        val Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as SpentIAApp
                AjustesViewModel(app.settingsRepository)
            }
        }
    }
}
