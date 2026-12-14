package com.spentia.app.ui.settings

import androidx.lifecycle.ViewModel
import android.content.Context
import com.spentia.app.data.local.SpentIADatabase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import com.spentia.app.core.InstallmentReminders
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.widget.SpentIAWidget
import kotlinx.coroutines.flow.StateFlow

@HiltViewModel
class AjustesViewModel @Inject constructor(
    private val db: SpentIADatabase,
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository
) : ViewModel() {

    val packages: StateFlow<Set<String>> = settings.paymentPackages

    val ignoreKeywords: StateFlow<Set<String>> = settings.ignoreKeywords

    val ticketScanConsent: StateFlow<Boolean> = settings.ticketScanConsent

    fun setTicketScanConsent(granted: Boolean) =
        settings.setTicketScanConsent(granted)

    fun toggle(packageName: String, enabled: Boolean) =
        settings.setPackageEnabled(packageName, enabled)

    fun addCustom(packageName: String) = settings.addCustomPackage(packageName)

    fun addIgnore(keyword: String) = settings.addIgnoreKeyword(keyword)

    fun removeIgnore(keyword: String) = settings.removeIgnoreKeyword(keyword)

    suspend fun exportBackup(): BackupManager.ExportResult = BackupManager.export(db)

    suspend fun restoreBackup(
        json: String,
        confirmLegacy: Boolean = false
    ): BackupManager.RestoreResult {
        // The lock + generation bump make notification actions atomic
        // relative to the destructive replace: an action already in
        // flight either completes on the old data before the restore
        // begins, or observes the bumped generation and refuses.
        return InstallmentReminders.withRestoreLock {
            val result = BackupManager.restore(db, json, confirmLegacy)
            if (result is BackupManager.RestoreResult.Success) {
                InstallmentReminders.bumpGeneration(context)
                SpentIAWidget.updateAll(context)
                // Previously issued notifications reference rows the
                // restore replaced; actions are generation-invalidated
                // anyway, but the visible prompts must not keep asking
                // about the old database.
                (context.getSystemService(Context.NOTIFICATION_SERVICE)
                    as android.app.NotificationManager).cancelAll()
            }
            result
        }
    }


}
