package com.spentia.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * DEDUP-04 (approved design): reversible manual union of two
 * captured movements (never CSV rows — CSV↔expense pairs stay in
 * `recon_links`). The canonical expense absorbs the absorbed one,
 * which is deleted in the same transaction; this row is the durable
 * record that lets the union be undone individually.
 *
 * Cardinality: at most ONE link per absorbed expense
 * (UNIQUE `absorbedExpenseId` — a deleted row can never be absorbed
 * twice), while a canonical expense may own several successive
 * unions (A←B, A←C); each link reverts only its own contributions.
 *
 * The snapshot fields persist everything undo needs: the complete
 * absorbed expense, which fields/seenSources this union introduced,
 * which capture_events were re-pointed to the canonical expense and
 * which recon_veto claims were re-assigned to it.
 */
@Entity(
    tableName = "dedup_links",
    indices = [Index(value = ["absorbedExpenseId"], unique = true),
        Index("canonicalExpenseId")]
)
data class DedupLinkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** The surviving expense of the union. */
    val canonicalExpenseId: Long,
    /** The expense absorbed and deleted by the union. */
    val absorbedExpenseId: Long,
    /** JSON snapshot of the complete absorbed ExpenseEntity —
     *  unmerge restores it with its original id. */
    val absorbedSnapshot: String,
    /** JSON: per enriched field {"prev","new"} — undo reverts a field
     *  only while it still holds the introduced value; a later union
     *  may inherit the contribution (see design §8.2b). */
    val fieldsAdded: String? = null,
    /** CSV list of source packages this union added to seenSources. */
    val sourcesAdded: String? = null,
    /** JSON list of captured-event IDENTITIES re-pointed
     *  absorbed→canonical; unmerge re-points them back to the
     *  restored expense. Each ref is the SAME identity PaymentCapture
     *  uses for replay — {pkg, sbnKey, postTime, contentHash} —
     *  never a row id: local capture_event ids are meaningless after
     *  a backup restore on this or another device (events are not
     *  exported) and reusing them could corrupt an unrelated local
     *  event. If no event, or MORE than one, matches a ref at
     *  unmerge time (pruned, fresh install, or ambiguous null-key
     *  events), the re-point is skipped — never fabricated. */
    val absorbedEventRefs: String? = null,
    /** JSON list of veto claims {txid, origExpenseId, createdAt,
     *  vetoId, mode, active} — the full provenance of recon_vetoes
     *  re-assigned absorbed→canonical (design §8.2a). */
    val reassignedVetoIds: String? = null,
    /** Evidence level that authorised the union ("MANUAL"). */
    val matchTier: String,
    val linkedAt: Long = System.currentTimeMillis()
)

/**
 * DEDUP-04: the user's durable "keep separate" decision for a pair
 * of captured movements — the notif↔notif counterpart of
 * `recon_vetoes` (which requires a CSV transactionId).
 * `expenseIdA < expenseIdB` always (normalized at write time) so the
 * symmetric pair has exactly one row. Revocation deletes the row.
 */
@Entity(
    tableName = "dedup_vetoes",
    indices = [Index(value = ["expenseIdA", "expenseIdB"], unique = true),
        Index("expenseIdB")]
)
data class DedupVetoEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** Normalized: always the smaller expense id of the pair. */
    val expenseIdA: Long,
    /** Normalized: always the larger expense id of the pair. */
    val expenseIdB: Long,
    val createdAt: Long = System.currentTimeMillis()
)

/**
 * DEDUP-04: a user-confirmed merchant correspondence as TWO complete
 * endpoints — (merchantIdentity, packageName) each — never isolated
 * tokens and never a global equivalence class.
 *
 * Acceptance (design §8.3): the matcher corroborates a pair ONLY
 * when one side equals E1 and the other E2 (original order), or
 * side↔endpoint fully inverted. Same merchants with swapped
 * packages, same names from other sources and any partial match are
 * rejected. Not transitive by construction. Revocation deletes the
 * row; unions already made are undone individually.
 */
@Entity(
    tableName = "merchant_aliases",
    indices = [Index(
        value = ["identityA", "pkgA", "identityB", "pkgB"],
        unique = true
    )]
)
data class MerchantAliasEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** Normalized merchant identity of endpoint A. */
    val identityA: String,
    /** Source package of endpoint A. */
    val pkgA: String,
    /** Normalized merchant identity of endpoint B. */
    val identityB: String,
    /** Source package of endpoint B. */
    val pkgB: String,
    /** Display labels captured with the alias (UI only). */
    val labelA: String? = null,
    val labelB: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

/**
 * DEDUP-04a: one persisted event reference inside
 * [DedupLinkEntity.absorbedEventRefs] — the same four-field
 * identity [PaymentCapture] records for replay detection.
 * [matches] is the exact comparison the unmerge engine (04b)
 * applies: every field must equal and, for `sbnKey=null` refs,
 * only events whose sbnKey is also NULL can match — an absent key
 * never bridges to a keyed notification.
 */
data class DedupEventRef(
    val pkg: String,
    val sbnKey: String?,
    val postTime: Long,
    val contentHash: Long
) {
    fun matches(e: CaptureEventEntity): Boolean =
        e.sourcePackage == pkg && e.sbnKey == sbnKey &&
            e.postTime == postTime && e.contentHash == contentHash
}

/** Parses [DedupLinkEntity.absorbedEventRefs] into typed refs.
 *  Malformed JSON yields an empty list — the validator already
 *  rejects malformed files at backup boundaries. */
fun DedupLinkEntity.eventRefs(): List<DedupEventRef> {
    val raw = absorbedEventRefs ?: return emptyList()
    return runCatching {
        val arr = com.google.gson.JsonParser.parseString(raw).asJsonArray
        arr.mapNotNull { el ->
            val o = el.asJsonObject
            DedupEventRef(
                pkg = o.get("pkg").asString,
                sbnKey = o.get("sbnKey")?.takeIf { it.isJsonPrimitive }
                    ?.asString,
                postTime = o.get("postTime").asLong,
                contentHash = o.get("contentHash").asLong
            )
        }
    }.getOrDefault(emptyList())
}

/**
 * DEDUP-04b: one veto claim inside [DedupLinkEntity.reassignedVetoIds]
 * (design §8.2a) — the provenance of a `recon_vetoes` row the union
 * re-assigned from the absorbed expense to the canonical one.
 *
 * - `REPOINTED`: no `(txid → canonical)` row existed — this union's
 *   row moved; `vetoId` tracks the physical row it owns.
 * - `MERGED`: a `(txid → canonical)` row already existed — this
 *   union's row was deleted; `vetoId` stays NULL and the surviving
 *   row serves every live claim of the pair.
 *
 * `active=false` means the user revoked the shared row — a revoked
 * claim is never resurrected on unmerge.
 */
data class DedupVetoClaim(
    val txid: String,
    val origExpenseId: Long,
    val createdAt: Long,
    val vetoId: Long?,
    val mode: String,
    val active: Boolean = true
) {
    companion object {
        const val REPOINTED = "REPOINTED"
        const val MERGED = "MERGED"
    }
}

/** Parses [DedupLinkEntity.reassignedVetoIds] into typed claims.
 *  Malformed JSON yields an empty list — an unmerge over such a row
 *  skips veto restoration without failing. */
fun DedupLinkEntity.vetoClaims(): List<DedupVetoClaim> {
    val raw = reassignedVetoIds ?: return emptyList()
    return runCatching {
        val arr = com.google.gson.JsonParser.parseString(raw).asJsonArray
        arr.mapNotNull { el ->
            val o = el.asJsonObject
            DedupVetoClaim(
                txid = o.get("txid").asString,
                origExpenseId = o.get("origExpenseId").asLong,
                createdAt = o.get("createdAt").asLong,
                vetoId = o.get("vetoId")?.takeIf { it.isJsonPrimitive }
                    ?.asLong,
                mode = o.get("mode").asString,
                active = o.get("active")?.takeIf { it.isJsonPrimitive }
                    ?.asBoolean ?: true
            )
        }
    }.getOrDefault(emptyList())
}
