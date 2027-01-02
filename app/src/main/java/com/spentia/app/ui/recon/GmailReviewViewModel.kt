package com.spentia.app.ui.recon

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.spentia.app.core.MailReconciliation
import com.spentia.app.core.TransitionReview
import com.spentia.app.data.gmail.PaypalMailParser
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.MailIdentityEntity
import com.spentia.app.data.local.entity.MailPlanProposalEntity
import com.spentia.app.data.local.entity.NotifReviewItemEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * GMAIL-01d: review surface state for the Gmail channel inside
 * "Conciliaciones" — proposed movements, attach suggestions, plan
 * proposals and transition-mode notifications. ZERO financial logic
 * lives here: every action delegates to the audited engines
 * (`MailReconciliation` / `TransitionReview`), which revalidate
 * everything inside their own transactions; the ViewModel only lists
 * persisted state, derives PRESENTATION affordances (which actions a
 * row may offer, always revalidated by the engine) and reports typed
 * results honestly.
 *
 * Result contract for the UI: action methods are `suspend` and
 * return a human message — null means the operation APPLIED (the
 * dialog may close); non-null means rejection/failure (the dialog
 * must stay open and the review is preserved). `busy` serialises
 * actions so a double tap can never fire twice.
 */
@HiltViewModel
class GmailReviewViewModel @Inject constructor(
    private val db: SpentIADatabase
) : ViewModel() {

    // ---------- UI row models ----------

    /** An undecided mail identity with its persisted evidence. */
    data class MailItemUi(
        val identity: MailIdentityEntity,
        val snapshot: PaypalMailParser.MailSnapshot?,
        /** Display label of the payment kind (payment / refund / …). */
        val kindLabel: String,
        /** Whether "confirm own movement" may be offered — mirrors
         *  the engine guards for presentation only; materialize()
         *  revalidates regardless. */
        val chargeable: Boolean,
        /** Why it is not chargeable (null when it is). */
        val blockedReason: String?
    )

    /** An attach suggestion with both sides for the compare dialog. */
    data class AttachSuggestionUi(
        val messageKey: String,
        val expense: ExpenseEntity,
        val snapshot: PaypalMailParser.MailSnapshot?,
        val highConfidence: Boolean,
        val hasReference: Boolean
    )

    /** An open plan proposal with display evidence. */
    data class ProposalUi(
        val proposal: MailPlanProposalEntity,
        val snapshot: PaypalMailParser.MailSnapshot?,
        val candidate: ExpenseEntity?
    )

    /** A pending transition-mode notification item. */
    data class NotifItemUi(
        val item: NotifReviewItemEntity,
        /** Whether "distinct payment" may be offered (presentation
         *  mirror of the engine guards). */
        val chargeable: Boolean,
        val blockedReason: String?
    )

    /** A candidate expense row in a picker dialog. */
    data class CandidateUi(
        val expense: ExpenseEntity,
        /** First-tier match (amount+window) vs broad fallback. */
        val closeMatch: Boolean
    )

    // ---------- state ----------

    // Compose snapshot state is written from whichever dispatcher the
    // engine work runs on — mutableStateOf writes are thread-safe by
    // design and the UI observes them on recomposition. Never hop to
    // Main here: a direct suspend call from a collector/test must not
    // depend on the main looper being pumped.
    var loading by mutableStateOf(true); private set
    var busy by mutableStateOf(false); private set
    var mailItems by mutableStateOf<List<MailItemUi>>(emptyList()); private set
    var attachSuggestions by mutableStateOf<List<AttachSuggestionUi>>(emptyList())
        private set
    var proposals by mutableStateOf<List<ProposalUi>>(emptyList()); private set
    var notifItems by mutableStateOf<List<NotifItemUi>>(emptyList()); private set
    var loadError by mutableStateOf(false); private set

    /** Queued notices — same pattern as ReconViewModel: a refusal
     *  must survive until consumed, even when consecutive texts are
     *  identical. ALL queue state is confined to [noticeLock]:
     *  post() runs on whatever dispatcher the engine work used
     *  (including the un-gated busy-refusal path, which races by
     *  design) while consumeMessage() runs on Main — the deque, the
     *  id counter and the head publication are one atomic unit. */
    private data class Notice(val id: Long, val text: String)

    private val noticeLock = Any()
    private val pendingMessages = ArrayDeque<Notice>()
    private var nextNoticeId = 0L

    var message by mutableStateOf<String?>(null); private set
    var messageId by mutableStateOf(0L); private set

    private fun post(msg: String) {
        synchronized(noticeLock) {
            pendingMessages.addLast(Notice(++nextNoticeId, msg))
            if (message == null) {
                val n = pendingMessages.first()
                message = n.text
                messageId = n.id
            }
        }
    }

    fun consumeMessage() {
        synchronized(noticeLock) {
            if (pendingMessages.isNotEmpty()) pendingMessages.removeFirst()
            val n = pendingMessages.firstOrNull()
            message = n?.text
            if (n != null) messageId = n.id
        }
    }

    /** Serialises writes+reloads — a refresh during an action never
     *  observes pre-commit data. */
    private val gate = Mutex()
    private var loadGen = 0

    // ---------- picker loading state machines (DEFECT-01) ----------

    /** DEFECT-01 fix: candidate loading is owned HERE, never by
     *  composition. The physical acceptance proved the failure mode of
     *  composition ownership: the loading coroutine COMPLETED with
     *  correct data (instrumented reproduction: anchorCandidates DONE
     *  size=1, effect END ok=true) yet the result never became visible
     *  — the write landed in composition memory the visible tree no
     *  longer reads, permanently, silently. Owned by the ViewModel:
     *  - every opening terminates in Ready or LoadError — never a
     *    silent eternal "loading";
     *  - cancellation is control flow, never a visible error;
     *  - a stale completion can never overwrite a newer opening
     *    (token guard) nor populate a closed picker. */
    sealed interface PickerLoadState {
        val token: Int

        data class Loading(override val token: Int) : PickerLoadState

        data class Ready(
            override val token: Int,
            val candidates: List<CandidateUi>
        ) : PickerLoadState

        data class LoadError(override val token: Int) : PickerLoadState
    }

    var anchorPickerState by mutableStateOf<PickerLoadState?>(null)
        private set
    var samePaymentPickerState by mutableStateOf<PickerLoadState?>(null)
        private set
    private var anchorPickerGen = 0
    private var samePaymentPickerGen = 0

    /** Test seams: replace the candidate computation so regressions
     *  hold a load in flight deterministically. Inert in production. */
    internal var anchorCandidatesProbe:
        (suspend (ProposalUi) -> List<CandidateUi>)? = null
    internal var samePaymentCandidatesProbe:
        (suspend (NotifReviewItemEntity) -> List<CandidateUi>)? = null

    fun openAnchorPicker(p: ProposalUi) {
        val t = ++anchorPickerGen
        anchorPickerState = PickerLoadState.Loading(t)
        viewModelScope.launch {
            try {
                val probe = anchorCandidatesProbe
                val c = if (probe != null) probe(p) else anchorCandidates(p)
                if (t == anchorPickerGen) {
                    anchorPickerState = PickerLoadState.Ready(t, c)
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                // A cancellation reaching a STILL-CURRENT opening means
                // the load died abnormally while the picker is open —
                // leaving Loading forever would reproduce DEFECT-01's
                // silent eternal spinner, so the opening must end in a
                // recoverable state instead (the dialog offers retry).
                // A stale token means close or supersede: normal control
                // flow, never a visible error. Either way the
                // cancellation itself propagates untouched.
                if (t == anchorPickerGen) {
                    anchorPickerState = PickerLoadState.LoadError(t)
                }
                throw ce
            } catch (e: Exception) {
                if (t == anchorPickerGen) {
                    anchorPickerState = PickerLoadState.LoadError(t)
                }
            }
        }
    }

    fun closeAnchorPicker() {
        // Invalidate any in-flight completion — a load whose picker
        // was closed must never populate state again.
        anchorPickerGen++
        anchorPickerState = null
    }

    fun openSamePaymentPicker(item: NotifReviewItemEntity) {
        val t = ++samePaymentPickerGen
        samePaymentPickerState = PickerLoadState.Loading(t)
        viewModelScope.launch {
            try {
                val probe = samePaymentCandidatesProbe
                val c = if (probe != null) probe(item) else samePaymentCandidates(item)
                if (t == samePaymentPickerGen) {
                    samePaymentPickerState = PickerLoadState.Ready(t, c)
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                // Same contract as the anchor picker: a cancellation of
                // the CURRENT opening ends recoverable — never eternal
                // Loading; close/supersede stays invisible.
                if (t == samePaymentPickerGen) {
                    samePaymentPickerState = PickerLoadState.LoadError(t)
                }
                throw ce
            } catch (e: Exception) {
                if (t == samePaymentPickerGen) {
                    samePaymentPickerState = PickerLoadState.LoadError(t)
                }
            }
        }
    }

    fun closeSamePaymentPicker() {
        samePaymentPickerGen++
        samePaymentPickerState = null
    }

    init {
        refresh()
        // GMAIL-01d audit: while Conciliaciones is open the surface
        // follows worker writes live. combine() re-emits when ANY of
        // the three review tables invalidates (Room emits once per
        // committed transaction — no burst loop); every reload is
        // serialised through the SAME gate as user actions, so a
        // worker-driven reload can never interleave a write or
        // observe pre-commit state, and it never writes anything
        // itself — duplicate writes are impossible by construction.
        viewModelScope.launch(Dispatchers.IO) {
            combine(
                db.mailDao().observeIdentities().map { },
                db.mailDao().observeProposals().map { },
                db.mailDao().observeReviewItems().map { },
                // Expense writes matter as much as review rows: a
                // bank charge landing AFTER the mail is exactly when
                // an attach candidacy appears.
                db.expenseDao().observeAll().map { }
            ) { _, _, _, _ -> }.collectLatest {
                // A newer invalidation supersedes an in-flight reload
                // — obsolete reads never queue up behind user actions.
                gate.withLock { reload() }
            }
        }
    }

    fun refresh() {
        val g = ++loadGen
        loading = true
        viewModelScope.launch(Dispatchers.IO) {
            gate.withLock { reload() }
            if (g == loadGen) loading = false
        }
    }

    // ---------- presentation derivation (never financial logic) ----------

    private fun movementLabelOf(cls: String?): String = when (cls) {
        ExpenseType.REFUND -> "devolución"
        ExpenseType.INCOME -> "ingreso"
        ExpenseType.REIMBURSEMENT -> "reembolso entre cuentas"
        else -> "pago"
    }

    /** Presentation mirror of the materialize() guards — the engine
     *  revalidates at write time regardless; this only decides which
     *  buttons a row offers. */
    private fun chargeabilityOf(
        snap: PaypalMailParser.MailSnapshot?
    ): Pair<Boolean, String?> {
        if (snap == null) return false to "sin evidencia legible"
        if (snap.kind == PaypalMailParser.MailKind.UPCOMING) {
            return false to "recordatorio futuro — nunca es un cargo"
        }
        if (snap.kind == PaypalMailParser.MailKind.PLAN_TOTAL_AMBIGUOUS) {
            return false to "total de plan ambiguo — no demuestra cuota"
        }
        if (snap.movementClass == PaypalMailParser.PENDING_REFUND) {
            return false to "devolución solicitada, aún no acreditada"
        }
        if (snap.movementClass !in MailReconciliation.VALID_MOVEMENT_TYPES) {
            return false to "clasificación desconocida"
        }
        if (snap.amountCents == null || snap.currency == null) {
            return false to "importe desconocido"
        }
        return true to null
    }

    private fun notifChargeabilityOf(
        item: NotifReviewItemEntity
    ): Pair<Boolean, String?> = when (item.messageClass) {
        "UPCOMING" -> false to "recordatorio futuro — nunca es un cargo"
        "PLAN_TOTAL_AMBIGUOUS" -> false to "total de plan ambiguo"
        else -> when {
            item.amountCents == null || item.currency == null ->
                false to "importe desconocido"
            // A pending refund request is only detectable at confirm
            // time by the engine for legacy rows; the engine refuses
            // and the review is preserved — the action stays visible
            // and honest.
            else -> true to null
        }
    }

    /** Test seam: counts every reload pass actually started — the
     *  cancellation regressions assert none runs after a propagated
     *  CancellationException. Never read in production logic. */
    internal var reloadPasses = 0

    /** Test seam: when set, replaces the action body inside
     *  runAndReport — lets a regression throw CancellationException
     *  from the engine position while the caller context stays
     *  ACTIVE (a job.cancel() cannot discriminate swallowing). */
    internal var actionBlockProbe: (suspend () -> Pair<Boolean, String>)? = null

    private suspend fun reload() {
        reloadPasses++
        try {
            val identities = db.mailDao().allIdentities()
                .filter { it.expenseId == null }
            val snaps = identities.associate {
                it.messageKey to MailReconciliation.snapshotOf(it)
            }
            val mails = identities.map { identity ->
                val snap = snaps[identity.messageKey]
                val (chargeable, blocked) = chargeabilityOf(snap)
                MailItemUi(
                    identity = identity,
                    snapshot = snap,
                    kindLabel = movementLabelOf(snap?.movementClass),
                    chargeable = chargeable,
                    blockedReason = blocked
                )
            }
            val attaches = MailReconciliation.suggestAttachments(db)
                .mapNotNull { s ->
                    val e = db.expenseDao().getById(s.expenseId)
                        ?: return@mapNotNull null
                    AttachSuggestionUi(
                        messageKey = s.messageKey,
                        expense = e,
                        snapshot = snaps[s.messageKey],
                        highConfidence = s.highConfidence,
                        hasReference = s.hasReference
                    )
                }
            val props = db.mailDao().allProposals()
                .filter {
                    it.status == MailPlanProposalEntity.PROPOSAL ||
                        it.status == MailPlanProposalEntity.CONFIRMED
                }
                .map { p ->
                    ProposalUi(
                        proposal = p,
                        snapshot = MailReconciliation.snapshotOf(p),
                        candidate = p.candidateExpenseId
                            ?.let { db.expenseDao().getById(it) }
                    )
                }
            val notifs = db.mailDao().allReviewItems()
                .filter { it.status == NotifReviewItemEntity.PENDING }
                .map { item ->
                    val (chargeable, blocked) = notifChargeabilityOf(item)
                    NotifItemUi(item, chargeable, blocked)
                }
            mailItems = mails
            attachSuggestions = attaches
            proposals = props
            notifItems = notifs
            loadError = false
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // A superseded collectLatest reload is NORMAL control
            // flow, never an error — propagate without touching the
            // error state or the notice queue.
            throw ce
        } catch (t: Throwable) {
            loadError = true
            post("No se pudo cargar la revisión Gmail")
        }
    }

    /** Runs an action and posts its outcome — the dialog contract:
     *  true = applied (may close), false = refused (stays open, the
     *  review is preserved). Concurrent actions SERIALISE on the
     *  gate instead of failing: a background observer reload or a
     *  double tap must never make a legitimate decision falsely
     *  refuse — the engine's own idempotency decides the outcome of
     *  what runs second. */
    private suspend fun runAndReport(block: suspend () -> Pair<Boolean, String>): Boolean {
        gate.lock()
        busy = true
        val (ok, msg) = try {
            withContext(Dispatchers.IO) {
                val r = try {
                    (actionBlockProbe ?: block)()
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    // Cancellation is control flow, never a failure:
                    // it must reach the caller untouched — no error
                    // conversion, no post-cancellation reload — and
                    // the finally below still frees the gate.
                    throw ce
                } catch (t: Throwable) {
                    false to "No se escribió nada (${t.javaClass.simpleName})"
                }
                reload()
                r
            }
        } finally {
            busy = false
            gate.unlock()
        }
        if (msg.isNotEmpty()) post(msg)
        return ok
    }

    private fun translateReason(reason: String): String = when (reason) {
        "unknown_mail" -> "El correo ya no existe"
        "unknown_expense" -> "El movimiento ya no existe"
        "unknown_item" -> "La notificación ya no existe"
        "unknown_proposal" -> "La propuesta ya no existe"
        "no_snapshot" -> "Sin evidencia legible del correo"
        "no_amount" -> "Importe desconocido en la evidencia"
        "no_currency" -> "Moneda desconocida en la evidencia"
        "upcoming_not_chargeable" ->
            "Un recordatorio futuro nunca se materializa"
        "pending_refund_not_chargeable" ->
            "Devolución aún no acreditada — no crea movimiento"
        "plan_total_not_chargeable" ->
            "Un total de plan ambiguo no demuestra un cargo"
        "unknown_movement_class" ->
            "Clasificación desconocida — revisa la evidencia antes"
        "pair_vetoed" -> "Esa pareja está vetada por una decisión anterior"
        "movement_class_mismatch" ->
            "Clase incompatible — una devolución no es un gasto ni viceversa"
        "materialized_conflict" ->
            "El movimiento materializado tiene datos tuyos — nada se tocó"
        "already_confirmed_same" ->
            "Ya confirmaste esta notificación como ese movimiento"
        "already_confirmed_distinct" ->
            "Ya confirmaste esta notificación como pago distinto"
        "not_confirmed" -> "Confirma primero la propuesta de plan"
        "terminal_state" -> "La propuesta ya está cerrada"
        "no_breakdown" -> "El plan no tiene desglose fiable"
        "no_materializable_schedule" ->
            "El desglose no tiene importes y fechas reales suficientes"
        else -> "El motor lo rechazó: $reason"
    }

    // ---------- mail actions (§4.1.1) ----------

    /** "Confirm own movement" — materialize the review item.
     *  Returns true when applied (dialog may close). */
    suspend fun materializeMail(messageKey: String): Boolean =
        runAndReport {
            when (val r = MailReconciliation.materialize(db, messageKey)) {
                MailReconciliation.OpResult.Done ->
                    true to "Movimiento confirmado"
                is MailReconciliation.OpResult.Rejected ->
                    false to translateReason(r.reason)
            }
        }

    /** "Attach to this expense". */
    suspend fun attachMail(messageKey: String, expenseId: Long): Boolean =
        runAndReport {
            when (val r = MailReconciliation.attachTo(db, messageKey, expenseId)) {
                MailReconciliation.OpResult.Done ->
                    true to "Correo anexado al movimiento"
                is MailReconciliation.OpResult.Rejected ->
                    false to translateReason(r.reason)
            }
        }

    /** "Keep separate" — durable per-pair veto. */
    suspend fun separateMail(messageKey: String, expenseId: Long): Boolean =
        runAndReport {
            when (val r = MailReconciliation.keepSeparate(db, messageKey, expenseId)) {
                MailReconciliation.OpResult.Done ->
                    true to "Se mantendrán separados"
                is MailReconciliation.OpResult.Rejected ->
                    false to translateReason(r.reason)
            }
        }

    // ---------- proposal actions (§4.2.1) ----------

    suspend fun confirmPlan(messageKey: String): Boolean =
        runAndReport {
            when (val r = MailReconciliation.confirmProposal(db, messageKey)) {
                MailReconciliation.OpResult.Done ->
                    true to "Plan confirmado — anclalo a un cargo real"
                is MailReconciliation.OpResult.Rejected ->
                    false to translateReason(r.reason)
            }
        }

    suspend fun rejectPlan(messageKey: String): Boolean =
        runAndReport {
            when (val r = MailReconciliation.rejectProposal(db, messageKey)) {
                MailReconciliation.OpResult.Done ->
                    true to "Propuesta rechazada"
                is MailReconciliation.OpResult.Rejected ->
                    false to translateReason(r.reason)
            }
        }

    /** "Anchor to this real charge" — the ONLY path that creates
     *  installments; the engine revalidates every guarantee. */
    suspend fun anchorPlan(messageKey: String, expenseId: Long): Boolean =
        runAndReport {
            when (val r = MailReconciliation.anchorProposal(db, messageKey, expenseId)) {
                MailReconciliation.OpResult.Done ->
                    true to "Plan anclado — cuotas reales creadas"
                is MailReconciliation.OpResult.Rejected ->
                    false to translateReason(r.reason)
            }
        }

    // ---------- transition notification actions (§4.5.1) ----------

    suspend fun confirmSamePayment(itemId: Long, expenseId: Long): Boolean =
        runAndReport {
            when (val r = TransitionReview.confirmSamePayment(db, itemId, expenseId)) {
                TransitionReview.OpResult.Done ->
                    true to "Notificación vinculada al movimiento"
                is TransitionReview.OpResult.Rejected ->
                    false to translateReason(r.reason)
            }
        }

    suspend fun confirmDistinctPayment(itemId: Long): Boolean =
        runAndReport {
            when (val r = TransitionReview.confirmDistinctPayment(db, itemId)) {
                TransitionReview.OpResult.Done ->
                    true to "Pago registrado"
                is TransitionReview.OpResult.Rejected ->
                    false to translateReason(r.reason)
            }
        }

    // ---------- picker candidates (presentation only) ----------

    private fun zone() = ZoneId.systemDefault()

    /** Candidates for anchoring a plan: real EXPENSE movements inside
     *  the evidence window, never gmail-materialised rows, never rows
     *  already in a plan. Close matches share the installment-1
     *  amount when the breakdown attests one. The engine revalidates
     *  everything at write time. */
    suspend fun anchorCandidates(p: ProposalUi): List<CandidateUi> =
        withContext(Dispatchers.IO) {
            val snap = p.snapshot
            val firstCents = p.proposal.installmentCents
                ?: snap?.installmentCents
                ?: snap?.schedule?.firstOrNull { it.number == 1 }?.cents
            val firstDate = snap?.schedule
                ?.firstOrNull { it.number == 1 }?.date
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val center = firstDate?.atTime(12, 0)?.atZone(zone())
                ?.toInstant()?.toEpochMilli()
                ?: snap?.internalDate ?: return@withContext emptyList()
            val before = 3 * 86_400_000L
            val after = 10 * 86_400_000L
            db.expenseDao().getAll()
                .filter { e ->
                    e.type == ExpenseType.EXPENSE &&
                        e.installmentPlanId == null &&
                        e.externalId?.startsWith("gmail:") != true &&
                        e.externalId?.startsWith("notif:") != true &&
                        e.timestamp in (center - before)..(center + after)
                }
                .sortedBy { abs(it.timestamp - center) }
                .take(20)
                .map { e ->
                    CandidateUi(
                        expense = e,
                        closeMatch = firstCents != null &&
                            abs(e.amountCents - firstCents) <= 1
                    )
                }
        }

    /** Candidates for "same payment" of a transition notification:
     *  first tier amount+currency within ±24 h of the notification;
     *  broader fallback within ±7 d. Gmail-materialised rows are
     *  eligible — the notification can be late evidence of the very
     *  payment the mail already materialised (§4.5.1). */
    suspend fun samePaymentCandidates(item: NotifReviewItemEntity): List<CandidateUi> =
        withContext(Dispatchers.IO) {
            val day = 86_400_000L
            db.expenseDao().getAll()
                .filter { abs(it.timestamp - item.postTime) <= 7 * day }
                .sortedBy { abs(it.timestamp - item.postTime) }
                .take(20)
                .map { e ->
                    val close = item.amountCents != null &&
                        item.currency != null &&
                        e.amountCents == item.amountCents &&
                        e.currency == item.currency &&
                        abs(e.timestamp - item.postTime) <= day
                    CandidateUi(e, close)
                }
        }

    /** Attach candidates already computed by the engine for a mail —
     *  exposed for the picker of one identity row. */
    fun attachCandidatesFor(messageKey: String): List<AttachSuggestionUi> =
        attachSuggestions.filter { it.messageKey == messageKey }
}
