package com.spentia.app.core

import androidx.room.withTransaction
import com.google.gson.Gson
import com.spentia.app.data.gmail.PaypalMailParser
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.InstallmentStatus
import com.spentia.app.data.local.entity.MailIdentityEntity
import com.spentia.app.data.local.entity.MailPlanProposalEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlinx.coroutines.sync.withLock

/**
 * GMAIL-01c: explicit user-driven reconciliation operations over
 * durable mail identities and plan proposals (design GMAIL-01
 * §4.1/§4.2.1/§4.3). NOTHING in here runs automatically at capture
 * or sync time — every operation is the persisted record of an
 * explicit user decision (the only valid path to a financial effect,
 * since amount+date+PayPal never proves transaction identity).
 *
 * Guarantees:
 * - **Transactional + idempotent**: every operation runs inside
 *   [PaymentCapture.captureMutex] + `withTransaction`; repeating the
 *   same decision is a no-op, never a second write.
 * - **Veto per pair** (§4.1.1): separating M from A never blocks
 *   authorising M→B afterwards — `vetoedExpenseIds` survives intact.
 * - **N mails ↔ 1 expense**: no uniqueness on expenseId; separating
 *   one mail never disturbs the others, and `seenSources` only loses
 *   the gmail token when no attached mail provides it any more.
 * - **Plans never invented**: anchoring materialises only schedule
 *   rows with real amount AND real date extracted from the mail;
 *   a confirmation without anchor creates nothing.
 */
object MailReconciliation {

    /** Financial movement types a materialisation may carry — the
     *  exact ExpenseType vocabulary; anything else (absent, unknown,
     *  PENDING_REFUND) never materialises. */
    internal val VALID_MOVEMENT_TYPES = setOf(
        ExpenseType.EXPENSE, ExpenseType.INCOME,
        ExpenseType.REFUND, ExpenseType.REIMBURSEMENT
    )

    private val gson = Gson()

    // ---------- snapshots ----------

    internal fun snapshotOf(identity: MailIdentityEntity): PaypalMailParser.MailSnapshot? =
        identity.snapshotJson?.let {
            runCatching {
                gson.fromJson(it, PaypalMailParser.MailSnapshot::class.java)
            }.getOrNull()
        }

    internal fun snapshotOf(proposal: MailPlanProposalEntity): PaypalMailParser.MailSnapshot? =
        proposal.scheduleJson?.let {
            runCatching {
                gson.fromJson(it, PaypalMailParser.MailSnapshot::class.java)
            }.getOrNull()
        }

    internal fun vetoedIds(identity: MailIdentityEntity): Set<Long> =
        runCatching {
            gson.fromJson(identity.vetoedExpenseIds, Array<Long>::class.java).toSet()
        }.getOrDefault(emptySet())

    // ---------- verifiable common reference (§4.3) ----------

    /**
     * The ONLY automatic-operation correlator: a reference literally
     * stated in the mail that appears literally on the bank side
     * (rawText or externalId). Merchant coincidence never counts.
     */
    fun hasCommonReference(
        references: List<String>,
        expense: ExpenseEntity
    ): Boolean {
        if (references.isEmpty()) return false
        val haystack = listOfNotNull(expense.rawText, expense.externalId)
            .joinToString("\n")
        if (haystack.isBlank()) return false
        return references.any { ref ->
            ref.length >= 6 && haystack.contains(ref, ignoreCase = false)
        }
    }

    /** Gmail provenance of a movement — EVERY pertinent origin:
     *  materialised from a mail (`externalId = "gmail:…"`),
     *  materialised from a transition-inbox notification
     *  (`externalId = "notif:…"`), born from the gmail channel
     *  itself, carrying the gmail token in `seenSources` (the
     *  residue of any attach/confirm operation), or currently
     *  anchored by a mail identity or a confirmed review item.
     *  The §4.3.2 gate depends on never missing one. */
    internal suspend fun hasGmailProvenance(
        db: SpentIADatabase,
        expense: ExpenseEntity
    ): Boolean {
        if (expense.externalId?.startsWith("gmail:") == true) return true
        if (expense.externalId?.startsWith("notif:") == true) return true
        if (expense.sourcePackage == PaymentCapture.GMAIL_PKG) return true
        if (PaymentCapture.seenSourcesOf(expense)
                .contains(PaymentCapture.GMAIL_PKG)
        ) {
            return true
        }
        if (db.mailDao().identitiesForExpense(expense.id)
                .any { it.status == MailIdentityEntity.ATTACHED }
        ) {
            return true
        }
        return db.mailDao().allReviewItems().any {
            it.expenseId == expense.id &&
                it.status != com.spentia.app.data.local.entity
                    .NotifReviewItemEntity.PENDING
        }
    }

    /** A plan BORN from a mail: its anchor expense is the candidate
     *  of a CONFIRMED/ANCHORED proposal (§4.3.2 symmetric guard). */
    internal suspend fun isMailBornPlan(db: SpentIADatabase, planId: Long): Boolean =
        db.mailDao().proposalsAnchoredOn(planId).isNotEmpty()

    /**
     * §4.3.2 gate shared by the four InstallmentPlans paths: when
     * EITHER extreme carries Gmail provenance, amount+date can never
     * mark PAID — a verifiable common reference is required (user
     * confirmation never passes through these automatic paths).
     * Returns true when the automatic link is ALLOWED.
     */
    internal suspend fun mayAutoLinkInstallment(
        db: SpentIADatabase,
        expense: ExpenseEntity,
        item: InstallmentEntity
    ): Boolean {
        val movementGmail = hasGmailProvenance(db, expense)
        val planGmail = isMailBornPlan(db, item.planId)
        if (!movementGmail && !planGmail) return true
        // Gather reference material: the anchored mail snapshots for
        // the movement, plus the proposal snapshot for mail-born
        // plans. Any literal common reference authorises the link.
        val refs = mutableListOf<String>()
        db.mailDao().identitiesForExpense(expense.id).forEach {
            refs += snapshotOf(it)?.references.orEmpty()
        }
        if (expense.externalId?.startsWith("gmail:") == true) {
            db.mailDao().identityByKey(expense.externalId)?.let {
                refs += snapshotOf(it)?.references.orEmpty()
            }
        }
        db.mailDao().proposalsAnchoredOn(item.planId).forEach {
            refs += snapshotOf(it)?.references.orEmpty()
        }
        return hasCommonReference(refs, expense)
    }

    // ---------- identity operations (§4.1.1) ----------

    sealed interface OpResult {
        /** Operation applied (or already in that exact state). */
        data object Done : OpResult

        /** Honest refusal — the operation cannot apply. */
        data class Rejected(val reason: String) : OpResult
    }

    /**
     * "Confirm own movement" — materialise the review item into a
     * real expense built EXCLUSIVELY from the persisted snapshot
     * (never re-reading Gmail): `externalId = messageKey` makes it
     * idempotent and durable; the veto list is preserved untouched.
     */
    suspend fun materialize(
        db: SpentIADatabase,
        messageKey: String
    ): OpResult = PaymentCapture.captureMutex.withLock {
        db.withTransaction {
            val identity = db.mailDao().identityByKey(messageKey)
                ?: return@withTransaction OpResult.Rejected("unknown_mail")
            val snap = snapshotOf(identity)
                ?: return@withTransaction OpResult.Rejected("no_snapshot")
            // §4.2: an UPCOMING reminder is evidence of a plan, never
            // of a charge — it can anchor as review evidence but it
            // must NEVER materialise into a performed expense.
            if (snap.kind == com.spentia.app.data.gmail
                    .PaypalMailParser.MailKind.UPCOMING
            ) {
                return@withTransaction OpResult.Rejected(
                    "upcoming_not_chargeable"
                )
            }
            // Audit: a requested/announced refund is money not yet
            // credited — it NEVER creates a movement through this
            // path either. The classification is read from the
            // persisted snapshot evidence, never re-derived.
            if (snap.movementClass == com.spentia.app.data.gmail
                    .PaypalMailParser.PENDING_REFUND
            ) {
                return@withTransaction OpResult.Rejected(
                    "pending_refund_not_chargeable"
                )
            }
            // Audit (legacy snapshots): a backup written before the
            // classification existed can carry a refund or a pending
            // request with NO movementClass — assuming EXPENSE would
            // turn it into spending. Absent or unrecognised
            // classifications refuse explicitly; the snapshot stays
            // for explicit review. Nothing is re-derived and Gmail
            // is never re-read.
            val movementType = snap.movementClass?.takeIf {
                it in VALID_MOVEMENT_TYPES
            } ?: return@withTransaction OpResult.Rejected(
                "unknown_movement_class"
            )
            if (identity.status == MailIdentityEntity.ATTACHED &&
                identity.expenseId != null
            ) {
                return@withTransaction OpResult.Done // idempotent re-confirm
            }
            db.expenseDao().countByExternalId(messageKey).let {
                if (it > 0) {
                    // Already materialised (restore race, double tap):
                    // adopt the existing row instead of duplicating.
                    val existing = db.expenseDao().getAll()
                        .first { e -> e.externalId == messageKey }
                    db.mailDao().updateIdentity(
                        identity.copy(
                            expenseId = existing.id,
                            status = MailIdentityEntity.ATTACHED,
                            decidedAt = identity.decidedAt
                                ?: System.currentTimeMillis(),
                            linkedAt = System.currentTimeMillis()
                        )
                    )
                    return@withTransaction OpResult.Done
                }
            }
            val cents = snap.amountCents
                ?: return@withTransaction OpResult.Rejected("no_amount")
            val currency = snap.currency
                ?: return@withTransaction OpResult.Rejected("no_currency")
            val timestamp = snap.internalDate ?: System.currentTimeMillis()
            val expense = ExpenseEntity(
                amountCents = cents,
                currency = currency,
                merchant = snap.merchant,
                categoryId = null,
                sourcePackage = PaymentCapture.GMAIL_PKG,
                rawText = null,
                timestamp = timestamp,
                // A credited refund materialises as a REFUND movement
                // — never an expense; the type is the validated
                // persisted classification.
                type = movementType,
                payMethod = "PayPal",
                seenSources = PaymentCapture.GMAIL_PKG,
                fxDate = com.spentia.app.data.money.FxDates.fxDateOf(timestamp),
                externalId = messageKey
            )
            val id = db.expenseDao().insert(expense)
            db.mailDao().updateIdentity(
                identity.copy(
                    expenseId = id,
                    status = MailIdentityEntity.ATTACHED,
                    decidedAt = identity.decidedAt ?: System.currentTimeMillis(),
                    linkedAt = System.currentTimeMillis()
                )
            )
            OpResult.Done
        }
    }

    /**
     * "Attach to this expense" — the user confirms the mail belongs
     * to an existing movement (bank, PayPal app, or another
     * materialised one). Persists ATTACHED + seenSources, honouring
     * every prior per-pair veto: attaching to a vetoed pair is
     * refused — the veto is only lifted by an explicit separate of
     * THAT pair first... actually the veto is permanent data; a vetoed
     * pair can never re-attach (§4.1.1 — the veto blocks re-annexing
     * "aunque el correo quede luego anclado a otro gasto").
     */
    suspend fun attachTo(
        db: SpentIADatabase,
        messageKey: String,
        expenseId: Long
    ): OpResult = PaymentCapture.captureMutex.withLock {
        db.withTransaction {
            val identity = db.mailDao().identityByKey(messageKey)
                ?: return@withTransaction OpResult.Rejected("unknown_mail")
            val expense = db.expenseDao().getById(expenseId)
                ?: return@withTransaction OpResult.Rejected("unknown_expense")
            if (expenseId in vetoedIds(identity)) {
                return@withTransaction OpResult.Rejected("pair_vetoed")
            }
            if (identity.expenseId == expenseId &&
                identity.status == MailIdentityEntity.ATTACHED
            ) {
                return@withTransaction OpResult.Done
            }
            // The financial class is part of the association's
            // identity: a REFUND mail must never anchor an EXPENSE
            // movement (or vice versa), and a mail without a valid
            // persisted class has no reliable evidence to attach.
            // Checked BEFORE any write — a mismatch changes nothing.
            val attachClass = snapshotOf(identity)?.movementClass
            if (attachClass == null ||
                attachClass !in VALID_MOVEMENT_TYPES ||
                attachClass != expense.type
            ) {
                return@withTransaction OpResult.Rejected(
                    "movement_class_mismatch"
                )
            }
            // Detach from a previous anchor first (same rules as
            // separate, but no veto): the mail moves its anchor.
            // Audit finding: when the previous anchor is the mail's
            // OWN materialisation, detaching would leave a duplicate
            // orphan movement of the same payment — the materialised
            // expense is absorbed in this same transaction when it is
            // safe (no user edits, no links of any kind), and the
            // operation refuses with an explicit conflict when it is
            // not, changing nothing at all.
            identity.expenseId?.let { prevId ->
                val prev = db.expenseDao().getById(prevId)
                if (prev != null && prev.externalId == messageKey &&
                    prevId != expenseId
                ) {
                    if (!absorbMaterialized(db, prev)) {
                        return@withTransaction OpResult.Rejected(
                            "materialized_conflict"
                        )
                    }
                } else {
                    detachFromExpense(db, prevId, messageKey)
                }
            }
            val updated = expense.copy(
                seenSources = PaymentCapture.appendSource(
                    expense, PaymentCapture.GMAIL_PKG
                ),
                payMethod = expense.payMethod ?: "PayPal"
            )
            if (updated != expense) db.expenseDao().update(updated)
            db.mailDao().updateIdentity(
                identity.copy(
                    expenseId = expenseId,
                    status = MailIdentityEntity.ATTACHED,
                    decidedAt = System.currentTimeMillis(),
                    linkedAt = System.currentTimeMillis()
                )
            )
            OpResult.Done
        }
    }

    /**
     * "Keep separate" — the durable per-pair veto (§4.1.1). Adds the
     * pair to `vetoedExpenseIds`; if the mail was anchored to that
     * very expense, the anchor drops (status VETOED — "sin ancla
     * actual, la fila persiste") and the gmail token leaves
     * `seenSources` only when no other attached mail provides it.
     */
    suspend fun keepSeparate(
        db: SpentIADatabase,
        messageKey: String,
        expenseId: Long
    ): OpResult = PaymentCapture.captureMutex.withLock {
        db.withTransaction {
            val identity = db.mailDao().identityByKey(messageKey)
                ?: return@withTransaction OpResult.Rejected("unknown_mail")
            val vetoes = vetoedIds(identity).toMutableSet()
            val alreadyVetoed = expenseId in vetoes
            val wasAnchor = identity.expenseId == expenseId
            if (alreadyVetoed && !wasAnchor) return@withTransaction OpResult.Done
            vetoes += expenseId
            if (wasAnchor) {
                val anchored = db.expenseDao().getById(expenseId)
                if (anchored != null && anchored.externalId == messageKey) {
                    // Vetoing the pair with the mail's OWN
                    // materialisation repudiates the materialisation
                    // itself — absorb it or refuse in conflict.
                    if (!absorbMaterialized(db, anchored)) {
                        return@withTransaction OpResult.Rejected(
                            "materialized_conflict"
                        )
                    }
                } else {
                    detachFromExpense(db, expenseId, messageKey)
                }
            }
            db.mailDao().updateIdentity(
                identity.copy(
                    expenseId = if (wasAnchor) null else identity.expenseId,
                    status = if (wasAnchor || identity.expenseId == null) {
                        MailIdentityEntity.VETOED
                    } else identity.status,
                    vetoedExpenseIds = gson.toJson(vetoes.sorted()),
                    decidedAt = System.currentTimeMillis()
                )
            )
            OpResult.Done
        }
    }

    /**
     * Absorbs a mail's own materialised expense as part of an explicit
     * re-anchor/veto transition (audit): the row existed solely as the
     * mail's movement, so once the mail anchors elsewhere — or the
     * pair is vetoed — keeping it would duplicate the payment.
     *
     * Returns false (explicit conflict, caller changes nothing) when
     * ANY user data would be lost: manual edits, trip assignment,
     * installment linkage in either direction, holds, recon or dedup
     * links/vetoes, or another mail still anchored to it. When clean,
     * the absorption deletes the expense inside the caller's
     * transaction and unlinks its capture-event correlations (event
     * rows are prunable metadata; their identity role is unaffected).
     */
    private suspend fun absorbMaterialized(
        db: SpentIADatabase,
        expense: ExpenseEntity
    ): Boolean {
        // Audit (ediciones invisibles): userEdited no cubre todos los
        // campos — una edicion de categoria o fecha por la UI real no
        // activa la flag. La unica referencia fiable es el snapshot
        // prístino de materialización: CUALQUIER desviacion de un
        // campo editable respecto a lo que materialize() creo es un
        // dato de usuario que no puede conservarse con seguridad.
        val identity = expense.externalId?.let {
            db.mailDao().identityByKey(it)
        }
        val snap = identity?.let { snapshotOf(it) }
        // internalDate null significa que materialize uso el reloj —
        // no reconstruible: conservadoramente no verificable, conflicto.
        val pristine = snap != null &&
            snap.amountCents != null && snap.currency != null &&
            snap.internalDate != null
        // El tipo prístino es el que materialize() creó: la clase
        // persistida y validada del snapshot (REFUND para
        // devoluciones acreditadas), no siempre EXPENSE. Snapshots
        // legacy sin clasificación solo pudieron materializarse
        // antes de la guarda — como EXPENSE.
        val pristineType = snap?.movementClass
            ?.takeIf { it in VALID_MOVEMENT_TYPES }
            ?: ExpenseType.EXPENSE
        val deviatesFromPristine = !pristine || snap == null ||
            expense.amountCents != snap.amountCents ||
            expense.currency != snap.currency ||
            expense.merchant != snap.merchant ||
            expense.timestamp != snap.internalDate ||
            expense.categoryId != null ||
            expense.type != pristineType ||
            expense.payMethod != "PayPal" ||
            expense.rawText != null ||
            expense.installmentNo != null ||
            expense.installmentTotal != null ||
            expense.seenSources != PaymentCapture.GMAIL_PKG
        val dirty = expense.userEdited ||
            deviatesFromPristine ||
            expense.tripId != null ||
            expense.installmentPlanId != null ||
            expense.chargeState != null ||
            expense.note != null ||
            db.reconDao().linkForExpense(expense.id) != null ||
            db.reconDao().vetoesForExpense(expense.id).isNotEmpty() ||
            db.dedupDao().linksForCanonical(expense.id).isNotEmpty() ||
            db.dedupDao().linkForAbsorbed(expense.id) != null ||
            db.dedupDao().allVetoes().any {
                it.expenseIdA == expense.id || it.expenseIdB == expense.id
            } ||
            db.installmentDao().rowsPaidBy(expense.id).isNotEmpty() ||
            db.installmentDao().getByPlan(expense.id).isNotEmpty() ||
            db.mailDao().identitiesForExpense(expense.id).any {
                it.messageKey != expense.externalId &&
                    it.status == MailIdentityEntity.ATTACHED
            } ||
            db.mailDao().allReviewItems().any {
                it.expenseId == expense.id &&
                    it.status != com.spentia.app.data.local.entity
                        .NotifReviewItemEntity.PENDING
            }
        if (dirty) return false
        db.captureEventDao().eventsForExpense(expense.id).forEach {
            db.captureEventDao().repointTo(it.id, null)
        }
        db.expenseDao().deleteById(expense.id)
        return true
    }

    /**
     * Removes the gmail provenance token from an expense ONLY when no
     * gmail evidence links to it any more (§4.1 — "seenSources solo
     * pierde gmail cuando ya no queda ningún correo anclado"). Audit
     * (shared provenance): the check covers EVERY link — other
     * attached mail identities, other confirmed review items, and the
     * expense's own gmail/notif origin — so reassigning one
     * notification or detaching one mail never strips provenance that
     * still-remaining evidence legitimises.
     *
     * @param excludingMessageKey mail being detached right now (its
     *   own link no longer counts as evidence)
     * @param excludingReviewItemId review item being moved right now
     *   (its own link no longer counts as evidence)
     */
    internal suspend fun stripGmailTokenIfOrphaned(
        db: SpentIADatabase,
        expenseId: Long,
        excludingMessageKey: String? = null,
        excludingReviewItemId: Long? = null
    ) {
        val expense = db.expenseDao().getById(expenseId) ?: return
        if (!PaymentCapture.seenSourcesOf(expense)
                .contains(PaymentCapture.GMAIL_PKG)
        ) {
            return
        }
        val mailEvidence = db.mailDao().identitiesForExpense(expenseId)
            .any {
                it.messageKey != excludingMessageKey &&
                    it.status == MailIdentityEntity.ATTACHED
            }
        val notifEvidence = db.mailDao().allReviewItems().any {
            it.expenseId == expenseId &&
                it.id != excludingReviewItemId &&
                it.status != com.spentia.app.data.local.entity
                    .NotifReviewItemEntity.PENDING
        }
        val intrinsic = expense.externalId?.startsWith("gmail:") == true ||
            expense.externalId?.startsWith("notif:") == true ||
            expense.sourcePackage == PaymentCapture.GMAIL_PKG
        if (mailEvidence || notifEvidence || intrinsic) return
        val sources = PaymentCapture.seenSourcesOf(expense)
            .filter { it != PaymentCapture.GMAIL_PKG }
        db.expenseDao().update(
            expense.copy(
                seenSources = sources.ifEmpty { listOf(expense.sourcePackage) }
                    .sorted().joinToString(",")
            )
        )
    }

    /** Removes the gmail provenance token from an expense when no
     *  other gmail evidence still anchors it there. */
    private suspend fun detachFromExpense(
        db: SpentIADatabase,
        expenseId: Long,
        detachedKey: String
    ) = stripGmailTokenIfOrphaned(
        db, expenseId, excludingMessageKey = detachedKey
    )

    // ---------- proposal operations (§4.2.1) ----------

    /** "Confirm the plan" — the proposal becomes CONFIRMED waiting
     *  for an anchor. ZERO financial effects: no installments, no
     *  past payments, no anchor fabrication. */
    suspend fun confirmProposal(
        db: SpentIADatabase,
        messageKey: String
    ): OpResult = PaymentCapture.captureMutex.withLock {
        db.withTransaction {
            val p = db.mailDao().proposalByKey(messageKey)
                ?: return@withTransaction OpResult.Rejected("unknown_proposal")
            when (p.status) {
                MailPlanProposalEntity.PROPOSAL -> {
                    db.mailDao().updateProposal(
                        p.copy(
                            status = MailPlanProposalEntity.CONFIRMED,
                            decidedAt = System.currentTimeMillis()
                        )
                    )
                    OpResult.Done
                }
                MailPlanProposalEntity.CONFIRMED -> OpResult.Done
                else -> OpResult.Rejected("terminal_state")
            }
        }
    }

    /** Durable rejection — a re-read of the mail never re-proposes. */
    suspend fun rejectProposal(
        db: SpentIADatabase,
        messageKey: String
    ): OpResult = PaymentCapture.captureMutex.withLock {
        db.withTransaction {
            val p = db.mailDao().proposalByKey(messageKey)
                ?: return@withTransaction OpResult.Rejected("unknown_proposal")
            when (p.status) {
                MailPlanProposalEntity.PROPOSAL,
                MailPlanProposalEntity.CONFIRMED -> {
                    db.mailDao().updateProposal(
                        p.copy(
                            status = MailPlanProposalEntity.REJECTED,
                            decidedAt = System.currentTimeMillis()
                        )
                    )
                    OpResult.Done
                }
                MailPlanProposalEntity.REJECTED -> OpResult.Done
                else -> OpResult.Rejected("terminal_state")
            }
        }
    }

    /**
     * "Anchor the plan to this real charge" — the ONLY path that
     * creates installments from a mail proposal (§4.2.1/§4.3.2).
     * Requires the anchor expense to exist (never fabricated) and
     * materialises ONLY the schedule rows carrying real amount AND
     * real date extracted from the mail — nothing is invented. The
     * confirmation is persisted as data: ANCHORED + anchorEvidence +
     * decidedAt + expenseId on the installments.
     */
    suspend fun anchorProposal(
        db: SpentIADatabase,
        messageKey: String,
        expenseId: Long
    ): OpResult = PaymentCapture.captureMutex.withLock {
        db.withTransaction {
            val p = db.mailDao().proposalByKey(messageKey)
                ?: return@withTransaction OpResult.Rejected("unknown_proposal")
            if (p.status == MailPlanProposalEntity.ANCHORED) {
                return@withTransaction OpResult.Done
            }
            if (p.status != MailPlanProposalEntity.CONFIRMED) {
                return@withTransaction OpResult.Rejected("not_confirmed")
            }
            val anchor = db.expenseDao().getById(expenseId)
                ?: return@withTransaction OpResult.Rejected("unknown_expense")
            val snap = snapshotOf(p)
                ?: return@withTransaction OpResult.Rejected("no_snapshot")
            val total = p.installmentsNo ?: snap.installmentsNo
                ?: return@withTransaction OpResult.Rejected("no_breakdown")
            val zone = ZoneId.systemDefault()
            // Real rows only: amount AND date both literally extracted.
            val rows = snap.schedule.filter { it.cents != null && it.date != null }
            if (rows.isEmpty()) {
                return@withTransaction OpResult.Rejected("no_materializable_schedule")
            }
            // The anchor expense becomes installment 1 of the plan —
            // the user's explicit anchoring IS the identity evidence,
            // recorded as data below.
            val planned = anchor.copy(
                installmentPlanId = anchor.id,
                installmentNo = 1,
                installmentTotal = total,
                payMethod = anchor.payMethod ?: "PayPal"
            )
            db.expenseDao().update(planned)
            val existing = db.installmentDao().getByPlan(anchor.id)
                .map { it.number }.toSet()
            rows.filter { it.number != 1 && it.number !in existing }
                .forEach { row ->
                    val date = runCatching {
                        LocalDate.parse(row.date)
                    }.getOrNull() ?: return@forEach
                    db.installmentDao().insertAll(
                        listOf(
                            InstallmentEntity(
                                planId = anchor.id,
                                number = row.number,
                                total = total,
                                amountCents = row.cents!!,
                                currency = snap.currency ?: anchor.currency,
                                merchant = snap.merchant ?: anchor.merchant,
                                categoryId = anchor.categoryId,
                                dueDate = date.atTime(12, 0).atZone(zone)
                                    .toInstant().toEpochMilli()
                            )
                        )
                    )
                }
            db.mailDao().updateProposal(
                p.copy(
                    status = MailPlanProposalEntity.ANCHORED,
                    candidateExpenseId = expenseId,
                    anchorEvidence = MailPlanProposalEntity.EVIDENCE_USER_CONFIRMED,
                    decidedAt = System.currentTimeMillis()
                )
            )
            OpResult.Done
        }
    }

    // ---------- anchor candidate detection (§4.2.1) ----------

    private const val CENTS_TOLERANCE = 1
    private const val ANCHOR_WINDOW_BEFORE_MS = 3 * 86_400_000L
    private const val ANCHOR_WINDOW_AFTER_MS = 10 * 86_400_000L

    /**
     * A newly captured movement that matches an open proposal's
     * installment-1 amount and schedule window only PROPOSES the
     * anchoring — `candidateExpenseId` is a suggestion, never a link
     * (§4.2.1: "ese encaje solo propone el anclaje"). With several
     * plausible proposals or an already-candidate row, nothing is
     * overwritten — ambiguity never resolves itself.
     */
    internal suspend fun detectAnchorCandidates(
        db: SpentIADatabase,
        expense: ExpenseEntity
    ) {
        if (expense.type != ExpenseType.EXPENSE ||
            expense.installmentPlanId != null || expense.chargeState != null
        ) return
        val open = db.mailDao().openProposals()
        if (open.isEmpty()) return
        val matches = open.filter { p ->
            if (p.candidateExpenseId != null) return@filter false
            val cents = p.installmentCents ?: return@filter false
            if (abs(cents - expense.amountCents) > CENTS_TOLERANCE) {
                return@filter false
            }
            val snap = snapshotOf(p)
            if (snap?.currency != null && snap.currency != expense.currency) {
                return@filter false
            }
            // Window: the first real schedule date when the mail
            // stated one; otherwise a ±window around the mail date.
            val firstDate = snap?.schedule
                ?.firstOrNull { it.number == 1 }?.date
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val center = firstDate?.atTime(12, 0)
                ?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()
                ?: snap?.internalDate ?: return@filter false
            expense.timestamp in
                (center - ANCHOR_WINDOW_BEFORE_MS)..
                    (center + ANCHOR_WINDOW_AFTER_MS)
        }
        val single = matches.singleOrNull() ?: return
        db.mailDao().updateProposal(
            single.copy(candidateExpenseId = expense.id)
        )
    }

    // ---------- transition-mode overlap (§4.5.1) ----------

    private const val OVERLAP_WINDOW_MS = 24 * 60 * 60 * 1000L

    /**
     * Counts movements with mail identity potentially overlapped by a
     * late notification. The comparison runs against the ORIGINAL
     * `snapshotJson` evidence — not only the current (possibly
     * user-edited) expense — so an edit after confirmation can never
     * blind the detection (§4.5.1 step 1). Both sources count:
     * expenses materialised with `externalId = "gmail:…"` and
     * expenses anchored by ATTACHED identities.
     */
    suspend fun countOverlapCandidates(
        db: SpentIADatabase,
        cents: Long,
        currency: String,
        eventTime: Long
    ): Int {
        var count = 0
        val seen = mutableSetOf<Long>()
        db.expenseDao().mailAnchoredExpenses().forEach { e ->
            if (e.id in seen) return@forEach
            val snap = e.externalId?.let { db.mailDao().identityByKey(it) }
                ?.let { snapshotOf(it) }
            val matchesExpense = e.amountCents == cents &&
                e.currency == currency &&
                abs(e.timestamp - eventTime) <= OVERLAP_WINDOW_MS
            val matchesSnapshot = snap != null &&
                snap.amountCents == cents && snap.currency == currency &&
                snap.internalDate != null &&
                abs(snap.internalDate - eventTime) <= OVERLAP_WINDOW_MS
            if (matchesExpense || matchesSnapshot) {
                count++
                seen += e.id
            }
        }
        db.mailDao().attachedIdentities().forEach { identity ->
            val expenseId = identity.expenseId ?: return@forEach
            if (expenseId in seen) return@forEach
            val snap = snapshotOf(identity) ?: return@forEach
            if (snap.amountCents == cents && snap.currency == currency &&
                snap.internalDate != null &&
                abs(snap.internalDate - eventTime) <= OVERLAP_WINDOW_MS
            ) {
                count++
                seen += expenseId
            }
        }
        return count
    }

    // ---------- review suggestions (substrate for GMAIL-01d) ----------

    private const val SUGGEST_WINDOW_MS = 24 * 60 * 60 * 1000L

    /** One attach suggestion for an undecided mail identity. */
    data class AttachSuggestion(
        val messageKey: String,
        val expenseId: Long,
        /** High confidence per §4.3: consistent sender + exact
         *  amount/currency + bilateral PayPal evidence ≤24 h + single
         *  unlinked candidate + verifiable operation correlator + no
         *  prior veto. Even then — never automatic. */
        val highConfidence: Boolean,
        val hasReference: Boolean
    )

    /**
     * Recomputed-on-demand suggestions (same philosophy as
     * DedupReview — no persisted queue): undecided mail identities
     * paired with candidate expenses. Pairs covered by a durable
     * per-pair veto are never suggested again.
     */
    suspend fun suggestAttachments(db: SpentIADatabase): List<AttachSuggestion> =
        db.withTransaction {
            val undecided = db.mailDao().allIdentities().filter {
                it.expenseId == null
            }
            if (undecided.isEmpty()) return@withTransaction emptyList()
            val expenses = db.expenseDao().getAll()
            val out = mutableListOf<AttachSuggestion>()
            undecided.forEach { identity ->
                val snap = snapshotOf(identity) ?: return@forEach
                val cents = snap.amountCents ?: return@forEach
                val currency = snap.currency ?: return@forEach
                val whenMs = snap.internalDate ?: return@forEach
                val vetoes = vetoedIds(identity)
                val mailClass = snap.movementClass
                val candidates = expenses.filter { e ->
                    e.id !in vetoes &&
                        e.amountCents == cents &&
                        e.currency == currency &&
                        // The financial class is identity, not a
                        // detail: a REFUND mail can only ever belong
                        // to a REFUND movement, an EXPENSE mail to an
                        // EXPENSE one. Mails without a valid persisted
                        // class propose nothing — there is no reliable
                        // evidence to compare.
                        mailClass != null &&
                        mailClass in VALID_MOVEMENT_TYPES &&
                        e.type == mailClass &&
                        // A mail's OWN materialised movement is never
                        // its own candidate (a detach+resuggest loop
                        // is impossible anyway, but the guard is
                        // free). Any OTHER expense stays eligible even
                        // when it already carries Gmail provenance or
                        // was materialised from another mail: the
                        // design's N-mails-one-payment case (plan mail
                        // + charge mail + reminder) REQUIRES repeated
                        // explicit attachment onto the same movement,
                        // and the pair veto — not the channel — is the
                        // only durable exclusion (design 4.1).
                        e.externalId != identity.messageKey &&
                        abs(e.timestamp - whenMs) <= SUGGEST_WINDOW_MS
                }
                candidates.forEach { e ->
                    val ref = hasCommonReference(snap.references, e)
                    val bilateralPaypal = e.payMethod == "PayPal" ||
                        "paypal" in (e.rawText ?: "").lowercase() ||
                        e.sourcePackage == PaymentCapture.PAYPAL_PKG
                    out += AttachSuggestion(
                        messageKey = identity.messageKey,
                        expenseId = e.id,
                        highConfidence = ref &&
                            candidates.size == 1 && bilateralPaypal,
                        hasReference = ref
                    )
                }
            }
            out
        }
}
