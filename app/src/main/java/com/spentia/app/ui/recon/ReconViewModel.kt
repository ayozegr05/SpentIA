package com.spentia.app.ui.recon

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.spentia.app.core.DedupMerge
import com.spentia.app.core.DedupReview
import com.spentia.app.core.MerchantAliases
import com.spentia.app.core.ReconUndo
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.DedupLinkEntity
import com.spentia.app.data.local.entity.DedupVetoEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ReconLinkEntity
import com.spentia.app.data.local.entity.ReconVetoEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * DEDUP-04c: review surface "Conciliaciones" — suggestions, manual
 * unions, CSV links and persistent vetoes. Every action delegates to
 * the audited engines (`DedupReview`, `DedupMerge`, `ReconUndo`,
 * `MerchantAliases`): no financial logic is duplicated here — the
 * ViewModel only lists persisted state, calls the engine and reports
 * its typed result honestly. `allowSuccessive` is NEVER enabled from
 * this surface: a successive union requires an explicit authorization
 * that the suggestion flow does not grant.
 */
@HiltViewModel
class ReconViewModel @Inject constructor(
    private val db: SpentIADatabase
) : ViewModel() {

    private val gson = Gson()

    /** Suggestion + the full pair the compare dialog needs. */
    data class SuggestionUi(
        val suggestion: DedupReview.Suggestion,
        val canonical: ExpenseEntity,
        val absorbed: ExpenseEntity
    )

    /** A living manual union + display data of both sides. */
    data class UnionUi(
        val link: DedupLinkEntity,
        val canonical: ExpenseEntity?,
        val absorbed: ExpenseEntity?
    )

    data class ReconLinkUi(
        val link: ReconLinkEntity,
        val expense: ExpenseEntity?
    )

    data class DedupVetoUi(
        val veto: DedupVetoEntity,
        val labelA: String,
        val labelB: String
    )

    data class ReconVetoUi(
        val veto: ReconVetoEntity,
        val expense: ExpenseEntity?
    )

    var loading by mutableStateOf(true); private set
    var busy by mutableStateOf(false); private set
    var suggestions by mutableStateOf<List<SuggestionUi>>(emptyList())
        private set
    var unions by mutableStateOf<List<UnionUi>>(emptyList()); private set
    var reconLinks by mutableStateOf<List<ReconLinkUi>>(emptyList())
        private set
    var dedupVetoes by mutableStateOf<List<DedupVetoUi>>(emptyList())
        private set
    var reconVetoes by mutableStateOf<List<ReconVetoUi>>(emptyList())
        private set
    /** Queued notices, oldest first. A refused action's warning must
     *  survive the in-flight operation's own result — an overwrite
     *  would silently erase a rejection the user never saw. Each
     *  notice carries a unique id so the UI can key its effect on it:
     *  two consecutive identical texts still deliver (same string
     *  would not restart a keyed LaunchedEffect and the queue would
     *  stall). All accesses happen on the main thread. */
    private data class Notice(val id: Long, val text: String)

    private val pendingMessages = ArrayDeque<Notice>()
    private var nextNoticeId = 0L

    var message by mutableStateOf<String?>(null)
        private set

    /** Unique id of the visible notice — changes on every head
     *  rotation even when consecutive texts are identical. */
    var messageId by mutableStateOf(0L)
        private set

    /** Enqueues a notice; the visible one is always the queue head. */
    private fun post(msg: String) {
        pendingMessages.addLast(Notice(++nextNoticeId, msg))
        if (message == null) {
            val n = pendingMessages.first()
            message = n.text
            messageId = n.id
        }
    }

    /** Consume the visible notice — the next queued one surfaces. */
    fun consumeMessage() {
        if (pendingMessages.isNotEmpty()) pendingMessages.removeFirst()
        val n = pendingMessages.firstOrNull()
        message = n?.text
        if (n != null) messageId = n.id
    }

    /** Serializes engine writes and reloads: a refresh issued while an
     *  action is in flight must observe the state AFTER that write —
     *  without the gate, the later reload can read pre-commit data and
     *  overwrite the fresh lists. */
    private val gate = Mutex()

    /** Generation of the newest queued load — only it may clear
     *  `loading`, so a stale reload finishing late cannot signal
     *  "done" while a fresher one is still in flight. */
    private var loadGen = 0

    init { refresh() }

    fun refresh() {
        val g = ++loadGen
        loading = true
        viewModelScope.launch(Dispatchers.IO) {
            gate.withLock { reload() }
            withContext(Dispatchers.Main.immediate) {
                if (g == loadGen) loading = false
            }
        }
    }

    private fun labelOf(e: ExpenseEntity?, id: Long): String =
        e?.merchant?.takeIf { it.isNotBlank() } ?: "movimiento #$id"

    private suspend fun absorbedOf(link: DedupLinkEntity): ExpenseEntity? =
        runCatching {
            gson.fromJson(link.absorbedSnapshot, ExpenseEntity::class.java)
        }.getOrNull()

    private suspend fun reload() {
        runCatching {
            val sugg = DedupReview.suggest(db).mapNotNull { s ->
                val c = db.expenseDao().getById(s.canonicalId)
                val a = db.expenseDao().getById(s.absorbedId)
                if (c != null && a != null) SuggestionUi(s, c, a) else null
            }
            val un = DedupReview.links(db).map { link ->
                UnionUi(
                    link = link,
                    canonical = db.expenseDao().getById(link.canonicalExpenseId),
                    absorbed = absorbedOf(link)
                )
            }
            val rl = db.reconDao().allLinks().map { link ->
                ReconLinkUi(link, db.expenseDao().getById(link.expenseId))
            }
            val dv = DedupReview.vetoes(db).map { v ->
                DedupVetoUi(
                    v,
                    labelOf(db.expenseDao().getById(v.expenseIdA), v.expenseIdA),
                    labelOf(db.expenseDao().getById(v.expenseIdB), v.expenseIdB)
                )
            }
            val rv = db.reconDao().allVetoes().map { v ->
                ReconVetoUi(v, db.expenseDao().getById(v.expenseId))
            }
            withContext(Dispatchers.Main.immediate) {
                suggestions = sugg
                unions = un
                reconLinks = rl
                dedupVetoes = dv
                reconVetoes = rv
            }
        }.onFailure {
            withContext(Dispatchers.Main.immediate) {
                post("No se pudo cargar la revisión")
            }
        }
    }

    /** Runs [block] serialized with reloads. Returns false — and
     *  reports why — when another action is already in flight, so a
     *  refused tap is never mistaken for an executed one. `busy` is
     *  always released when the operation ends, success or failure. */
    private fun act(block: suspend () -> String?): Boolean {
        if (busy) {
            post("Ya hay una operación en curso — espera a que termine")
            return false
        }
        busy = true
        val g = ++loadGen
        viewModelScope.launch(Dispatchers.IO) {
            val msg = runCatching {
                gate.withLock {
                    val m = runCatching { block() }
                        .getOrElse {
                            "No se escribió nada (${it.javaClass.simpleName})"
                        }
                    reload()
                    m
                }
            }.getOrElse { "No se completó (${it.javaClass.simpleName})" }
            withContext(Dispatchers.Main.immediate) {
                if (msg != null) post(msg)
                busy = false
                if (g == loadGen) loading = false
            }
        }
        return true
    }

    // ---------- Sugerencias ----------

    /** "Es la misma operación" — merges via the engine; the alias is
     *  persisted ONLY when the user checked the box (engine's
     *  `confirmAlias`). A stale suggestion surfaces the conflict with
     *  zero writes. `allowSuccessive` is never granted here. */
    fun confirmMerge(s: SuggestionUi, rememberAlias: Boolean) = act {
        when (val r = DedupMerge.merge(
            db, s.suggestion.canonicalId, s.suggestion.absorbedId,
            confirmAlias = rememberAlias
        )) {
            is DedupMerge.Result.Merged -> "Movimientos unidos"
            is DedupMerge.Result.Conflicted ->
                "No se pudieron unir: ${r.reason}"
            is DedupMerge.Result.NotFound ->
                "La pareja ya no existe"
            is DedupMerge.Result.Failed ->
                "No se escribió nada: ${r.reason}"
            is DedupMerge.Result.Unmerged ->
                "Resultado inesperado del motor"
        }
    }

    /** "Son gastos distintos" — durable pair veto; the suggestion
     *  disappears because the matcher honours it. */
    fun keepSeparate(s: SuggestionUi) = act {
        if (DedupReview.keepSeparate(
                db, s.suggestion.canonicalId, s.suggestion.absorbedId
            ) != null
        ) "Se mantendrán separados" else "La pareja ya no existe"
    }

    // ---------- Unidos ----------

    /** Undo one union — post-union edits are preserved and reported. */
    fun unmerge(linkId: Long) = act {
        when (val r = DedupMerge.unmerge(db, linkId)) {
            is DedupMerge.Result.Unmerged ->
                if (r.conflicts.isEmpty()) "Unión deshecha"
                else "Unión deshecha — se conservaron tus ediciones " +
                    "posteriores (${r.conflicts.joinToString(", ")})"
            is DedupMerge.Result.NotFound -> "La unión ya no existe"
            is DedupMerge.Result.Conflicted ->
                "No se pudo deshacer: ${r.reason}"
            is DedupMerge.Result.Failed ->
                "No se escribió nada: ${r.reason}"
            is DedupMerge.Result.Merged ->
                "Resultado inesperado del motor"
        }
    }

    // ---------- Enlazados CSV ----------

    fun separateRecon(linkId: Long) = act {
        when (val r = ReconUndo.separate(db, linkId)) {
            is ReconUndo.Result.Separated ->
                if (r.conflicts.isEmpty()) "Enlace deshecho"
                else "Enlace deshecho — ediciones conservadas " +
                    "(${r.conflicts.joinToString(", ")})"
            is ReconUndo.Result.NotFound -> "El enlace ya no existe"
            is ReconUndo.Result.Materialized -> "Enlace deshecho"
            is ReconUndo.Result.InsufficientSnapshot ->
                "No se pudo separar: ${r.reason}"
            is ReconUndo.Result.Failed ->
                "No se escribió nada: ${r.reason}"
        }
    }

    fun materializeRecon(linkId: Long) = act {
        when (val r = ReconUndo.materialize(db, linkId)) {
            is ReconUndo.Result.Materialized ->
                if (r.conflicts.isEmpty()) "Movimiento recreado"
                else "Movimiento recreado — ediciones conservadas " +
                    "(${r.conflicts.joinToString(", ")})"
            is ReconUndo.Result.InsufficientSnapshot -> r.reason
            is ReconUndo.Result.NotFound -> "El enlace ya no existe"
            is ReconUndo.Result.Separated -> "Enlace deshecho"
            is ReconUndo.Result.Failed ->
                "No se escribió nada: ${r.reason}"
        }
    }

    // ---------- Mantener separados ----------

    fun revokeDedupVeto(vetoId: Long) = act {
        DedupReview.revokeVeto(db, vetoId)
        "Veto revocado — la pareja vuelve a ser evaluable"
    }

    fun revokeReconVeto(vetoId: Long) = act {
        ReconUndo.revokeVeto(db, vetoId)
        "Veto revocado — la pareja vuelve a ser evaluable"
    }

    // ---------- Alias (gestión en Ajustes vía esta superficie) ----------

    /** Revoking an alias never undoes past unions — the engine only
     *  deletes the correspondence row. */
    fun revokeAlias(aliasId: Long) = act {
        MerchantAliases.revoke(db, aliasId)
        "Alias revocado — las uniones anteriores no se tocan"
    }
}
