package com.spentia.app.ui.csvimport

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.spentia.app.core.TrCsvImport
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.parser.TrCsvParser
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.widget.SpentIAWidget
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * CSV-01: review-import flow state. The whole lifecycle lives in this
 * screen: SAF pick → bounded read → parse → analyze → review →
 * transacted commit. The CSV and the parsed batch stay in memory only
 * (never persisted, logged or copied to Bundle/SavedStateHandle).
 */
@HiltViewModel
class CsvImportViewModel @Inject constructor(
    private val db: SpentIADatabase,
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
    private val fxRates: FxRateRepository
) : ViewModel() {

    enum class Stage { IDLE, READING, REVIEW, IMPORTING, DONE }

    /** One reviewable row: parser row + classification + user choice.
     *  [link] = the row will reconcile to [matched] at commit
     *  (RECON-01a) instead of importing a duplicate. */
    data class UiRow(
        val row: TrCsvParser.Row,
        val bucket: TrCsvImport.Bucket,
        val type: String?,
        val categoryId: Long?,
        val selected: Boolean,
        val matched: ExpenseEntity?,
        val reason: String?,
        val suggestedCategoryId: Long?,
        /** The batch analysis verified a STRONG target — only these
         *  rows may switch between link and forced import. */
        val linkSuggested: Boolean = false,
        val link: Boolean = false
    )

    var stage by mutableStateOf(Stage.IDLE); private set
    var rows by mutableStateOf<List<UiRow>>(emptyList()); private set
    var rejected by mutableStateOf<List<TrCsvParser.RejectedRow>>(emptyList())
        private set
    var unknownColumns by mutableStateOf<List<String>>(emptyList()); private set
    var fileRange by mutableStateOf<Pair<String, String>?>(null); private set
    var categories by mutableStateOf<List<CategoryEntity>>(emptyList())
        private set
    var summary by mutableStateOf<TrCsvImport.Summary?>(null); private set
    var busy by mutableStateOf(false); private set
    var pickerOpen by mutableStateOf(false); private set

    /** Test seam: the transacted batch write. Production behaviour is
     *  [TrCsvImport.commit] — substituted in unit tests to force
     *  failure/cancellation paths. */
    internal var commitFn:
        suspend (List<TrCsvImport.Selection>) -> TrCsvImport.CommitResult =
        { TrCsvImport.commit(db, it, batchContext = rows.map { r -> r.row }) }

    /** Test seam: post-commit housekeeping (widget refresh + budget
     *  reevaluation). A failure here is NOT an import failure — the
     *  batch is already persisted when it runs. */
    internal var postCommitFn: suspend (List<ExpenseEntity>) -> Unit = { items ->
        SpentIAWidget.updateAll(context)
        TrCsvImport.reevaluateBudgets(context, db, settings, fxRates, items)
    }

    fun launchPicker() {
        pickerOpen = true
        stage = Stage.READING
    }

    /** The SAF launcher itself threw (no provider, detached
     *  activity): onPicked() will never arrive, so reset to a
     *  recoverable IDLE and explain — the user can retry. */
    fun onPickerFailed() {
        pickerOpen = false
        stage = Stage.IDLE
        message = "No se pudo abrir el selector de archivos"
    }

    fun onPicked(uri: Uri?) {
        pickerOpen = false
        if (uri == null) {
            if (stage == Stage.READING) stage = Stage.IDLE
            return
        }
        stage = Stage.READING
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val bytes = TrCsvParser.readBounded(
                    context.contentResolver.openInputStream(uri)
                )
                val outcome = when {
                    bytes == null -> TrCsvParser.Outcome.Invalid(
                        "archivo ilegible o demasiado grande"
                    )
                    else -> TrCsvParser.decode(bytes)?.let { TrCsvParser.parse(it) }
                        ?: TrCsvParser.Outcome.Invalid("codificación no reconocida")
                }
                when (outcome) {
                    is TrCsvParser.Outcome.Invalid -> {
                        message = outcome.reason
                        stage = Stage.IDLE
                    }
                    is TrCsvParser.Outcome.Ok -> {
                        val batch = outcome.batch
                        val window = TrCsvImport.windowFor(batch)
                        val existing = if (window != null) {
                            db.expenseDao().getBetween(window.first, window.second)
                        } else emptyList()
                        // Idempotency is global: a stored CSV row
                        // whose date was edited outside the window is
                        // still "already imported".
                        val importedIds = db.expenseDao()
                            .externalIdsFor(TrCsvImport.SOURCE_PACKAGE)
                            .toSet()
                        // RECON-01a: durable link/veto state — rows
                        // already reconciled report ALREADY_IMPORTED
                        // and keep-separate decisions are honoured.
                        db.reconDao().deleteOrphanLinks()
                        db.reconDao().deleteOrphanVetoes()
                        db.dedupDao().deleteOrphanLinks()
                        db.dedupDao().deleteOrphanVetoes()
                        val recon = TrCsvImport.ReconState(
                            linkedTxIds = db.reconDao().linkedTxIds().toSet(),
                            linkedExpenseIds = db.reconDao().linkedExpenseIds().toSet(),
                            vetoes = db.reconDao().vetoedPairs()
                                .map { it.transactionId to it.expenseId }.toSet()
                        )
                        val analysed = TrCsvImport.analyze(
                            batch, existing,
                            db.merchantRuleDao().getEnabled(),
                            importedIds, recon
                        )
                        categories = db.categoryDao().getAll()
                        rejected = batch.rejected
                        unknownColumns = batch.unknownColumns
                        fileRange = batch.minDate?.let { it to batch.maxDate!! }
                        rows = analysed.map {
                            UiRow(
                                it.row, it.bucket, it.type, it.categoryId,
                                it.selected, it.matched, it.reason,
                                it.suggestedCategoryId, it.link, it.link
                            )
                        }
                        stage = Stage.REVIEW
                    }
                }
            } catch (ce: CancellationException) {
                if (stage == Stage.READING) stage = Stage.IDLE
                throw ce
            } catch (t: Throwable) {
                // SAF provider errors, IO failures, Room failures —
                // anything that aborts the read/analyse phase leaves a
                // recoverable IDLE with an explanation, never a stuck
                // READING.
                message = "No se pudo leer o analizar el archivo"
                stage = Stage.IDLE
            }
        }
    }

    private fun update(i: Int, f: (UiRow) -> UiRow) {
        rows = rows.toMutableList().also { it[i] = f(it[i]) }
    }

    /** Toggle import of a decidable row (NEW / duplicates forced). */
    fun toggle(i: Int) = update(i) { r ->
        when (r.bucket) {
            TrCsvImport.Bucket.NEW, TrCsvImport.Bucket.DUP_EXACT,
            TrCsvImport.Bucket.DUP_POSSIBLE -> r.copy(selected = !r.selected)
            else -> r
        }
    }

    /** RECON-01a: on a verified link suggestion the user may still
     *  force a separate import — link off keeps the row selected. */
    fun toggleLink(i: Int) = update(i) { r ->
        if (r.linkSuggested) r.copy(link = !r.link) else r
    }

    /** Explicit type choice — required for NEEDS_TYPE and for
     *  reactivating an EXCLUDED row. */
    fun setType(i: Int, type: String) = update(i) { r ->
        when (r.bucket) {
            TrCsvImport.Bucket.NEEDS_TYPE, TrCsvImport.Bucket.EXCLUDED,
            TrCsvImport.Bucket.DUP_EXACT, TrCsvImport.Bucket.DUP_POSSIBLE,
            TrCsvImport.Bucket.NEW ->
                r.copy(type = type, selected = true)
            else -> r
        }
    }

    fun setCategory(i: Int, categoryId: Long?) = update(i) { r ->
        r.copy(categoryId = categoryId)
    }

    val selectedCount: Int get() = rows.count { it.selected }

    /** Transacted commit under the exclusive operation gate: a
     *  concurrent backup/restore is refused, never interleaved.
     *  busy is always released; a commit failure rolls back and
     *  returns to REVIEW, a post-commit failure is reported honestly
     *  as a warning — never as an import failure. */
    fun confirm() {
        if (busy) return
        val selections = rows.filter { it.selected && it.type != null }
            .map {
                TrCsvImport.Selection(
                    it.row, it.type!!, it.categoryId,
                    linkExpenseId = it.matched?.id?.takeIf { _ -> it.link }
                )
            }
        if (selections.isEmpty()) { message = "Nada seleccionado"; return }
        busy = true
        stage = Stage.IMPORTING
        viewModelScope.launch {
            var committed: TrCsvImport.CommitResult? = null
            try {
                val postWarning = withContext(Dispatchers.IO) {
                    BackupManager.exclusiveOp {
                        val result = commitFn(selections)
                        committed = result
                        try {
                            postCommitFn(result.inserted)
                            null
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            "las actualizaciones posteriores " +
                                "(presupuestos/widget) no se completaron"
                        }
                    }
                }
                if (committed == null) {
                    // Gate refused: another exclusive op is in flight.
                    message = "Ya hay una operación en curso"
                    stage = Stage.REVIEW
                } else {
                    summary = buildSummary(committed!!)
                    stage = Stage.DONE
                    postWarning?.let { message = "Importación completada; $it" }
                }
            } catch (ce: CancellationException) {
                // Clean the UI state before propagating: committed
                // batches report DONE (the data exists), aborted ones
                // return to a recoverable REVIEW.
                committed?.let {
                    summary = buildSummary(it)
                    stage = Stage.DONE
                } ?: run {
                    if (stage == Stage.IMPORTING) stage = Stage.REVIEW
                }
                throw ce
            } catch (t: Throwable) {
                // The batch transaction rolled back — no partial
                // import exists and the review selections survive.
                message = "La importación falló: ningún movimiento se guardó"
                stage = Stage.REVIEW
            } finally {
                busy = false
            }
        }
    }

    private fun buildSummary(result: TrCsvImport.CommitResult) = TrCsvImport.Summary(
        imported = result.inserted.size,
        commitSkipped = result.skippedExternalIds,
        alreadyImported =
            rows.count { it.bucket == TrCsvImport.Bucket.ALREADY_IMPORTED },
        dupSkipped = rows.count {
            it.bucket == TrCsvImport.Bucket.DUP_EXACT ||
                it.bucket == TrCsvImport.Bucket.DUP_POSSIBLE
        } - rows.count {
            it.selected && (
                it.bucket == TrCsvImport.Bucket.DUP_EXACT ||
                    it.bucket == TrCsvImport.Bucket.DUP_POSSIBLE)
        },
        excluded = rows.count {
            it.bucket == TrCsvImport.Bucket.EXCLUDED && !it.selected
        },
        unparsed = rows.count {
            it.bucket == TrCsvImport.Bucket.UNPARSED
        } + rejected.size,
        unparsedReasons = rows.filter {
            it.bucket == TrCsvImport.Bucket.UNPARSED
        }.mapNotNull { it.reason } +
            rejected.map { "línea ${it.lineNo}: ${it.reason}" },
        linked = result.linked,
        linkSkipped = result.linkSkipped
    )

    fun back() {
        if (!busy && stage != Stage.IMPORTING) stage = Stage.IDLE
    }

    var message by mutableStateOf<String?>(null)
    fun consumeMessage() { message = null }
}
