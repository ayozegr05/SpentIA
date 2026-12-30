package com.spentia.app.core

import androidx.room.withTransaction
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ChargeState
import com.spentia.app.data.local.entity.DedupLinkEntity
import com.spentia.app.data.local.entity.DedupVetoEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.MerchantAliasEntity
import kotlin.math.abs

/**
 * DEDUP-04b: review surface for the manual-union engine —
 * suggestions, durable pair vetoes and merchant aliases.
 *
 * - **suggest(db)** — recomputed on demand (no persisted queue):
 *   candidate pairs passing EVERY gate of the capture matcher
 *   except merchant corroboration (same window, amount, currency,
 *   direction, roles bank↔Wallet — never bank↔bank — issuer match,
 *   unseen sources, no vetoes, no CSV identity). Nothing is merged
 *   automatically — the user always decides in 04c.
 * - **keepSeparate / revokeVeto** — the durable `dedup_vetoes`
 *   pair decision and its explicit revocation.
 * - **MerchantAliases** — explicit creation (only from a confirmed
 *   union, never learned) and revocation by row deletion.
 */
object DedupReview {

    /** One suggested pair: the canonical side the engine proposes
     *  (higher sourceRank, tie → older timestamp, tie → lower id)
     *  plus the absorbable one. `aliasBacked` = a confirmed alias
     *  already corroborates this pair — the union is still manual. */
    data class Suggestion(
        val canonicalId: Long,
        val absorbedId: Long,
        val canonicalMerchant: String?,
        val absorbedMerchant: String?,
        val amountCents: Long,
        val currency: String,
        val canonicalPackage: String,
        val absorbedPackage: String,
        val aliasBacked: Boolean
    )

    private const val DEDUP_WINDOW_MS = 24 * 60 * 60 * 1000L

    /**
     * Pairs that pass all matcher gates EXCEPT merchant corroboration
     * (lexically disjoint identities — corroborated pairs would have
     * merged automatically at capture). Alias-backed pairs are
     * included and flagged: a confirmed alias lets the user merge
     * them, but nothing merges on its own.
     */
    suspend fun suggest(db: SpentIADatabase): List<Suggestion> =
        db.withTransaction {
            val vetoes = db.dedupDao().allVetoes()
                .map { it.expenseIdA to it.expenseIdB }.toSet()
            val aliases = db.dedupDao().allAliases()
            // Gastos absorbables/canónicos puros de dedup — las filas
            // CSV (externalId / traderepublic-csv) viven en el canal
            // recon y nunca se sugieren aquí.
            val cand = db.expenseDao().getAll().filter {
                it.externalId == null &&
                    it.sourcePackage != TrCsvImport.SOURCE_PACKAGE &&
                    it.chargeState != ChargeState.RELEASED
            }
            val out = mutableListOf<Suggestion>()
            for (i in cand.indices) for (j in i + 1 until cand.size) {
                val a = cand[i]
                val b = cand[j]
                if (a.amountCents != b.amountCents ||
                    a.currency != b.currency
                ) continue
                if (abs(a.timestamp - b.timestamp) > DEDUP_WINDOW_MS) continue
                if (PaymentCapture.directionOf(a) !=
                    PaymentCapture.directionOf(b)
                ) continue
                val ra = PaymentCapture.roleOf(a.sourcePackage)
                val rb = PaymentCapture.roleOf(b.sourcePackage)
                // Solo banco↔Wallet — nunca banco↔banco ni mismo rol.
                if (!PaymentCapture.mergeEligible(ra, rb)) continue
                // Un banco no empareja con un movimiento que ya
                // representa a OTRO banco.
                if (ra == PaymentCapture.Role.BANK &&
                    PaymentCapture.seenSourcesOf(b).any {
                        PaymentCapture.roleOf(it) == PaymentCapture.Role.BANK &&
                            it != a.sourcePackage
                    }
                ) continue
                if (rb == PaymentCapture.Role.BANK &&
                    PaymentCapture.seenSourcesOf(a).any {
                        PaymentCapture.roleOf(it) == PaymentCapture.Role.BANK &&
                            it != b.sourcePackage
                    }
                ) continue
                if (a.sourcePackage in PaymentCapture.seenSourcesOf(b) ||
                    b.sourcePackage in PaymentCapture.seenSourcesOf(a)
                ) continue
                // Veto durable por pareja.
                val pair = minOf(a.id, b.id) to maxOf(a.id, b.id)
                if (pair in vetoes) continue
                // Emisor acreditado coincidente — un conflicto excluye.
                if (!issuerMatched(a, b)) continue
                // Solo parejas que FALLAN la puerta de comercio — las
                // corroboradas léxicamente ya se habrían fusionado.
                if (PaymentCapture.merchantCorroboratedPair(a, b)) continue
                val aliasBacked = PaymentCapture.aliasCorroborated(
                    aliases, a.sourcePackage, a.merchant, b
                ) || PaymentCapture.aliasCorroborated(
                    aliases, b.sourcePackage, b.merchant, a
                )
                val (c, d) = pickCanonical(a, b)
                // La propuesta debe ser absorbible — si el absorbido
                // propuesto no es puro, se invierte el sentido.
                if (!absorbable(db, d) && absorbable(db, c)) {
                    out += suggestion(d, c, a, b, aliasBacked)
                } else if (absorbable(db, d)) {
                    out += suggestion(c, d, a, b, aliasBacked)
                }
            }
            out
        }

    private fun suggestion(
        c: ExpenseEntity, d: ExpenseEntity,
        a: ExpenseEntity, b: ExpenseEntity,
        aliasBacked: Boolean
    ) = Suggestion(
        canonicalId = c.id, absorbedId = d.id,
        canonicalMerchant = c.merchant, absorbedMerchant = d.merchant,
        amountCents = a.amountCents, currency = a.currency,
        canonicalPackage = c.sourcePackage, absorbedPackage = d.sourcePackage,
        aliasBacked = aliasBacked
    )

    /** Emisor acreditado coincidente entre dos gastos persistidos —
     *  la misma evidencia del matcher (texto, paquete) más la
     *  acreditación persistida `issuerEvidence` como respaldo. */
    private fun issuerMatched(a: ExpenseEntity, b: ExpenseEntity): Boolean {
        fun issuer(e: ExpenseEntity) = PaymentCapture.issuerOf(e.rawText)
            ?: PaymentCapture.issuerOfPackage(e.sourcePackage)
            ?: e.issuerEvidence
        val ia = issuer(a)
        val ib = issuer(b)
        return ia != null && ia == ib
    }

    /** Canónico propuesto: mejor fuente (banco > Wallet), desempate
     *  por timestamp más antiguo y por id (§3.2). */
    private fun pickCanonical(
        a: ExpenseEntity, b: ExpenseEntity
    ): Pair<ExpenseEntity, ExpenseEntity> {
        val rankA = PaymentCapture.sourceRank(a.sourcePackage)
        val rankB = PaymentCapture.sourceRank(b.sourcePackage)
        return when {
            rankA != rankB -> if (rankA > rankB) a to b else b to a
            a.timestamp != b.timestamp ->
                if (a.timestamp < b.timestamp) a to b else b to a
            else -> if (a.id < b.id) a to b else b to a
        }
    }

    /** Guardas de absorción previstas por [DedupMerge.merge] — una
     *  sugerencia solo propone un sentido realizable. */
    private suspend fun absorbable(db: SpentIADatabase, e: ExpenseEntity): Boolean =
        e.externalId == null &&
            db.reconDao().linkForExpense(e.id) == null &&
            db.dedupDao().linksForCanonical(e.id).isEmpty()

    /**
     * «Son gastos distintos»: veto durable por pareja normalizado
     * (A < B). Idempotente — una pareja ya vetada devuelve su veto.
     * Devuelve el id del veto o null si algún extremo no existe.
     */
    suspend fun keepSeparate(
        db: SpentIADatabase,
        expenseIdA: Long,
        expenseIdB: Long
    ): Long? = db.withTransaction {
        if (db.expenseDao().getById(expenseIdA) == null ||
            db.expenseDao().getById(expenseIdB) == null ||
            expenseIdA == expenseIdB
        ) return@withTransaction null
        db.dedupDao().vetoForPair(expenseIdA, expenseIdB)?.id
            ?: db.dedupDao().insertVeto(
                DedupVetoEntity(
                    expenseIdA = minOf(expenseIdA, expenseIdB),
                    expenseIdB = maxOf(expenseIdA, expenseIdB)
                )
            )
    }

    /** Revocación explícita: la pareja vuelve a ser sugerible. */
    suspend fun revokeVeto(db: SpentIADatabase, vetoId: Long) {
        db.withTransaction { db.dedupDao().deleteVetoById(vetoId) }
    }

    // ---------- listados para la UI (04c) ----------

    suspend fun links(db: SpentIADatabase): List<DedupLinkEntity> =
        db.dedupDao().allLinks()

    suspend fun vetoes(db: SpentIADatabase): List<DedupVetoEntity> =
        db.dedupDao().allVetoes()
}

/**
 * DEDUP-04b: alias comerciales confirmados por el usuario — dos
 * extremos completos (merchantIdentity, packageName) por alias,
 * nunca transitivos, nunca auto-aprendidos. Revocar borra la fila:
 * futuras evaluaciones exigen corroboración léxica de nuevo y las
 * uniones ya hechas se deshacen individualmente (decisión 4).
 */
object MerchantAliases {

    suspend fun list(db: SpentIADatabase): List<MerchantAliasEntity> =
        db.dedupDao().allAliases()

    /**
     * Creación explícita de un alias por extremos completos.
     * Normalizado e idempotente — la misma pareja devuelve su fila.
     * Devuelve el id del alias, o null si algún extremo no puede
     * formar identidad (comercio ausente o en blanco).
     */
    suspend fun add(
        db: SpentIADatabase,
        identityA: String, pkgA: String,
        identityB: String, pkgB: String,
        labelA: String? = null, labelB: String? = null
    ): Long? = db.withTransaction {
        val e = MerchantAliasEntity(
            identityA = identityA, pkgA = pkgA,
            identityB = identityB, pkgB = pkgB,
            labelA = labelA, labelB = labelB
        ).normalized()
        if (e.identityA.isBlank() || e.identityB.isBlank() ||
            e.pkgA.isBlank() || e.pkgB.isBlank() ||
            (e.identityA == e.identityB && e.pkgA == e.pkgB)
        ) return@withTransaction null
        db.dedupDao().aliasForEndpoints(e.identityA, e.pkgA, e.identityB, e.pkgB)?.id
            ?: db.dedupDao().insertAliasRaw(e)
    }

    /** Revocación: borrado de fila — no toca uniones pasadas. */
    suspend fun revoke(db: SpentIADatabase, aliasId: Long) {
        db.withTransaction { db.dedupDao().deleteAliasById(aliasId) }
    }
}

private fun MerchantAliasEntity.normalized() =
    if (identityA < identityB || (identityA == identityB && pkgA <= pkgB))
        this
    else copy(
        identityA = identityB, pkgA = pkgB,
        identityB = identityA, pkgB = pkgA,
        labelA = labelB, labelB = labelA
    )
