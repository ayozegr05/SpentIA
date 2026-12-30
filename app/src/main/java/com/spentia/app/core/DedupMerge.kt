package com.spentia.app.core

import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ChargeState
import com.spentia.app.data.local.entity.DedupLinkEntity
import com.spentia.app.data.local.entity.DedupVetoClaim
import com.spentia.app.data.local.entity.DedupVetoEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.MerchantAliasEntity
import com.spentia.app.data.local.entity.ReconVetoEntity
import com.spentia.app.data.local.entity.eventRefs
import com.spentia.app.data.local.entity.vetoClaims
import kotlinx.coroutines.sync.withLock

/**
 * DEDUP-04b: reversible manual union engine (approved design
 * `_private_review/DEDUP-04-diseno-final.md`, §3/§8).
 *
 * - **merge(canonical, absorbed, confirmAlias)** — the manual
 *   counterpart of the automatic dedup merge: the canonical expense
 *   keeps its id and absorbs the other movement's provenance
 *   (`seenSources`), empty fields, issuer evidence and best-ranked
 *   `sourcePackage`/`rawText`. The absorbed expense is snapshotted
 *   COMPLETE into `dedup_links` and deleted in the same transaction;
 *   its `capture_events` are re-pointed (persisted as replay
 *   identities, never row ids) and its `recon_vetoes` are
 *   re-assigned to the canonical row as claims (§8.2a).
 * - **unmerge(linkId)** — restores the absorbed expense with its
 *   original id, reverts the union's contributions conditionally
 *   (later edits always win and are reported as conflicts), returns
 *   its capture events and veto claims, deletes the link and writes
 *   a durable `dedup_vetoes` pair — "son gastos distintos".
 * - **restoreAbsorbedForDelete** — deleting a canonical restores
 *   every absorbed expense in the same transaction first; any
 *   failure aborts the delete entirely (§8.2c). No new vetoes: a
 *   delete is not a keep-separate decision.
 *
 * Everything runs under [PaymentCapture.captureMutex] inside one
 * Room transaction — any failure rolls back every write.
 */
object DedupMerge {

    sealed interface Result {
        /** Union persisted; `linkId` is the new dedup_links row. */
        data class Merged(val canonicalId: Long, val linkId: Long) : Result

        /** Union undone; `conflicts` lists fields the user edited
         *  after the union — preserved, never reverted. */
        data class Unmerged(val absorbedId: Long, val conflicts: List<String>) : Result

        /** A guard rejected the operation — nothing was written;
         *  `reason` is the user-visible motive. */
        data class Conflicted(val reason: String) : Result

        /** The link or one endpoint no longer exists. */
        object NotFound : Result

        /** The transaction rolled back — nothing was written. */
        data class Failed(val reason: String) : Result
    }

    private val gson = Gson()

    /** Event refs and veto claims serialize nullable keys EXPLICITLY
     *  (`"sbnKey":null`, `"vetoId":null`) — the backup validator
     *  rejects a ref whose identity fields are absent, so the
     *  default Gson would produce unrestorable rows. */
    private val gsonNulls = GsonBuilder().serializeNulls().create()

    // ---------- merge ----------

    /**
     * Union of two captured movements. Guards (§3.1/§8.1):
     * both exist and differ, same direction, no dedup veto between
     * them, the absorbed is "pure" — no `externalId` (CSV identity is
     * never absorbed), no `recon_links` of its own, not the canonical
     * of live unions. A canonical WITH recon_links is allowed — the
     * link keeps pointing at it.
     */
    /**
     * @param confirmAlias persist the observed endpoint pair as a
     *  merchant alias (§8.3).
     * @param allowSuccessive express authorization for a SUCCESSIVE
     *  union (§8.2b): the absorbed's source is already represented
     *  in the canonical. Suggestion confirmations must NOT pass it —
     *  a stale suggestion could otherwise absorb a second purchase
     *  from the same source. No automatic exceptions: the caller
     *  states the intent explicitly.
     */
    suspend fun merge(
        db: SpentIADatabase,
        canonicalId: Long,
        absorbedId: Long,
        confirmAlias: Boolean = false,
        allowSuccessive: Boolean = false
    ): Result = runCatching {
        PaymentCapture.captureMutex.withLock {
            db.withTransaction {
                if (canonicalId == absorbedId) {
                    return@withTransaction Result.Conflicted(
                        "mismo movimiento"
                    )
                }
                val canon = db.expenseDao().getById(canonicalId)
                val absorbed = db.expenseDao().getById(absorbedId)
                if (canon == null || absorbed == null) {
                    return@withTransaction Result.NotFound
                }
                if (db.dedupDao().vetoForPair(canonicalId, absorbedId) != null) {
                    return@withTransaction Result.Conflicted(
                        "existe un veto persistente entre la pareja"
                    )
                }
                if (PaymentCapture.directionOf(canon) !=
                    PaymentCapture.directionOf(absorbed)
                ) {
                    return@withTransaction Result.Conflicted(
                        "direcciones distintas"
                    )
                }
                // §8.1: the absorbed must be a "pure" movement.
                if (absorbed.externalId != null) {
                    return@withTransaction Result.Conflicted(
                        "pertenece a una fila del extracto — " +
                            "se reconcilia por el canal CSV"
                    )
                }
                if (db.reconDao().linkForExpense(absorbedId) != null) {
                    return@withTransaction Result.Conflicted(
                        "tiene una reconciliación con el extracto — " +
                            "deshazla primero"
                    )
                }
                if (db.dedupDao().linksForCanonical(absorbedId).isNotEmpty()) {
                    return@withTransaction Result.Conflicted(
                        "es canónico de uniones vivas — deshazlas primero"
                    )
                }
                // Revalidación intra-tx (auditoría): una sugerencia
                // puede quedar obsoleta entre su cálculo y la
                // confirmación del usuario — TODAS las puertas del
                // matcher se recomprueban sobre el estado persistido
                // actual; nada se escribe si alguna falla.
                revalidatePair(canon, absorbed, allowSuccessive)?.let {
                    return@withTransaction Result.Conflicted(it)
                }

                val link = doMerge(db, canon, absorbed)
                if (confirmAlias) confirmAliasFor(db, canon, absorbed)
                Result.Merged(canon.id, link)
            }
        }
    }.getOrElse { Result.Failed(it.message ?: it.javaClass.simpleName) }

    /**
     * Matcher gates revalidated on the persisted rows inside the
     * transaction — the same checks `DedupReview.suggest` applies
     * (amount, currency, 24 h window, bank↔Wallet roles, issuer,
     * state, provenance) so a stale suggestion or a direct call can
     * never merge two movements that no longer qualify. Returns the
     * rejection reason, or null when the pair still qualifies.
     * `seenSources` overlap is NOT a validity gate here: canonicals
     * legitimately accumulate sources across successive unions.
     */
    private fun revalidatePair(
        canon: ExpenseEntity,
        absorbed: ExpenseEntity,
        allowSuccessive: Boolean
    ): String? {
        if (canon.amountCents != absorbed.amountCents) {
            return "importes distintos"
        }
        if (canon.currency != absorbed.currency) {
            return "divisas distintas"
        }
        if (kotlin.math.abs(canon.timestamp - absorbed.timestamp) >
            PaymentCapture.DEDUP_WINDOW_MS
        ) {
            return "fuera de la ventana de deduplicación"
        }
        if (canon.chargeState == ChargeState.RELEASED ||
            absorbed.chargeState == ChargeState.RELEASED
        ) {
            return "movimiento liquidado"
        }
        val rc = PaymentCapture.roleOf(canon.sourcePackage)
        val ra = PaymentCapture.roleOf(absorbed.sourcePackage)
        if (!PaymentCapture.mergeEligible(rc, ra)) {
            return "roles de fuente no emparejables (solo banco↔Wallet)"
        }
        // seenSources (auditoría), ambas direcciones:
        // - La fuente del absorbido ya representada en el canónico
        //   → sugerencia obsoleta: absorbería una segunda compra de
        //   la misma fuente. Solo la autorización expresa de unión
        //   sucesiva (§8.2b, allowSuccessive) la permite — nunca una
        //   excepción automática.
        // - La fuente del canónico presente en el absorbido → la fila
        //   ya arrastra una compra de esa fuente (p. ej. un Wallet que
        //   fusionó un cargo TR previo): rechazo incondicional.
        if (!allowSuccessive &&
            absorbed.sourcePackage in PaymentCapture.seenSourcesOf(canon)
        ) {
            return "la fuente del absorbido ya está representada " +
                "en el canónico"
        }
        if (canon.sourcePackage in PaymentCapture.seenSourcesOf(absorbed)) {
            return "el absorbido ya representa la fuente del canónico"
        }
        // Un banco no empareja con un movimiento que ya representa
        // a OTRO banco (misma puerta que el matcher/sugerencias).
        if (rc == PaymentCapture.Role.BANK &&
            PaymentCapture.seenSourcesOf(absorbed).any {
                PaymentCapture.roleOf(it) == PaymentCapture.Role.BANK &&
                    it != canon.sourcePackage
            }
        ) {
            return "el absorbido ya representa a otro banco"
        }
        if (ra == PaymentCapture.Role.BANK &&
            PaymentCapture.seenSourcesOf(canon).any {
                PaymentCapture.roleOf(it) == PaymentCapture.Role.BANK &&
                    it != absorbed.sourcePackage
            }
        ) {
            return "el canónico ya representa a otro banco"
        }
        // Emisor: procedencia institucional únicamente — paquete
        // bancario o evidencia Wallet validada persistida.
        val ic = PaymentCapture.institutionalIssuer(canon)
        val ia = PaymentCapture.institutionalIssuer(absorbed)
        if (ic == null || ia == null || ic != ia) {
            return "emisor no corroborado"
        }
        return null
    }

    /** The union's writes, shared by merge and nothing else: returns
     *  the new link id. Caller guarantees all guards passed. */
    private suspend fun doMerge(
        db: SpentIADatabase,
        canon: ExpenseEntity,
        absorbed: ExpenseEntity
    ): Long {
        val added = mutableMapOf<String, PaymentCapture.FieldAdded>()
        fun note(field: String, prev: String?, new: String?) {
            if (prev != new) added[field] = PaymentCapture.FieldAdded(prev, new)
        }

        val canonSources = PaymentCapture.seenSourcesOf(canon)
        val absorbedSources = PaymentCapture.seenSourcesOf(absorbed)
        val better = PaymentCapture.sourceRank(absorbed.sourcePackage) >
            PaymentCapture.sourceRank(canon.sourcePackage)
        val isPaypal = absorbed.sourcePackage in
            setOf(PaymentCapture.PAYPAL_PKG, PaymentCapture.GMAIL_PKG) ||
            canon.payMethod == "PayPal" ||
            canon.sourcePackage in
            setOf(PaymentCapture.PAYPAL_PKG, PaymentCapture.GMAIL_PKG)

        var merged = canon.copy(
            merchant = canon.merchant?.takeIf { it.isNotBlank() }
                ?: absorbed.merchant,
            categoryId = canon.categoryId ?: absorbed.categoryId,
            sourcePackage = if (better) absorbed.sourcePackage
            else canon.sourcePackage,
            rawText = if (better) absorbed.rawText else canon.rawText,
            payMethod = if (isPaypal) "PayPal"
            else canon.payMethod ?: absorbed.payMethod,
            seenSources = (canonSources + absorbedSources)
                .filter { it.isNotBlank() }.sorted().joinToString(","),
            // issuerEvidence solo se completa si era NULL — nunca se
            // pisa lo ya acreditado (igual que el merge automático).
            issuerEvidence = canon.issuerEvidence ?: absorbed.issuerEvidence
        )
        // La evidencia fusionada puede identificar el movimiento como
        // retención (misma regla que el merge automático): solo filas
        // sin editar, sin plazos y de tipo gasto.
        if (merged.chargeState == null && !merged.userEdited &&
            merged.installmentPlanId == null &&
            merged.type == ExpenseType.EXPENSE &&
            HoldPatterns.matchesDeep(merged) != null
        ) merged = merged.copy(chargeState = ChargeState.PENDING)

        if (merged != canon) {
            note("merchant", canon.merchant, merged.merchant)
            note(
                "categoryId", canon.categoryId?.toString(),
                merged.categoryId?.toString()
            )
            note("sourcePackage", canon.sourcePackage, merged.sourcePackage)
            note("rawText", canon.rawText, merged.rawText)
            note("payMethod", canon.payMethod, merged.payMethod)
            note("issuerEvidence", canon.issuerEvidence, merged.issuerEvidence)
            note("chargeState", canon.chargeState, merged.chargeState)
            db.expenseDao().update(merged)
        }
        val sourcesAdded = (absorbedSources - canonSources)
            .filter { it.isNotBlank() }.sorted()

        // capture_events: la evidencia sigue al movimiento fusionado;
        // se persisten las identidades de replay, nunca ids de fila.
        val events = db.captureEventDao().eventsForExpense(absorbed.id)
        val refs = events.map {
            com.spentia.app.data.local.entity.DedupEventRef(
                pkg = it.sourcePackage, sbnKey = it.sbnKey,
                postTime = it.postTime, contentHash = it.contentHash
            )
        }
        events.forEach { db.captureEventDao().repointTo(it.id, canon.id) }

        // recon_vetoes del absorbido → reclamaciones (§8.2a).
        val claims = mutableListOf<DedupVetoClaim>()
        db.reconDao().vetoesForExpense(absorbed.id).forEach { v ->
            val existing = db.reconDao().vetoForPair(v.transactionId, canon.id)
            if (existing == null) {
                db.reconDao().reassignVeto(v.transactionId, absorbed.id, canon.id)
                claims += DedupVetoClaim(
                    txid = v.transactionId, origExpenseId = absorbed.id,
                    createdAt = v.createdAt, vetoId = v.id,
                    mode = DedupVetoClaim.REPOINTED
                )
            } else {
                db.reconDao().deleteVetoById(v.id)
                claims += DedupVetoClaim(
                    txid = v.transactionId, origExpenseId = absorbed.id,
                    createdAt = v.createdAt, vetoId = null,
                    mode = DedupVetoClaim.MERGED
                )
            }
        }

        val linkId = db.dedupDao().insertLink(
            DedupLinkEntity(
                canonicalExpenseId = canon.id,
                absorbedExpenseId = absorbed.id,
                absorbedSnapshot = gson.toJson(absorbed),
                fieldsAdded = added.takeIf { it.isNotEmpty() }
                    ?.let { gson.toJson(it) },
                sourcesAdded = sourcesAdded.takeIf { it.isNotEmpty() }
                    ?.joinToString(","),
                absorbedEventRefs = refs.takeIf { it.isNotEmpty() }
                    ?.let { gsonNulls.toJson(it) },
                reassignedVetoIds = claims.takeIf { it.isNotEmpty() }
                    ?.let { gsonNulls.toJson(it) },
                matchTier = "MANUAL"
            )
        )
        // Borrado directo por DAO — SIN la cascada del repositorio:
        // los dedup_vetoes del absorbido contra terceros se conservan
        // (su id se reserva y se restaura con el mismo valor).
        db.expenseDao().deleteById(absorbed.id)
        return linkId
    }

    /** Checkbox "recordar esta correspondencia": el par exacto
     *  observado — identidad completa + fuente de CADA lado. */
    private suspend fun confirmAliasFor(
        db: SpentIADatabase,
        canon: ExpenseEntity,
        absorbed: ExpenseEntity
    ) {
        val idA = PaymentCapture.merchantIdentity(canon.merchant)
        val idB = PaymentCapture.merchantIdentity(absorbed.merchant)
        if (idA == null || idB == null) return
        val alias = MerchantAliasEntity(
            identityA = idA, pkgA = canon.sourcePackage,
            identityB = idB, pkgB = absorbed.sourcePackage,
            labelA = canon.merchant, labelB = absorbed.merchant
        ).let {
            // Mismo orden de normalización que DedupDao.insertAlias.
            if (it.identityA < it.identityB ||
                (it.identityA == it.identityB && it.pkgA <= it.pkgB)
            ) it else it.copy(
                identityA = it.identityB, pkgA = it.pkgB,
                identityB = it.identityA, pkgB = it.pkgA,
                labelA = it.labelB, labelB = it.labelA
            )
        }
        if (db.dedupDao().aliasForEndpoints(
                alias.identityA, alias.pkgA, alias.identityB, alias.pkgB
            ) == null
        ) db.dedupDao().insertAliasRaw(alias)
    }

    // ---------- unmerge ----------

    /**
     * Undo ONE union by link id (decision 1 — each union is undone
     * individually, in any order):
     * 1. Restore the absorbed expense from its snapshot, original id.
     *    Occupied id → [Result.Failed], nothing written.
     * 2. Conditional reversal on the canonical (§8.2b): each
     *    fieldsAdded entry reverts only while actual==introduced;
     *    shared contributions transfer to the oldest living union
     *    that provides the field; prev-refs of later living unions
     *    are rewritten so chained undos converge.
     * 3. Events go back by full replay identity — unique match only;
     *    missing/ambiguous refs are skipped, never fabricated.
     * 4. Veto claims resolve per §8.2a (transfer, recreate, collision,
     *    revoked claims never resurrected).
     * 5. The link dies and the durable pair veto is written.
     */
    suspend fun unmerge(db: SpentIADatabase, linkId: Long): Result = runCatching {
        PaymentCapture.captureMutex.withLock {
            db.withTransaction {
                val link = db.dedupDao().linkById(linkId)
                    ?: return@withTransaction Result.NotFound
                val canon = db.expenseDao().getById(link.canonicalExpenseId)
                if (canon == null) {
                    // Link huérfano (borrado directo sin cascada) —
                    // higiene: sin canónico no hay nada que revertir.
                    db.dedupDao().deleteLinkById(link.id)
                    return@withTransaction Result.NotFound
                }
                val absorbed = restoreAbsorbed(db, link)
                    ?: return@withTransaction Result.Failed(
                        "el id ${link.absorbedExpenseId} está ocupado"
                    )
                val otherLive = db.dedupDao()
                    .linksForCanonical(canon.id).filter { it.id != link.id }
                val (reverted, conflicts) =
                    revertUnion(db, canon, link, absorbed, otherLive)
                if (reverted != canon) db.expenseDao().update(reverted)
                repointEventsBack(db, link, absorbed.id)
                resolveVetoClaims(db, canon.id, link, absorbed.id, otherLive)
                db.dedupDao().deleteLinkById(link.id)
                // «Son gastos distintos» — decisión durable (§3.unmerge).
                if (db.dedupDao().vetoForPair(canon.id, absorbed.id) == null) {
                    db.dedupDao().insertVeto(
                        DedupVetoEntity(
                            expenseIdA = minOf(canon.id, absorbed.id),
                            expenseIdB = maxOf(canon.id, absorbed.id)
                        )
                    )
                }
                Result.Unmerged(absorbed.id, conflicts)
            }
        }
    }.getOrElse { Result.Failed(it.message ?: it.javaClass.simpleName) }

    // ---------- canonical delete (§8.2c) ----------

    /**
     * Restore every absorbed expense of a canonical that is being
     * deleted — SAME transaction, before the delete, union order.
     * No new vetoes (a delete is not a keep-separate decision).
     * Any failure throws → the caller's transaction rolls back and
     * the canonical is NOT deleted.
     */
    internal suspend fun restoreAbsorbedForDelete(
        db: SpentIADatabase,
        canonicalId: Long
    ) {
        val links = db.dedupDao().linksForCanonical(canonicalId)
            .sortedBy { it.linkedAt }
        links.forEach { link ->
            val absorbed = restoreAbsorbed(db, link)
                ?: throw IllegalStateException(
                    "dedup restore: id ${link.absorbedExpenseId} ocupado"
                )
            repointEventsBack(db, link, absorbed.id)
            resolveVetoClaims(db, canonicalId, link, absorbed.id, emptyList())
            db.dedupDao().deleteLinkById(link.id)
        }
    }

    /** Insert the snapshot with its original id; null → occupied. */
    private suspend fun restoreAbsorbed(
        db: SpentIADatabase,
        link: DedupLinkEntity
    ): ExpenseEntity? {
        val absorbed = runCatching {
            gson.fromJson(link.absorbedSnapshot, ExpenseEntity::class.java)
        }.getOrNull()
        if (absorbed == null || absorbed.id != link.absorbedExpenseId) {
            throw IllegalStateException("dedup snapshot ilegible")
        }
        if (db.expenseDao().getById(absorbed.id) != null) return null
        db.expenseDao().insert(absorbed)
        return absorbed
    }

    // ---------- conditional reversal (§8.2b) ----------

    private fun snapshotOf(link: DedupLinkEntity): ExpenseEntity? =
        runCatching {
            gson.fromJson(link.absorbedSnapshot, ExpenseEntity::class.java)
        }.getOrNull()

    private fun fieldOf(e: ExpenseEntity, field: String): String? = when (field) {
        "merchant" -> e.merchant
        "categoryId" -> e.categoryId?.toString()
        "sourcePackage" -> e.sourcePackage
        "rawText" -> e.rawText
        "payMethod" -> e.payMethod
        "issuerEvidence" -> e.issuerEvidence
        "chargeState" -> e.chargeState
        else -> null
    }

    private fun withField(
        e: ExpenseEntity, field: String, v: String?
    ): ExpenseEntity = when (field) {
        "merchant" -> e.copy(merchant = v)
        "categoryId" -> e.copy(categoryId = v?.toLongOrNull())
        "sourcePackage" -> v?.let { e.copy(sourcePackage = it) } ?: e
        "rawText" -> e.copy(rawText = v)
        "payMethod" -> e.copy(payMethod = v)
        "issuerEvidence" -> e.copy(issuerEvidence = v)
        "chargeState" -> e.copy(chargeState = v)
        else -> e
    }

    /**
     * Revert exactly what THIS union wrote, in place:
     * - `sourcesAdded`: a package only leaves `seenSources` when no
     *   other living union still needs it (its snapshot or its own
     *   sourcesAdded) and it isn't the canonical's own source. A
     *   retained source transfers its removal duty to the oldest
     *   living union carrying it — otherwise that union's own
     *   `sourcesAdded` is empty (its merge added nothing new) and the
     *   source would stay residual after it is undone.
     * - `fieldsAdded`: revert only while actual == introduced; a
     *   living union whose snapshot provides the field INHERITS the
     *   contribution (the canonical keeps its value, the entry moves
     *   to that union's link); user edits → conflict, preserved.
     * - `previo` of every living later union pointing at this union's
     *   `introducido` is rewritten to this union's `previo`, so
     *   chained undos converge to the same final state.
     */
    private suspend fun revertUnion(
        db: SpentIADatabase,
        canon: ExpenseEntity,
        link: DedupLinkEntity,
        absorbed: ExpenseEntity,
        otherLive: List<DedupLinkEntity>
    ): Pair<ExpenseEntity, List<String>> {
        val conflicts = mutableListOf<String>()
        var e = canon

        // Los campos se revierten ANTES que las fuentes: la
        // procedencia residual se evalúa contra el sourcePackage
        // ya restablecido — si esta unión movió sourcePackage al
        // paquete absorbido, ese paquete deja de ser el origen del
        // canónico y no puede quedar residual en seenSources.
        val fields = PaymentCapture.parseFieldsAdded(gson, link.fieldsAdded)
        fields.forEach { (field, fa) ->
            val actual = fieldOf(e, field)
            if (actual == fa.second) {
                // ¿Otra unión viva aporta este campo? La más antigua
                // cuyo snapshot lo tenga y que NO haya registrado la
                // contribución en su propio fieldsAdded la hereda.
                val donor = otherLive
                    .sortedBy { it.linkedAt }
                    .firstOrNull { l ->
                        val snap = snapshotOf(l) ?: return@firstOrNull false
                        snapshotFieldOf(snap, field) != null &&
                            PaymentCapture.parseFieldsAdded(gson, l.fieldsAdded)
                                .containsKey(field).not()
                    }
                if (donor != null) {
                    val v = snapshotFieldOf(snapshotOf(donor)!!, field)
                    e = withField(e, field, v)
                    transferFieldEntry(db, donor.id, field, fa.first, v)
                } else {
                    e = withField(e, field, fa.first)
                }
            } else {
                conflicts += field
            }
            // Reescritura de `previo` en uniones vivas posteriores:
            // cualquier entrada cuyo previo era el introducido de esta
            // unión pasa al previo de esta — deshacerla después lleva
            // el campo al mismo origen. La fila se relee fresca porque
            // transferFieldEntry pudo escribirla en esta misma pasada.
            otherLive.forEach { l ->
                val fresh = db.dedupDao().linkById(l.id) ?: return@forEach
                val lf = PaymentCapture.parseFieldsAdded(gson, fresh.fieldsAdded)
                    .toMutableMap()
                val cur = lf[field]
                if (cur != null && cur.first == fa.second) {
                    lf[field] = cur.copy(first = fa.first)
                    db.dedupDao().updateLink(
                        fresh.copy(fieldsAdded = gson.toJson(lf))
                    )
                }
            }
        }
        val addedSources = link.sourcesAdded?.split(",")
            ?.filter { it.isNotBlank() } ?: emptyList()
        if (addedSources.isNotEmpty()) {
            val neededElsewhere = otherLive.flatMap { l ->
                val snap = snapshotOf(l)
                (snap?.let { PaymentCapture.seenSourcesOf(it) }?.toList()
                    ?: emptyList()) +
                    (l.sourcesAdded?.split(",") ?: emptyList())
            }.toSet()
            // `e.sourcePackage` ya refleja la reversión de campos —
            // una fuente residual del paquete absorbido solo se
            // conserva si otra unión viva aún la necesita.
            val remove = addedSources.filter {
                it != e.sourcePackage && it !in neededElsewhere
            }
            if (remove.isNotEmpty()) {
                val keep = PaymentCapture.seenSourcesOf(e) - remove.toSet()
                e = e.copy(
                    seenSources = (if (keep.isEmpty()) setOf(e.sourcePackage)
                    else keep).sorted().joinToString(",")
                )
            }
            // Retained-for-others sources transfer the removal duty to
            // the oldest living union carrying them (its snapshot or
            // already its sourcesAdded — in the latter case the duty
            // already exists and nothing is written).
            addedSources.filter { it in neededElsewhere }.forEach { src ->
                val dutyHeld = otherLive.any { l ->
                    l.sourcesAdded?.split(",")?.contains(src) == true
                }
                if (!dutyHeld) {
                    otherLive.sortedBy { it.linkedAt }
                        .firstOrNull { l ->
                            snapshotOf(l)?.let {
                                src in PaymentCapture.seenSourcesOf(it)
                            } == true
                        }
                        ?.let { transferSourceEntry(db, it.id, src) }
                }
            }
        }
        return e to conflicts
    }

    /** A snapshot "aports" a field when its value is non-null and,
     *  for merchant/rawText, non-blank. */
    private fun snapshotFieldOf(e: ExpenseEntity, field: String): String? =
        fieldOf(e, field)?.takeIf {
            when (field) {
                "merchant", "rawText" -> it.isNotBlank()
                else -> true
            }
        }

    /** Re-reads the row: several fields can transfer to the same
     *  living union in one pass — a stale entity would clobber the
     *  entries written moments before. */
    private suspend fun transferFieldEntry(
        db: SpentIADatabase,
        linkId: Long,
        field: String,
        prev: String?,
        introduced: String?
    ) {
        val fresh = db.dedupDao().linkById(linkId) ?: return
        val lf = PaymentCapture.parseFieldsAdded(gson, fresh.fieldsAdded)
            .toMutableMap()
        lf[field] = PaymentCapture.FieldAdded(prev, introduced)
        db.dedupDao().updateLink(fresh.copy(fieldsAdded = gson.toJson(lf)))
    }

    /** Same discipline as [transferFieldEntry]: the row is re-read so
     *  several sources transferred to the same union in one pass never
     *  clobber each other. */
    private suspend fun transferSourceEntry(
        db: SpentIADatabase,
        linkId: Long,
        source: String
    ) {
        val fresh = db.dedupDao().linkById(linkId) ?: return
        val cur = fresh.sourcesAdded?.split(",")
            ?.filter { it.isNotBlank() }?.toMutableList()
            ?: mutableListOf()
        if (source in cur) return
        cur += source
        db.dedupDao().updateLink(
            fresh.copy(sourcesAdded = cur.sorted().joinToString(","))
        )
    }

    // ---------- capture_events (replay identity) ----------

    /**
     * Re-point each persisted event ref back to the restored expense.
     * A ref resolves ONLY by its full replay identity
     * {pkg, sbnKey, postTime, contentHash} against live rows, and only
     * when exactly ONE event matches — missing (pruned/fresh install)
     * or ambiguous refs are skipped, never fabricated.
     */
    private suspend fun repointEventsBack(
        db: SpentIADatabase,
        link: DedupLinkEntity,
        absorbedId: Long
    ) {
        link.eventRefs().forEach { ref ->
            val hits = db.captureEventDao()
                .candidatesFor(ref.pkg, ref.sbnKey)
                .filter {
                    ref.matches(it) &&
                        it.expenseId == link.canonicalExpenseId
                }
            if (hits.size == 1) {
                db.captureEventDao().repointTo(hits.single().id, absorbedId)
            }
        }
    }

    // ---------- veto claims (§8.2a) ----------

    /**
     * Resolve THIS union's active claims on unmerge/delete:
     * - `REPOINTED` with its row still at (txid → canonical): if
     *   another living union claims the same pair, the row STAYS and
     *   ownership transfers to the oldest living claim (it becomes
     *   REPOINTED with the row's vetoId) while (txid → absorbed) is
     *   created for the restored expense. Otherwise the row re-points
     *   to the absorbed expense — or is deleted on collision.
     * - `REPOINTED`/`MERGED` whose row is gone (or whose pair row is
     *   a user veto created after the union — vetoId mismatch):
     *   (txid → absorbed) is recreated with the original createdAt.
     * - Inactive (user-revoked) claims never resurrect anything.
     */
    private suspend fun resolveVetoClaims(
        db: SpentIADatabase,
        canonicalId: Long,
        link: DedupLinkEntity,
        absorbedId: Long,
        otherLive: List<DedupLinkEntity>
    ) {
        link.vetoClaims().filter { it.active }.forEach { claim ->
            val pairRow = db.reconDao().vetoForPair(claim.txid, canonicalId)
            val owned = claim.mode == DedupVetoClaim.REPOINTED &&
                pairRow != null && pairRow.id == claim.vetoId
            if (owned) {
                // Heredero sobre estado FRESCO: una resolución previa
                // de esta misma pasada pudo haber actualizado el
                // enlace (fieldsAdded transferidas, otra reclamación).
                val heir = otherLive
                    .mapNotNull { db.dedupDao().linkById(it.id) }
                    .filter { l ->
                        l.vetoClaims().any {
                            it.active && it.txid == claim.txid
                        }
                    }
                    .minByOrNull { it.linkedAt }
                if (heir != null) {
                    // La fila permanece en el canónico sirviendo a la
                    // unión viva más antigua; el absorbido recupera
                    // su propia fila del veto.
                    transferClaim(db, heir.id, claim.txid, pairRow!!.id)
                    insertVetoIfAbsent(db, claim, absorbedId)
                } else if (
                    db.reconDao().vetoForPair(claim.txid, absorbedId) != null
                ) {
                    db.reconDao().deleteVetoById(pairRow!!.id)
                } else {
                    db.reconDao().reassignVeto(
                        claim.txid, canonicalId, absorbedId
                    )
                }
            } else {
                insertVetoIfAbsent(db, claim, absorbedId)
            }
        }
    }

    private suspend fun insertVetoIfAbsent(
        db: SpentIADatabase,
        claim: DedupVetoClaim,
        expenseId: Long
    ) {
        if (db.reconDao().vetoForPair(claim.txid, expenseId) == null) {
            db.reconDao().insertVeto(
                ReconVetoEntity(
                    transactionId = claim.txid, expenseId = expenseId,
                    createdAt = claim.createdAt
                )
            )
        }
    }

    /** Ownership transfer: the heir union's claim for `txid` becomes
     *  REPOINTED owning `vetoId` — the surviving row keeps serving
     *  it. The link is re-read inside the transaction: earlier field
     *  transfers or claim resolutions of this same unmerge may have
     *  written it — a stale entity would clobber their changes. */
    private suspend fun transferClaim(
        db: SpentIADatabase,
        heirId: Long,
        txid: String,
        vetoId: Long
    ) {
        val heir = db.dedupDao().linkById(heirId) ?: return
        val claims = heir.vetoClaims().map {
            if (it.txid == txid && it.active) it.copy(
                mode = DedupVetoClaim.REPOINTED, vetoId = vetoId
            ) else it
        }
        db.dedupDao().updateLink(
            heir.copy(reassignedVetoIds = gsonNulls.toJson(claims))
        )
    }

    /**
     * User revocation of a recon veto row (txid → expenseId): that
     * row may serve several live claims across unions — ALL of them
     * become inactive (the visible decision was unique; revoking it
     * lifts the veto for every contributor). Called by
     * [ReconUndo.revokeVeto] before the row is deleted. Revoked
     * claims are never resurrected on unmerge.
     */
    internal suspend fun deactivateClaimsFor(
        db: SpentIADatabase,
        txid: String,
        expenseId: Long
    ) {
        db.dedupDao().linksForCanonical(expenseId).forEach { link ->
            val claims = link.vetoClaims()
            if (claims.any { it.active && it.txid == txid }) {
                db.dedupDao().updateLink(
                    link.copy(
                        reassignedVetoIds = gson.toJson(
                            claims.map {
                                if (it.txid == txid) it.copy(active = false)
                                else it
                            }
                        )
                    )
                )
            }
        }
    }
}
