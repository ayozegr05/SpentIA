package com.spentia.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import com.spentia.app.data.local.SpentIADatabase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import com.spentia.app.core.InstallmentReminders
import com.spentia.app.core.MerchantAliases
import com.spentia.app.core.RestoreRecovery
import com.spentia.app.data.gmail.GmailConnectionManager
import com.spentia.app.data.gmail.GmailConnectionState
import com.spentia.app.data.gmail.GmailDisconnectOutcome
import com.spentia.app.data.local.entity.MerchantAliasEntity
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.widget.SpentIAWidget
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@HiltViewModel
class AjustesViewModel @Inject constructor(
    private val db: SpentIADatabase,
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
    private val fxRates: FxRateRepository,
    private val gmail: GmailConnectionManager
) : ViewModel() {

    /** Export payload awaiting the CreateDocument result (plain JSON or
     *  encrypted envelope). Lives in the ViewModel — not in remember —
     *  so an Activity recreated while the SAF picker was open still
     *  finds it. Memory only: never copied to SavedStateHandle, Bundle,
     *  preferences or logs. */
    internal var pendingExport by mutableStateOf<String?>(null)

    /** Single-owner backup gate. ViewModel-scoped so Activity
     *  recreation keeps the owner token a pending SAF picker callback
     *  will look up. */
    internal val pickerGate = PickerOpGate()

    /** Coroutine holding the gate's worker phase. Composition-scoped
     *  jobs die when the Activity is recreated while this ViewModel —
     *  and the gate — live on; tracked here so an orphaned operation
     *  can be detected and abandoned. */
    internal var activeJob: Job? = null

    /** Frees the gate when its worker died with the old composition —
     *  e.g. a rotation mid-write. A pending SAF picker is never
     *  orphaned: its callback may still arrive. Returns true when an
     *  orphaned operation was abandoned so the UI can inform. */
    internal fun reconcileOrphanedBackupOp(): Boolean =
        pickerGate.abandonIfOrphaned(activeJob?.isActive == true).also { abandoned ->
            if (abandoned) pendingExport = null
        }

    val packages: StateFlow<Set<String>> = settings.paymentPackages

    val ignoreKeywords: StateFlow<Set<String>> = settings.ignoreKeywords

    val ticketScanConsent: StateFlow<Boolean> = settings.ticketScanConsent

    fun setTicketScanConsent(granted: Boolean) =
        settings.setTicketScanConsent(granted)

    // ---------- GMAIL-01a: conexión Gmail API ----------

    val gmailState: StateFlow<GmailConnectionState> = gmail.state

    /** Identidad + autorización gmail.readonly: selector de cuenta
     *  (Credential Manager) → authorize(); puede devolver un consent
     *  PendingIntent que la UI lanza. Solo al pulsar "Conectar Gmail"
     *  — consentimiento incremental, nunca en onboarding. */
    suspend fun startGmailConnect(activity: android.app.Activity) =
        gmail.startConnect(activity)

    suspend fun onGmailConsentResult(
        activity: android.app.Activity,
        data: android.content.Intent?
    ) = gmail.onConsentResult(activity, data)

    fun disconnectGmail(
        activity: android.app.Activity,
        onDone: (GmailDisconnectOutcome) -> Unit
    ) = viewModelScope.launch(Dispatchers.IO) {
        val outcome = gmail.disconnect(activity)
        kotlinx.coroutines.withContext(Dispatchers.Main) { onDone(outcome) }
    }

    /** Reintento explícito de una revocación remota pendiente. La
     *  cuenta queda retenida justamente para poder reintentarla. */
    fun retryGmailRevocation(
        activity: android.app.Activity,
        onDone: (GmailDisconnectOutcome) -> Unit
    ) = viewModelScope.launch(Dispatchers.IO) {
        val outcome = gmail.retryRevocation(activity)
        kotlinx.coroutines.withContext(Dispatchers.Main) { onDone(outcome) }
    }

    /** Revalidación al abrir Ajustes: transparente si el token sigue
     *  vivo; necesidad de consentimiento → AUTH_REQUIRED; error
     *  temporal → sin cambios. */
    fun revalidateGmail(activity: android.app.Activity) =
        viewModelScope.launch(Dispatchers.IO) {
            gmail.revalidate(activity)
        }

    fun toggle(packageName: String, enabled: Boolean) =
        settings.setPackageEnabled(packageName, enabled)

    fun addCustom(packageName: String) = settings.addCustomPackage(packageName)

    fun addIgnore(keyword: String) = settings.addIgnoreKeyword(keyword)

    fun removeIgnore(keyword: String) = settings.removeIgnoreKeyword(keyword)

    /** Null when another backup operation is already running — the
     *  caller was refused, not queued. */
    suspend fun exportBackup(): BackupManager.ExportResult? =
        BackupManager.exclusiveOp { BackupManager.export(db) }

    // ---------- DEDUP-04c: alias comerciales confirmados ----------

    var merchantAliases by mutableStateOf<List<MerchantAliasEntity>>(emptyList())
        private set

    fun loadAliases() = viewModelScope.launch(Dispatchers.IO) {
        merchantAliases = MerchantAliases.list(db)
    }

    /** Revocación explícita — borra la correspondencia; las uniones
     *  anteriores no se deshacen (se deshacen una a una en
     *  Conciliaciones). */
    fun revokeAlias(aliasId: Long) = viewModelScope.launch(Dispatchers.IO) {
        MerchantAliases.revoke(db, aliasId)
        merchantAliases = MerchantAliases.list(db)
    }

    fun recoveryStatus(): RestoreRecovery.Status = RestoreRecovery.status(context)

    /** Null when another backup operation is already running — a
     *  second restore can never start before the first finishes, so
     *  it can never overwrite that restore's recovery snapshot. */
    suspend fun restoreBackup(
        json: String,
        confirmLegacy: Boolean = false
    ): BackupManager.RestoreResult? = BackupManager.exclusiveOp {
        // The lock serializes this against notification actions; the
        // generation bump is durable BEFORE the destructive replace, so
        // a crash can never leave restored rows exposed to stale intents
        // — at worst, pre-issued actions die against preserved data.
        // BAK-02b: the same pre-write hook stages the validated
        // recovery snapshot inside the destructive transaction — if it
        // cannot be persisted the restore is aborted and the current
        // data is preserved. The staged file carries the restore's
        // durable op marker and is promoted to the live slot ONLY on
        // success: a failed or cancelled restore keeps the previous
        // slot, and a crash between commit and promotion is reconciled
        // on restart.
        InstallmentReminders.withRestoreLock {
            // Resolve any staged snapshot a dead process left behind
            // BEFORE this restore's try/capture — under the same lock,
            // so reconciliation can never race the restore it
            // precedes. If a pending stays UNRESOLVED the restore is
            // blocked: capture() would delete a snapshot that might
            // belong to a committed restore. This check sits outside
            // the try so a cancellation or transient failure here
            // never reaches discardPending.
            if (RestoreRecovery.reconcileLocked(context, db) ==
                RestoreRecovery.ReconcileOutcome.Unresolved
            ) {
                return@withRestoreLock BackupManager.RestoreResult.Failed
            }
            try {
                val result = BackupManager.restore(db, json, confirmLegacy) {
                    InstallmentReminders.bumpGeneration(context) &&
                        RestoreRecovery.capture(context, db)
                }
                // Promotion is the only path that makes the staged
                // snapshot live, and even then it verifies the commit
                // marker — never file existence. If the move fails,
                // promote() already dropped the stale slot and keeps
                // the pending so reconcile() can retry on a later run.
                if (result is BackupManager.RestoreResult.Success) {
                    RestoreRecovery.promote(context, db)
                } else {
                    RestoreRecovery.discardPending(context)
                }
                afterRestore(result)
                result
            } catch (e: CancellationException) {
                // Cancellation is not an error to recover from:
                // rethrow immediately — NO promotion retry (a second
                // attempt succeeding would consume the pending and
                // replace the live slot despite cancellation) and no
                // cleanup. Pending and slot stay for reconciliation.
                throw e
            } catch (e: Exception) {
                // Commit outcome is uncertain: staging is NEVER
                // discarded solely because an exception occurred — a
                // pending belonging to a COMMITTED restore must
                // survive. Resolve it by durable marker evidence
                // (committed -> promote, rolled back -> delete,
                // undecidable -> keep for the next reconcile). If
                // even that fails the pendings stay untouched.
                try {
                    RestoreRecovery.promote(context, db)
                } catch (ignored: Exception) {
                    // transient — reconcile() resolves them later
                }
                throw e
            }
        }
    }

    /**
     * BAK-02b undo: restores the pre-restore snapshot through the same
     * validated path and generation lock. The slot is NOT rewritten
     * during undo (the state being undone must not overwrite it) and
     * is only consumed after the restore succeeds — a failed or
     * cancelled undo keeps recovery available. Null when another
     * backup operation is already running.
     */
    suspend fun undoRestore(): BackupManager.RestoreResult? =
        BackupManager.exclusiveOp {
            InstallmentReminders.withRestoreLock {
                val result = RestoreRecovery.undo(context, db)
                afterRestore(result)
                result
            }
        }

    private suspend fun afterRestore(result: BackupManager.RestoreResult) {
        when (result) {
            is BackupManager.RestoreResult.Success -> {
                // FX-01: los marcadores se limpian SOLO en éxito —
                // las categorías restauradas pueden reutilizar ids y
                // un marcador residual silenciaría una alerta.
                settings.clearBudgetAlertMarkers()
                // FX-01 audit r1: la restauración es un trigger de
                // revalidación — la caché de tipos se reemplazó y
                // las fechas restauradas pueden necesitar tipos.
                fxRates.afterExternalEvent(
                    db.expenseDao().getAll()
                        .filter { it.currency != "EUR" }
                        .mapTo(mutableSetOf()) {
                            com.spentia.app.data.money.FxDates.of(it)
                        }
                )
                SpentIAWidget.updateAll(context)
                // Previously issued notifications reference rows the
                // restore replaced; drop them and re-issue whatever
                // is actually due under the new generation.
                cancelNotifications()
                InstallmentReminders.checkDueLocked(context, db)
            }
            is BackupManager.RestoreResult.Failed -> {
                // Invalidation may already have happened: drop
                // stale prompts and regenerate applicable ones for
                // the preserved database.
                cancelNotifications()
                InstallmentReminders.checkDueLocked(context, db)
            }
            else -> {}
        }
    }

    private fun cancelNotifications() {
        (context.getSystemService(Context.NOTIFICATION_SERVICE)
            as android.app.NotificationManager).cancelAll()
    }


}
