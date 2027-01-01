package com.spentia.app.data.repository

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ChargeState
import com.spentia.app.data.local.entity.DedupLinkEntity
import com.spentia.app.data.local.entity.DedupVetoEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.FxRateEntity
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.InstallmentStatus
import com.spentia.app.data.local.entity.MailIdentityEntity
import com.spentia.app.data.local.entity.MailPlanProposalEntity
import com.spentia.app.data.local.entity.NotifReviewItemEntity
import com.spentia.app.data.local.entity.MerchantAliasEntity
import com.spentia.app.data.local.entity.MerchantRuleEntity
import com.spentia.app.data.local.entity.ReconLinkEntity
import com.spentia.app.data.local.entity.ReconVetoEntity
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.money.AmountConverter
import com.spentia.app.data.money.FxDates

/**
 * Strict pre-write validation for backup files.
 *
 * Operates on the raw [JsonObject] rather than trusting Gson mapping:
 * Gson does NOT apply Kotlin constructor defaults (missing non-nullable
 * fields silently get JVM defaults: 0 / false / null), so a field absent
 * from the file is indistinguishable from a real value unless checked
 * explicitly at JSON level.
 *
 * A file that passes [parse] is guaranteed to be internally coherent and
 * safe to insert; semantic invariants (references, enums, plan anchors,
 * installment numbering) are enforced here, never "repaired" later.
 */
object BackupValidator {

    sealed interface Result {
        /** File fully validated; [data] is safe to write. */
        data class Ok(val data: BackupManager.BackupData) : Result

        /** JSON parsed but violates the format contract — data untouched. */
        data class Invalid(val reason: String) : Result

        /** JSON valid but the format version is outside the supported range. */
        data class Unsupported(val version: Int?) : Result
    }

    fun parse(json: String): Result {
        val root = runCatching { JsonParser.parseString(json) }
            .getOrNull() ?: return Result.Invalid("file is not valid JSON")
        if (!root.isJsonObject) return Result.Invalid("backup is not a JSON object")
        val obj = root.asJsonObject

        val versionEl = obj.get("version")
            ?: return Result.Invalid("missing version")
        if (!versionEl.isJsonPrimitive || !versionEl.asJsonPrimitive.isNumber) {
            return Result.Invalid("version is not a number")
        }
        // Exact integer only: fractional or overflowing versions are
        // invalid files, not truncatable numbers.
        val version = versionEl.asJsonPrimitive.asString.toIntOrNull()
            ?: return Result.Invalid("version is not an integer")
        if (version !in BackupManager.MIN_VERSION..BackupManager.VERSION) {
            return Result.Unsupported(version)
        }

        val categories = table(obj, "categories", required = true)
            ?: return Result.Invalid("missing or invalid categories array")
        val rules = table(obj, "rules", required = true)
            ?: return Result.Invalid("missing or invalid rules array")
        val expenses = table(obj, "expenses", required = true)
            ?: return Result.Invalid("missing or invalid expenses array")
        // Historical ambiguity, documented: a v1 file without "trips" can be
        // a legitimate pre-trips backup OR a newer backup truncated before
        // that key. Both are accepted as "no trips" — the caller already
        // requires explicit user confirmation for every v1 restore.
        val trips = table(obj, "trips", required = version >= 2)
            ?: return Result.Invalid("missing or invalid trips array")
        // v1 never exported installments; the key is tolerated if present.
        val installments = table(obj, "installments", required = version >= 2)
            ?: return Result.Invalid("missing or invalid installments array")
        // v4 exports the FX cache; earlier files legitimately lack it.
        val fxRates = table(obj, "fxRates", required = version >= 4)
            ?: return Result.Invalid("missing or invalid fxRates array")
        // v6 (RECON-01a): link/veto tables. Earlier builds legitimately
        // lack them — no links exist in a pre-reconciliation backup.
        val reconLinks = table(obj, "reconLinks", required = version >= 6)
            ?: return Result.Invalid("missing or invalid reconLinks array")
        val reconVetoes = table(obj, "reconVetoes", required = version >= 6)
            ?: return Result.Invalid("missing or invalid reconVetoes array")
        // v7 (DEDUP-04a): manual unions, pair vetoes, merchant aliases.
        val dedupLinks = table(obj, "dedupLinks", required = version >= 7)
            ?: return Result.Invalid("missing or invalid dedupLinks array")
        val dedupVetoes = table(obj, "dedupVetoes", required = version >= 7)
            ?: return Result.Invalid("missing or invalid dedupVetoes array")
        val merchantAliases = table(
            obj, "merchantAliases", required = version >= 7
        ) ?: return Result.Invalid("missing or invalid merchantAliases array")
        // v8 (GMAIL-01c): durable mail identity and plan-proposal
        // tables. Earlier files legitimately lack them - no mail
        // decisions exist in a pre-Gmail backup.
        val mailIdentities = table(
            obj, "mailIdentities", required = version >= 8
        ) ?: return Result.Invalid("missing or invalid mailIdentities array")
        val mailPlanProposals = table(
            obj, "mailPlanProposals", required = version >= 8
        ) ?: return Result.Invalid("missing or invalid mailPlanProposals array")
        // v8 (audit): durable transition-mode notification inbox -
        // payments pending review must survive backup/restore.
        val notifReviewItems = table(
            obj, "notifReviewItems", required = version >= 8
        ) ?: return Result.Invalid("missing or invalid notifReviewItems array")

        return runCatching {
            val cats = parseElements(categories, ::category)
            val rls = parseElements(rules, ::rule)
            val exps = parseElements(expenses, ::expense)
            val trps = parseElements(trips, ::trip)
            val insts = parseElements(installments, ::installment)
            val rates = parseElements(fxRates, ::fxRate)
            val links = parseElements(reconLinks, ::reconLink)
            val vetoes = parseElements(reconVetoes, ::reconVeto)
            val dLinks = parseElements(dedupLinks, ::dedupLink)
            val dVetoes = parseElements(dedupVetoes, ::dedupVeto)
            val aliases = parseElements(merchantAliases, ::merchantAlias)
            val mIds = parseElements(mailIdentities, ::mailIdentity)
            val mProps = parseElements(mailPlanProposals, ::mailPlanProposal)
            val nItems = parseElements(notifReviewItems, ::notifReviewItem)
            checkSemantics(cats, rls, exps, trps, insts, rates, version)
            checkReconSemantics(links, vetoes)
            checkDedupSemantics(dLinks, dVetoes, aliases, exps)
            checkMailSemantics(mIds, mProps)
            checkNotifReviewSemantics(nItems)
            Result.Ok(
                BackupManager.BackupData(
                    version = version,
                    categories = cats,
                    rules = rls,
                    expenses = exps,
                    trips = trps,
                    installments = insts,
                    fxRates = rates,
                    reconLinks = links,
                    reconVetoes = vetoes,
                    dedupLinks = dLinks,
                    dedupVetoes = dVetoes,
                    merchantAliases = aliases,
                    mailIdentities = mIds,
                    mailPlanProposals = mProps,
                    notifReviewItems = nItems,
                    gmailApiEra = obj.field("gmailApiEra")
                        ?.let {
                            if (!it.isJsonPrimitive || !it.asJsonPrimitive.isBoolean) {
                                fail("non-boolean gmailApiEra")
                            }
                            it.asBoolean
                        },
                    gmailNotifAutoCapture = obj.field("gmailNotifAutoCapture")
                        ?.let {
                            it.takeIf { p -> p.isBoolean }?.asBoolean
                                ?: fail("non-boolean gmailNotifAutoCapture")
                        }
                )
            )
        }.getOrElse { e ->
            if (e is BackupException) Result.Invalid(e.message ?: "invalid backup")
            else Result.Invalid("unparseable entity data")
        }
    }

    // ---------- element shape ----------

    private fun table(obj: JsonObject, key: String, required: Boolean): JsonArray? {
        val el = obj.get(key) ?: return if (required) null else JsonArray()
        return el.takeIf { it.isJsonArray }?.asJsonArray
    }

    private fun <T> parseElements(
        arr: JsonArray,
        element: (JsonObject) -> T
    ): List<T> = arr.map { el ->
        if (!el.isJsonObject) fail("array element is not an object")
        element(el.asJsonObject)
    }

    private class BackupException(msg: String) : Exception(msg)
    private fun fail(msg: String): Nothing = throw BackupException(msg)

    private fun JsonObject.field(key: String): JsonPrimitive? {
        val el = get(key) ?: return null
        if (el.isJsonNull) return null
        return el.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
            ?: fail("$key must be a primitive")
    }

    // toLongOrNull rejects fractions ("1.5"), scientific notation and
    // Long overflow — never silently truncates or wraps.
    private fun JsonPrimitive.exactLong(key: String): Long {
        if (!isNumber) fail("non-numeric $key")
        return asString.toLongOrNull() ?: fail("$key is not an integer or out of range")
    }

    private fun JsonObject.reqNum(key: String) =
        (field(key) ?: fail("missing $key")).exactLong(key)

    private fun JsonObject.optNum(key: String): Long? =
        field(key)?.exactLong(key)

    // Int-typed entity fields additionally check Int range.
    private fun JsonObject.optInt(key: String): Int? =
        field(key)?.exactLong(key)?.also {
            if (it !in Int.MIN_VALUE..Int.MAX_VALUE) fail("$key out of range")
        }?.toInt()

    private fun JsonObject.reqStr(key: String) =
        field(key)?.takeIf { it.isString }?.asString ?: fail("missing or non-string $key")

    private fun JsonObject.optStr(key: String): String? =
        field(key)?.let { it.takeIf { p -> p.isString }?.asString ?: fail("non-string $key") }

    private fun JsonObject.optBool(key: String): Boolean? =
        field(key)?.let { it.takeIf { p -> p.isBoolean }?.asBoolean ?: fail("non-boolean $key") }

    // ---------- per-entity parsing with explicit migration defaults ----------

    private val gson = Gson()

    private fun category(o: JsonObject): CategoryEntity {
        o.reqNum("id"); o.reqStr("name"); o.reqStr("icon"); o.reqStr("colorHex")
        o.optNum("budgetCents")
        return gson.fromJson(o, CategoryEntity::class.java)
    }

    private fun rule(o: JsonObject): MerchantRuleEntity {
        o.reqNum("id"); o.reqStr("keyword"); o.reqStr("merchantName"); o.reqNum("categoryId")
        val enabled = o.optBool("enabled")
        // Gson ignores the Kotlin default (true); an absent key in a
        // historical file would silently become false.
        return gson.fromJson(o, MerchantRuleEntity::class.java)
            .copy(enabled = enabled ?: true)
    }

    private fun expense(o: JsonObject): ExpenseEntity {
        o.reqNum("id"); o.reqNum("amountCents"); o.reqStr("currency")
        o.reqStr("sourcePackage"); o.reqNum("timestamp")
        o.optStr("merchant"); o.optStr("rawText"); o.optStr("note")
        o.optStr("type"); o.optStr("payMethod")
        o.optNum("categoryId"); o.optNum("tripId")
        o.optNum("installmentPlanId"); o.optInt("installmentNo"); o.optInt("installmentTotal")
        o.optBool("tripManual"); o.optBool("userEdited")
        o.optStr("chargeState"); o.optStr("seenSources")
        // CSV-01 (v5): optional provenance/context fields — strict
        // typing, absent on rows predating the columns.
        o.optNum("originalAmountCents")
        val originalCurrency = o.optStr("originalCurrency")
        o.optStr("externalId")
        if (originalCurrency != null && originalCurrency.isBlank()) {
            fail("expense has blank originalCurrency")
        }
        val fxDate = o.optStr("fxDate")
        if (fxDate != null && !FxDates.isIsoDate(fxDate)) {
            fail("expense fxDate is not an ISO date")
        }
        // RECON-01a (v6): immutable issuer token — never a free text.
        o.optStr("issuerEvidence")?.let {
            if (it.isBlank()) fail("expense has blank issuerEvidence")
        }
        return gson.fromJson(o, ExpenseEntity::class.java)
    }

    private fun fxRate(o: JsonObject): FxRateEntity {
        o.reqStr("requestDate"); o.reqStr("effectiveDate")
        o.reqStr("base"); o.reqStr("quote"); o.reqNum("rateMicros")
        o.reqStr("source"); o.reqNum("fetchedAt")
        o.optBool("pinned")
        return gson.fromJson(o, FxRateEntity::class.java)
    }

    /** RECON-01a: a link row — strict shape; the JSON snapshot fields
     *  are opaque strings (validated on use, not trusted blindly). */
    private fun reconLink(o: JsonObject): ReconLinkEntity {
        o.reqNum("id"); o.reqStr("transactionId"); o.reqNum("expenseId")
        o.reqStr("linkKind"); o.reqStr("matchTier")
        o.optStr("fieldsAdded"); o.optStr("sourcesAdded")
        o.optStr("csvSnapshot"); o.optStr("captureEvents")
        o.optStr("issuerObserved"); o.reqNum("linkedAt")
        return gson.fromJson(o, ReconLinkEntity::class.java)
    }

    private fun reconVeto(o: JsonObject): ReconVetoEntity {
        o.reqNum("id"); o.reqStr("transactionId"); o.reqNum("expenseId")
        o.reqNum("createdAt")
        return gson.fromJson(o, ReconVetoEntity::class.java)
    }

    /** DEDUP-04a: a manual union row — strict shape; the JSON snapshot
     *  fields are opaque strings (validated on use). */
    private fun dedupLink(o: JsonObject): DedupLinkEntity {
        o.reqNum("id"); o.reqNum("canonicalExpenseId")
        o.reqNum("absorbedExpenseId"); o.reqStr("absorbedSnapshot")
        o.optStr("fieldsAdded"); o.optStr("sourcesAdded")
        o.optStr("absorbedEventRefs"); o.optStr("reassignedVetoIds")
        o.reqStr("matchTier"); o.reqNum("linkedAt")
        return gson.fromJson(o, DedupLinkEntity::class.java)
    }

    private fun dedupVeto(o: JsonObject): DedupVetoEntity {
        o.reqNum("id"); o.reqNum("expenseIdA"); o.reqNum("expenseIdB")
        o.reqNum("createdAt")
        return gson.fromJson(o, DedupVetoEntity::class.java)
    }

    private fun merchantAlias(o: JsonObject): MerchantAliasEntity {
        o.reqNum("id"); o.reqStr("identityA"); o.reqStr("pkgA")
        o.reqStr("identityB"); o.reqStr("pkgB")
        o.optStr("labelA"); o.optStr("labelB"); o.reqNum("createdAt")
        return gson.fromJson(o, MerchantAliasEntity::class.java)
    }

    /** GMAIL-01c: durable mail identity - strict shape; snapshotJson
     *  is opaque (validated on use); vetoedExpenseIds must be a JSON
     *  array of ids. */
    private fun mailIdentity(o: JsonObject): MailIdentityEntity {
        o.reqNum("id"); o.reqStr("messageKey"); o.reqStr("accountHash")
        o.optNum("expenseId"); o.reqStr("vetoedExpenseIds")
        o.reqStr("status"); o.optStr("snapshotJson")
        o.optNum("linkedAt"); o.optNum("decidedAt")
        return gson.fromJson(o, MailIdentityEntity::class.java)
    }

    private fun mailPlanProposal(o: JsonObject): MailPlanProposalEntity {
        o.reqNum("id"); o.reqStr("messageKey")
        o.optNum("totalCents"); o.optInt("installmentsNo")
        o.optNum("installmentCents"); o.optStr("scheduleJson")
        o.optNum("candidateExpenseId"); o.reqStr("status")
        o.optStr("anchorEvidence"); o.reqNum("createdAt"); o.optNum("decidedAt")
        return gson.fromJson(o, MailPlanProposalEntity::class.java)
    }

    /** transition-inbox row - strict shape. */
    private fun notifReviewItem(o: JsonObject): NotifReviewItemEntity {
        o.reqNum("id"); o.reqNum("postTime"); o.reqNum("contentHash")
        o.optStr("sbnKey")
        o.optNum("amountCents"); o.optStr("currency"); o.optStr("merchant")
        o.optStr("rawText"); o.reqNum("overlapCount"); o.reqStr("status")
        o.optNum("expenseId"); o.reqNum("createdAt"); o.optNum("decidedAt")
        return gson.fromJson(o, NotifReviewItemEntity::class.java)
    }

    private fun checkNotifReviewSemantics(items: List<NotifReviewItemEntity>) {
        uniqueIds("notif review items", items.map { it.id })
        items.forEach { r ->
            checkIdBound("notif review item id", r.id)
            if (r.status !in setOf(
                    NotifReviewItemEntity.PENDING,
                    NotifReviewItemEntity.CONFIRMED_SAME,
                    NotifReviewItemEntity.CONFIRMED_DISTINCT
                )
            ) fail("notif review item ${r.id} has invalid status")
            if (r.status != NotifReviewItemEntity.PENDING &&
                r.expenseId == null
            ) {
                fail("notif review item ${r.id} confirmed without expense")
            }
            r.expenseId?.let { checkRefBound("notif review item expenseId", it) }
        }
    }

    /**
     * Mail-table invariants: UNIQUE(messageKey) on both tables, valid
     * status values, well-formed veto lists. Dangling expense
     * references are tolerated exactly like the recon ones - the
     * restore prunes them in place; malformed rows fail the file.
     */
    private fun checkMailSemantics(
        identities: List<MailIdentityEntity>,
        proposals: List<MailPlanProposalEntity>
    ) {
        uniqueIds("mail identities", identities.map { it.id })
        val keys = mutableSetOf<String>()
        identities.forEach { r ->
            checkIdBound("mail identity id", r.id)
            if (r.messageKey.isBlank() || !r.messageKey.startsWith("gmail:")) {
                fail("mail identity ${r.id} has invalid messageKey")
            }
            if (!keys.add(r.messageKey)) {
                fail("mail identities contain duplicate messageKey")
            }
            if (r.status !in setOf(
                    MailIdentityEntity.ATTACHED, MailIdentityEntity.VETOED
                )
            ) fail("mail identity ${r.id} has invalid status")
            if (r.status == MailIdentityEntity.ATTACHED && r.expenseId == null) {
                fail("mail identity ${r.id} ATTACHED without anchor")
            }
            val vetoes = runCatching {
                gson.fromJson(r.vetoedExpenseIds, Array<Long>::class.java).toList()
            }.getOrNull() ?: fail("mail identity ${r.id} has malformed vetoes")
            vetoes.forEach { checkRefBound("mail identity veto", it) }
            r.expenseId?.let { checkRefBound("mail identity expenseId", it) }
        }
        uniqueIds("mail plan proposals", proposals.map { it.id })
        val propKeys = mutableSetOf<String>()
        proposals.forEach { r ->
            checkIdBound("mail plan proposal id", r.id)
            if (r.messageKey.isBlank() || !r.messageKey.startsWith("gmail:")) {
                fail("mail plan proposal ${r.id} has invalid messageKey")
            }
            if (!propKeys.add(r.messageKey)) {
                fail("mail plan proposals contain duplicate messageKey")
            }
            if (r.status !in setOf(
                    MailPlanProposalEntity.PROPOSAL, MailPlanProposalEntity.CONFIRMED,
                    MailPlanProposalEntity.REJECTED, MailPlanProposalEntity.ANCHORED,
                    MailPlanProposalEntity.EXPIRED
                )
            ) fail("mail plan proposal ${r.id} has invalid status")
            if (r.status == MailPlanProposalEntity.ANCHORED &&
                (r.candidateExpenseId == null || r.anchorEvidence == null)
            ) {
                fail("mail plan proposal ${r.id} ANCHORED without anchor/evidence")
            }
        }
    }

    /**
     * Link/veto invariants: UNIQUE(transactionId) and UNIQUE(expenseId)
     * on links, UNIQUE(transactionId, expenseId) on vetoes. A dangling
     * expenseId is tolerated — a legitimately deleted expense leaves
     * its link behind and the restore drops it — but malformed ids
     * and duplicates fail the whole file.
     */
    private fun checkReconSemantics(
        links: List<ReconLinkEntity>,
        vetoes: List<ReconVetoEntity>
    ) {
        val txIds = mutableSetOf<String>()
        val expIds = mutableSetOf<Long>()
        links.forEach { l ->
            checkIdBound("recon link id", l.id)
            if (l.transactionId.isBlank()) fail("recon link has blank transactionId")
            checkRefBound("recon link ${l.id} expenseId", l.expenseId)
            if (l.linkKind.isBlank() || l.matchTier.isBlank()) {
                fail("recon link ${l.id} has blank kind/tier")
            }
            if (!txIds.add(l.transactionId)) {
                fail("recon links contain duplicate transactionId ${l.transactionId}")
            }
            if (!expIds.add(l.expenseId)) {
                fail("recon links contain duplicate expenseId ${l.expenseId}")
            }
        }
        val vetoPairs = mutableSetOf<Pair<String, Long>>()
        vetoes.forEach { v ->
            checkIdBound("recon veto id", v.id)
            if (v.transactionId.isBlank()) fail("recon veto has blank transactionId")
            checkRefBound("recon veto ${v.id} expenseId", v.expenseId)
            if (!vetoPairs.add(v.transactionId to v.expenseId)) {
                fail("recon vetoes contain duplicate pair")
            }
        }
    }

    /**
     * DEDUP-04a invariants: UNIQUE(absorbedExpenseId) on links,
     * UNIQUE(expenseIdA, expenseIdB) on pair vetoes (normalized
     * A < B), UNIQUE endpoint pair on aliases. A dangling
     * canonicalExpenseId is tolerated — the restore drops it — but
     * an absorbed expense still present in `expenses` is incoherent
     * (the union deleted it) and fails the whole file.
     */
    private fun checkDedupSemantics(
        links: List<DedupLinkEntity>,
        vetoes: List<DedupVetoEntity>,
        aliases: List<MerchantAliasEntity>,
        exps: List<ExpenseEntity>
    ) {
        val expIds = exps.map { it.id }.toSet()
        uniqueIds("dedup links", links.map { it.id })
        uniqueIds("dedup vetoes", vetoes.map { it.id })
        uniqueIds("merchant aliases", aliases.map { it.id })
        val absorbed = mutableSetOf<Long>()
        links.forEach { l ->
            checkRefBound("dedup link ${l.id} canonicalExpenseId", l.canonicalExpenseId)
            checkRefBound("dedup link ${l.id} absorbedExpenseId", l.absorbedExpenseId)
            if (l.canonicalExpenseId == l.absorbedExpenseId) {
                fail("dedup link ${l.id} absorbs its own canonical expense")
            }
            if (l.absorbedSnapshot.isBlank()) {
                fail("dedup link ${l.id} has blank absorbedSnapshot")
            }
            if (l.matchTier.isBlank()) {
                fail("dedup link ${l.id} has blank matchTier")
            }
            if (l.absorbedExpenseId in expIds) {
                fail(
                    "dedup link ${l.id} absorbed expense " +
                        "${l.absorbedExpenseId} is still present"
                )
            }
            l.absorbedEventRefs?.let { checkEventRefs(l.id, it) }
            if (!absorbed.add(l.absorbedExpenseId)) {
                fail("dedup links contain duplicate absorbedExpenseId")
            }
        }
        val pairs = mutableSetOf<Pair<Long, Long>>()
        vetoes.forEach { v ->
            checkRefBound("dedup veto ${v.id} expenseIdA", v.expenseIdA)
            checkRefBound("dedup veto ${v.id} expenseIdB", v.expenseIdB)
            if (v.expenseIdA >= v.expenseIdB) {
                fail("dedup veto ${v.id} is not normalized (A < B)")
            }
            if (!pairs.add(v.expenseIdA to v.expenseIdB)) {
                fail("dedup vetoes contain duplicate pair")
            }
        }
        val aliasPairs = mutableSetOf<List<String>>()
        aliases.forEach { a ->
            if (a.identityA.isBlank() || a.identityB.isBlank() ||
                a.pkgA.isBlank() || a.pkgB.isBlank()
            ) {
                fail("merchant alias ${a.id} has a blank endpoint")
            }
            if (a.identityA > a.identityB ||
                (a.identityA == a.identityB && a.pkgA > a.pkgB)
            ) {
                fail("merchant alias ${a.id} endpoints are not normalized")
            }
            if (a.identityA == a.identityB && a.pkgA == a.pkgB) {
                fail("merchant alias ${a.id} has identical endpoints")
            }
            if (!aliasPairs.add(
                    listOf(a.identityA, a.pkgA, a.identityB, a.pkgB)
                )
            ) {
                fail("merchant aliases contain duplicate endpoint pair")
            }
        }
    }

    /**
     * absorbedEventRefs carries event IDENTITIES — {pkg, sbnKey,
     * postTime} — never local row ids (meaningless across restores
     * and devices). Shape-checked here so a malformed file can never
     * smuggle references the engine would mis-resolve.
     */
    private fun checkEventRefs(linkId: Long, json: String) {
        val el = runCatching { JsonParser.parseString(json) }
            .getOrNull() ?: fail("dedup link $linkId has unparseable absorbedEventRefs")
        if (!el.isJsonArray) {
            fail("dedup link $linkId absorbedEventRefs is not an array")
        }
        el.asJsonArray.forEach { r ->
            if (!r.isJsonObject) fail("dedup link $linkId has non-object event ref")
            val o = r.asJsonObject
            // pkg: a real JSON string, never a coerced number/boolean.
            val pkgEl = o.get("pkg")?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isString
            } ?: fail("dedup link $linkId event ref lacks string pkg")
            if (pkgEl.asString.isBlank()) {
                fail("dedup link $linkId event ref has blank pkg")
            }
            // sbnKey: the key must be present — a string, or the
            // explicit JSON null (an absent key is ambiguous, never
            // equivalent to a recorded null-key delivery).
            val sbn = o.get("sbnKey")
                ?: fail("dedup link $linkId event ref lacks sbnKey")
            if (!sbn.isJsonNull &&
                !(sbn.isJsonPrimitive && sbn.asJsonPrimitive.isString)
            ) {
                fail("dedup link $linkId event ref sbnKey is not a string or null")
            }
            reqLongField(linkId, o, "postTime")
            reqLongField(linkId, o, "contentHash")
        }
    }

    /** An identity timestamp/hash must be an integral value that fits
     *  Long — decimals or out-of-range magnitudes are malformed, never
     *  truncatable (Gson's lazy parse would silently coerce them). */
    private fun reqLongField(linkId: Long, o: JsonObject, name: String) {
        val el = o.get(name)
            ?: fail("dedup link $linkId event ref lacks $name")
        if (!el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) {
            fail("dedup link $linkId event ref $name is not a number")
        }
        runCatching { el.asBigDecimal.longValueExact() }
            .getOrElse {
                fail("dedup link $linkId event ref $name is not a Long")
            }
    }

    private fun trip(o: JsonObject): TripEntity {
        o.reqNum("id"); o.reqStr("name"); o.reqNum("startDate"); o.reqNum("endDate")
        return gson.fromJson(o, TripEntity::class.java)
    }

    private fun installment(o: JsonObject): InstallmentEntity {
        o.reqNum("id"); o.reqNum("planId"); o.optInt("number"); o.optInt("total")
        o.reqNum("amountCents"); o.reqStr("currency"); o.reqNum("dueDate"); o.reqStr("status")
        o.optStr("merchant"); o.optNum("categoryId"); o.optNum("expenseId"); o.optNum("remindAfter")
        return gson.fromJson(o, InstallmentEntity::class.java)
    }

    // ---------- cross-entity semantics ----------

    private fun checkSemantics(
        cats: List<CategoryEntity>,
        rules: List<MerchantRuleEntity>,
        exps: List<ExpenseEntity>,
        trips: List<TripEntity>,
        insts: List<InstallmentEntity>,
        rates: List<FxRateEntity>,
        version: Int
    ) {
        val catIds = uniqueIds("categories", cats.map { it.id })
        val tripIds = uniqueIds("trips", trips.map { it.id })
        val expIds = uniqueIds("expenses", exps.map { it.id })
        uniqueIds("installments", insts.map { it.id })
        uniqueIds("rules", rules.map { it.id })

        rules.forEach { r ->
            if (r.categoryId !in catIds) fail("rule ${r.id} references missing category ${r.categoryId}")
        }

        exps.forEach { e ->
            e.categoryId?.let { if (it !in catIds) fail("expense ${e.id} references missing category $it") }
            e.tripId?.let { if (it !in tripIds) fail("expense ${e.id} references missing trip $it") }
            // REFUND/REIMBURSEMENT existen solo desde v4 — una copia
            // antigua que los contenga es incoherente, no compatible.
            val allowed = if (version >= 4) KNOWN_TYPES else LEGACY_TYPES
            if (e.type != null && e.type !in allowed) {
                fail("expense ${e.id} has unknown type '${e.type}'")
            }
            if (e.chargeState != null &&
                e.chargeState != ChargeState.PENDING &&
                e.chargeState != ChargeState.RELEASED
            ) {
                fail("expense ${e.id} has unknown chargeState '${e.chargeState}'")
            }
            e.installmentPlanId?.let { pid ->
                checkRefBound("expense ${e.id} installmentPlanId", pid)
                // Dangling plan id is tolerated: deleting the anchor
                // expense at runtime leaves this reference behind
                // (ExpenseRepository.deleteById does no cleanup).
                val no = e.installmentNo ?: fail("expense ${e.id} has planId but no installmentNo")
                val total = e.installmentTotal ?: fail("expense ${e.id} has planId but no installmentTotal")
                if (no < 1 || no > total) fail("expense ${e.id} has incoherent installment $no/$total")
                // When the anchor expense is present it must be the
                // genuine plan opener (self-referencing planId); an
                // unrelated expense that happens to reuse the id is
                // rejected, not silently linked.
                val anchor = exps.find { it.id == pid }
                if (anchor != null && anchor.installmentPlanId != anchor.id) {
                    fail("expense ${e.id} links to $pid, which is not a plan anchor")
                }
            }
        }

        val pendingKeys = mutableSetOf<Pair<Long, Int>>()
        insts.forEach { i ->
            if (i.status !in setOf(
                    InstallmentStatus.PENDING, InstallmentStatus.PAID, InstallmentStatus.CANCELLED
                )
            ) fail("installment ${i.id} has unknown status '${i.status}'")
            if (i.number < 1 || i.number > i.total) {
                fail("installment ${i.id} has incoherent number ${i.number}/${i.total}")
            }
            // planId: the anchor expense MUST exist for PENDING rows —
            // startup maintenance (dedupePending) deletes PENDING rows
            // with a dangling planId, so importing them would promise
            // data that silently disappears on next launch. PAID and
            // CANCELLED rows keep dangling planIds legitimately after
            // the anchor expense is deleted; they are preserved as-is.
            checkRefBound("installment ${i.id} planId", i.planId)
            checkRefBound("installment ${i.id} categoryId", i.categoryId)
            checkRefBound("installment ${i.id} expenseId", i.expenseId)
            val anchor = exps.find { it.id == i.planId }
            if (anchor == null) {
                if (i.status == InstallmentStatus.PENDING) {
                    fail("pending installment ${i.id} references missing plan ${i.planId}")
                }
            } else {
                // Genuine plan opener: the anchor expense always carries
                // installmentPlanId == its own id (InstallmentPlans.openPlan).
                if (anchor.installmentPlanId != anchor.id) {
                    fail("installment ${i.id} references expense ${i.planId} which is not a plan anchor")
                }
                // The row's declared plan size must equal the anchor's —
                // an anchor for "1/3" cannot own a "2/9" installment.
                val anchorTotal = anchor.installmentTotal
                    ?: fail("plan anchor ${anchor.id} lacks installmentTotal")
                if (i.total != anchorTotal) {
                    fail("installment ${i.id} total ${i.total} mismatches plan total $anchorTotal")
                }
                // resyncPendingFromPlans rewrites PENDING rows from the
                // anchor on startup — a divergent file would silently
                // lose financial data at the next launch, so it is
                // rejected here instead.
                if (i.status == InstallmentStatus.PENDING &&
                    (i.amountCents != anchor.amountCents || i.currency != anchor.currency ||
                        i.merchant != anchor.merchant || i.categoryId != anchor.categoryId)
                ) {
                    fail("pending installment ${i.id} diverges from its plan anchor")
                }
            }
            i.categoryId?.let {
                // Tolerated orphan path: category deletion clears
                // expenses/rules but never the installments table.
                if (it <= 0) fail("installment ${i.id} has invalid categoryId")
            }
            i.expenseId?.let { lid ->
                val linked = exps.find { it.id == lid }
                // Dangling linked expense is legitimate (expense deletion
                // does not clear it). When present it must be coherent.
                if (linked != null &&
                    (linked.installmentPlanId != i.planId || linked.installmentNo != i.number)
                ) {
                    fail("installment ${i.id} linked expense $lid is incoherent")
                }
            }
            // Duplicate (planId, number) among PENDING rows would be
            // silently deleted by the startup deduper — reject instead
            // of promising rows that will not survive an app restart.
            if (i.status == InstallmentStatus.PENDING && !pendingKeys.add(i.planId to i.number)) {
                fail("duplicate pending installment ${i.number} in plan ${i.planId}")
            }
        }

        // Tipos de cambio (v4): forma estricta — una fila corrupta o
        // una PK duplicada invalida el backup entero, nunca se "repara".
        val rateKeys = mutableSetOf<Triple<String, String, String>>()
        rates.forEach { r ->
            if (r.base != FxRateEntity.BASE) {
                fail("fx rate base '${r.base}' is not EUR")
            }
            if (r.quote !in FxRateEntity.QUOTES) {
                fail("fx rate quote '${r.quote}' is not supported")
            }
            if (!FxDates.isIsoDate(r.requestDate) ||
                !FxDates.isIsoDate(r.effectiveDate)
            ) {
                fail("fx rate dates must be ISO yyyy-MM-dd")
            }
            if (r.effectiveDate > r.requestDate) {
                fail("fx rate effectiveDate ${r.effectiveDate} after requestDate ${r.requestDate}")
            }
            if (r.rateMicros <= 0 || r.rateMicros > AmountConverter.MAX_RATE_MICROS) {
                fail("fx rate ${r.quote}@${r.requestDate} has implausible rateMicros")
            }
            if (r.source != FxRateEntity.SOURCE_ECB) {
                fail("fx rate source '${r.source}' is not allowed")
            }
            if (!rateKeys.add(Triple(r.requestDate, r.base, r.quote))) {
                fail("duplicate fx rate ${r.quote}@${r.requestDate}")
            }
        }
    }

    private fun uniqueIds(tableName: String, ids: List<Long>): Set<Long> {
        val set = mutableSetOf<Long>()
        ids.forEach {
            checkIdBound("$tableName id", it)
            if (!set.add(it)) fail("$tableName contains duplicate id $it")
        }
        return set
    }

    /**
     * AUTOINCREMENT tops out at Long.MAX_VALUE: ids or retained
     * references at the edge would make the next insert fail outright,
     * so anything >= MAX_ID is rejected rather than imported.
     */
    private val KNOWN_TYPES = setOf(
        ExpenseType.EXPENSE, ExpenseType.INCOME,
        ExpenseType.REFUND, ExpenseType.REIMBURSEMENT
    )

    private val LEGACY_TYPES = setOf(ExpenseType.EXPENSE, ExpenseType.INCOME)

    private const val MAX_ID = Long.MAX_VALUE - 1

    private fun checkIdBound(what: String, id: Long) {
        if (id <= 0) fail("$what is not positive ($id)")
        if (id > MAX_ID) fail("$what exceeds the AUTOINCREMENT range ($id)")
    }

    private fun checkRefBound(what: String, id: Long?) {
        if (id != null && id !in 1..MAX_ID) fail("$what out of range ($id)")
    }
}
