package com.spentia.app.core

import androidx.room.Room
import com.google.gson.Gson
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CaptureEventEntity
import com.spentia.app.data.local.entity.CaptureOutcome
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ChargeState
import com.spentia.app.data.local.entity.DedupVetoClaim
import com.spentia.app.data.local.entity.DedupVetoEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.eventRefs
import com.spentia.app.data.local.entity.MerchantAliasEntity
import com.spentia.app.data.local.entity.ReconLinkEntity
import com.spentia.app.data.local.entity.ReconVetoEntity
import com.spentia.app.data.local.entity.vetoClaims
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.data.repository.ExpenseRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * DEDUP-04b regression suite: the reversible manual-union engine,
 * veto claims (§8.2a), successive-union attribution (§8.2b),
 * canonical deletion (§8.2c), merchant aliases (§8.3) and review
 * suggestions. Fully synthetic fixtures on in-memory Room.
 */
@RunWith(RobolectricTestRunner::class)
class Dedup04bEngineTest {

    private lateinit var db: SpentIADatabase
    private val gson = Gson()

    private val trPkg = "de.traderepublic.app"
    private val walletPkg = PaymentCapture.WALLET_PKG
    private val t0 = 1_700_000_000_000L

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    // ---------- fixtures ----------

    private fun trExpense(
        merchant: String = "SUPERDINO",
        cents: Long = 1499,
        ts: Long = t0,
        cat: Long? = null
    ) = ExpenseEntity(
        amountCents = cents, currency = "EUR", merchant = merchant,
        categoryId = cat, sourcePackage = trPkg,
        rawText = "Gastaste ${cents / 100.0} € en $merchant.",
        timestamp = ts, type = ExpenseType.EXPENSE, seenSources = trPkg
    )

    private fun walletExpense(
        merchant: String = "HD GUIMAR II",
        cents: Long = 1499,
        ts: Long = t0 + 120_000,
        cat: Long? = null
    ) = ExpenseEntity(
        amountCents = cents, currency = "EUR", merchant = merchant,
        categoryId = cat, sourcePackage = walletPkg,
        rawText = "$merchant ${cents / 100.0} € con Trade Republic Visa Card",
        timestamp = ts, type = ExpenseType.EXPENSE,
        seenSources = walletPkg, issuerEvidence = "traderepublic"
    )

    private fun eventFor(
        expenseId: Long, pkg: String, key: String? = "k",
        postTime: Long = t0, hash: Long = 42L
    ) = CaptureEventEntity(
        sourcePackage = pkg, sbnKey = key, postTime = postTime,
        contentHash = hash, outcome = CaptureOutcome.INSERTED,
        expenseId = expenseId
    )

    private suspend fun mergedPair(
        confirmAlias: Boolean = false
    ): Triple<Long, Long, DedupMerge.Result> {
        val a = db.expenseDao().insert(trExpense())
        val b = db.expenseDao().insert(walletExpense())
        return Triple(a, b, DedupMerge.merge(db, a, b, confirmAlias))
    }

    private fun linkFor(absorbedId: Long) = runBlocking {
        db.dedupDao().linkForAbsorbed(absorbedId)!!
    }

    // ---------- SUPERDINO case + basic merge/unmerge ----------

    @Test
    fun `suggest finds the SUPERDINO pair and merge is fully manual`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())

            val suggestions = DedupReview.suggest(db)
            assertEquals(1, suggestions.size)
            val s = suggestions.single()
            // Canonical = mejor fuente (banco > Wallet).
            assertEquals(a, s.canonicalId)
            assertEquals(b, s.absorbedId)

            val r = DedupMerge.merge(db, a, b)
            assertTrue(r is DedupMerge.Result.Merged)
            val canon = db.expenseDao().getById(a)!!
            assertNull(db.expenseDao().getById(b))
            assertTrue(
                PaymentCapture.seenSourcesOf(canon).containsAll(
                    listOf(trPkg, walletPkg)
                )
            )
            assertEquals(trPkg, canon.sourcePackage) // mejor fuente
            val link = linkFor(b)
            assertEquals("MANUAL", link.matchTier)
            val snap = gson.fromJson(link.absorbedSnapshot, ExpenseEntity::class.java)
            assertEquals("HD GUIMAR II", snap.merchant)
            assertEquals(walletPkg, link.sourcesAdded)

            // Nada vuelve a sugerirse tras la unión.
            assertTrue(DedupReview.suggest(db).isEmpty())
        }

    @Test
    fun `unmerge restores absorbed with original id and writes veto`() =
        runBlocking {
            val (a, b, r) = mergedPair()
            assertTrue(r is DedupMerge.Result.Merged)
            val link = linkFor(b)
            val u = DedupMerge.unmerge(db, link.id)
            assertTrue(u is DedupMerge.Result.Unmerged)
            val restored = db.expenseDao().getById(b)!!
            assertEquals("HD GUIMAR II", restored.merchant)
            assertEquals(walletPkg, restored.sourcePackage)
            assertEquals(
                setOf(trPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(a)!!)
            )
            // Veto durable por pareja.
            assertNotNull(db.dedupDao().vetoForPair(a, b))
            // Un segundo intento de unión lo rechaza el veto.
            assertTrue(
                DedupMerge.merge(db, a, b) is DedupMerge.Result.Conflicted
            )
        }

    // ---------- merge guards (§8.1) ----------

    @Test
    fun `absorbed csv identity recon link and union-canonical are blocked`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val csv = db.expenseDao().insert(
                walletExpense().copy(externalId = "tx-1")
            )
            assertTrue(
                DedupMerge.merge(db, a, csv) is DedupMerge.Result.Conflicted
            )

            val linked = db.expenseDao().insert(walletExpense())
            db.reconDao().insertLink(
                ReconLinkEntity(
                    transactionId = "tx-2", expenseId = linked,
                    linkKind = "import", matchTier = "STRONG"
                )
            )
            assertTrue(
                DedupMerge.merge(db, a, linked) is DedupMerge.Result.Conflicted
            )

            // Canónico de una unión viva no puede ser absorbido.
            val b = db.expenseDao().insert(walletExpense())
            DedupMerge.merge(db, a, b)
            val other = db.expenseDao().insert(walletExpense(ts = t0 + 240_000))
            assertTrue(
                DedupMerge.merge(db, other, a) is DedupMerge.Result.Conflicted
            )
        }

    @Test
    fun `canonical with own recon link may absorb and keeps it`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            db.reconDao().insertLink(
                ReconLinkEntity(
                    transactionId = "tx-1", expenseId = a,
                    linkKind = "import", matchTier = "STRONG"
                )
            )
            val b = db.expenseDao().insert(walletExpense())
            assertTrue(DedupMerge.merge(db, a, b) is DedupMerge.Result.Merged)
            assertNotNull(db.reconDao().linkForExpense(a))
            val link = linkFor(b)
            DedupMerge.unmerge(db, link.id)
            // La unión deshecha no toca el link CSV del canónico.
            assertNotNull(db.reconDao().linkForExpense(a))
        }

    @Test
    fun `existing pair veto rejects merge`() = runBlocking {
        val a = db.expenseDao().insert(trExpense())
        val b = db.expenseDao().insert(walletExpense())
        DedupReview.keepSeparate(db, a, b)
        assertTrue(
            DedupMerge.merge(db, a, b) is DedupMerge.Result.Conflicted
        )
        // Tras revocar, la pareja vuelve a ser evaluable.
        val veto = db.dedupDao().vetoForPair(a, b)!!
        DedupReview.revokeVeto(db, veto.id)
        assertTrue(DedupMerge.merge(db, a, b) is DedupMerge.Result.Merged)
    }

    // ---------- fields: shared contribution (§8.2b) ----------

    @Test
    fun `shared field contribution transfers to living union`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense(cat = 5))
            val c = db.expenseDao().insert(walletExpense(cat = 5, ts = t0 + 300_000))
            assertTrue(DedupMerge.merge(db, a, b) is DedupMerge.Result.Merged)
            assertTrue(DedupMerge.merge(db, a, c, allowSuccessive = true) is DedupMerge.Result.Merged)
            assertEquals(5L, db.expenseDao().getById(a)!!.categoryId)

            // Deshacer B: la contribución pasa a la unión viva de C.
            DedupMerge.unmerge(db, linkFor(b).id)
            assertEquals(5L, db.expenseDao().getById(a)!!.categoryId)
            val linkC = db.dedupDao().linksForCanonical(a).single()
            assertTrue(
                PaymentCapture.parseFieldsAdded(Gson(), linkC.fieldsAdded)
                    .containsKey("categoryId")
            )
            // Deshacer C revierte el campo al vacío original.
            DedupMerge.unmerge(db, linkC.id)
            assertNull(db.expenseDao().getById(a)!!.categoryId)
        }

    @Test
    fun `shared field with different value passes to living union`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense(cat = 5))
            val c = db.expenseDao().insert(walletExpense(cat = 7, ts = t0 + 300_000))
            DedupMerge.merge(db, a, b)
            DedupMerge.merge(db, a, c, allowSuccessive = true)
            DedupMerge.unmerge(db, linkFor(b).id)
            // C aportaba otro valor distinto — el campo pasa a él.
            assertEquals(7L, db.expenseDao().getById(a)!!.categoryId)
            DedupMerge.unmerge(db, linkFor(c).id)
            assertNull(db.expenseDao().getById(a)!!.categoryId)
        }

    @Test
    fun `manual edit wins over union reversal`() = runBlocking {
        val a = db.expenseDao().insert(trExpense())
        val b = db.expenseDao().insert(walletExpense(cat = 5))
        DedupMerge.merge(db, a, b)
        db.expenseDao().update(
            db.expenseDao().getById(a)!!.copy(categoryId = 9)
        )
        val u = DedupMerge.unmerge(db, linkFor(b).id)
        assertTrue(u is DedupMerge.Result.Unmerged)
        assertTrue((u as DedupMerge.Result.Unmerged).conflicts.contains("categoryId"))
        assertEquals(9L, db.expenseDao().getById(a)!!.categoryId)
    }

    @Test
    fun `prev rewrite chains reversals to the same origin`() =
        runBlocking {
            // Cadena construida a mano sobre enlaces reales: A.merchant
            // pasó "x0"→"B-M" (unión B) y luego "B-M"→"C-M" (unión C).
            val a = db.expenseDao().insert(
                trExpense().copy(merchant = "C-M")
            )
            fun snap(id: Long, merchant: String) = gson.toJson(
                trExpense(merchant = merchant, ts = t0 + 1).copy(id = id)
            )
            val bId = 50L
            val cId = 51L
            db.dedupDao().insertLink(
                com.spentia.app.data.local.entity.DedupLinkEntity(
                    canonicalExpenseId = a, absorbedExpenseId = bId,
                    absorbedSnapshot = snap(bId, "B-M"), matchTier = "MANUAL",
                    fieldsAdded =
                        "{\"merchant\":{\"first\":null,\"second\":\"B-M\"}}",
                    linkedAt = 1
                )
            )
            db.dedupDao().insertLink(
                com.spentia.app.data.local.entity.DedupLinkEntity(
                    canonicalExpenseId = a, absorbedExpenseId = cId,
                    absorbedSnapshot = snap(cId, "C-M"), matchTier = "MANUAL",
                    fieldsAdded =
                        "{\"merchant\":{\"first\":\"B-M\",\"second\":\"C-M\"}}",
                    linkedAt = 2
                )
            )
            // Deshacer B primero: conflicto + previo de C rescrito.
            val linkB = db.dedupDao().linkForAbsorbed(bId)!!
            val u = DedupMerge.unmerge(db, linkB.id)
            assertTrue(
                (u as DedupMerge.Result.Unmerged).conflicts.contains("merchant")
            )
            assertEquals("C-M", db.expenseDao().getById(a)!!.merchant)
            val linkC = db.dedupDao().linksForCanonical(a).single()
            assertNull(
                PaymentCapture.parseFieldsAdded(Gson(), linkC.fieldsAdded)
                    .getValue("merchant").first
            )
            // Deshacer C devuelve el campo al origen x0 (no a "B-M").
            DedupMerge.unmerge(db, linkC.id)
            assertNull(db.expenseDao().getById(a)!!.merchant)
        }

    @Test
    fun `shared source survives while a sibling union lives`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            val c = db.expenseDao().insert(walletExpense(ts = t0 + 300_000))
            DedupMerge.merge(db, a, b)
            DedupMerge.merge(db, a, c, allowSuccessive = true)
            DedupMerge.unmerge(db, linkFor(b).id)
            // wallet sigue siendo procedencia viva de la unión de C.
            assertTrue(
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(a)!!)
                    .contains(walletPkg)
            )
        }

    // ---------- capture_events (replay identity) ----------

    @Test
    fun `events repoint on merge and return by full identity`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            val e1 = db.captureEventDao().insert(eventFor(b, walletPkg, "k1", t0 + 1, 111))
            val e2 = db.captureEventDao().insert(eventFor(b, walletPkg, "k2", t0 + 2, 222))
            db.captureEventDao().insert(eventFor(a, trPkg, "k3", t0 + 3, 333))

            DedupMerge.merge(db, a, b)
            assertEquals(
                2,
                db.captureEventDao().eventsForExpense(a)
                    .count { it.id == e1 || it.id == e2 }
            )
            val link = linkFor(b)
            assertEquals(2, link.eventRefs().size)

            DedupMerge.unmerge(db, link.id)
            assertEquals(2, db.captureEventDao().eventsForExpense(b).size)
            assertEquals(1, db.captureEventDao().eventsForExpense(a).size)
        }

    @Test
    fun `ambiguous or missing event refs are never repointed`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            db.captureEventDao().insert(eventFor(b, walletPkg, "k1", t0 + 1, 111))
            DedupMerge.merge(db, a, b)
            // Segundo evento con identidad idéntica → ambiguo.
            db.captureEventDao().insert(eventFor(a, walletPkg, "k1", t0 + 1, 111))
            val link = linkFor(b)
            DedupMerge.unmerge(db, link.id)
            // Ambiguo: no se reasigna — sigue en el canónico.
            assertEquals(2, db.captureEventDao().eventsForExpense(a).size)
            assertTrue(db.captureEventDao().eventsForExpense(b).isEmpty())
        }

    // ---------- veto claims (§8.2a) ----------

    @Test
    fun `absorbed veto is repointed on merge and restored on unmerge`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            val v = db.reconDao().insertVeto(
                ReconVetoEntity(transactionId = "tx-1", expenseId = b)
            )
            DedupMerge.merge(db, a, b)
            // El veto ahora bloquea (tx-1 → A).
            assertNotNull(db.reconDao().vetoForPair("tx-1", a))
            assertNull(db.reconDao().vetoForPair("tx-1", b))
            val claim = linkFor(b).vetoClaims().single()
            assertEquals(DedupVetoClaim.REPOINTED, claim.mode)
            assertEquals(v, claim.vetoId)

            DedupMerge.unmerge(db, linkFor(b).id)
            assertNotNull(db.reconDao().vetoForPair("tx-1", b))
            assertNull(db.reconDao().vetoForPair("tx-1", a))
        }

    @Test
    fun `shared veto claims transfer ownership then both restore`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            val c = db.expenseDao().insert(walletExpense(ts = t0 + 300_000))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = b))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = c))

            DedupMerge.merge(db, a, b)
            DedupMerge.merge(db, a, c, allowSuccessive = true)
            // Una sola fila efectiva (X→A); reclamaciones B:REPOINTED, C:MERGED.
            assertNotNull(db.reconDao().vetoForPair("tx-x", a))
            assertNull(db.reconDao().vetoForPair("tx-x", b))
            assertNull(db.reconDao().vetoForPair("tx-x", c))
            assertEquals(DedupVetoClaim.MERGED, linkFor(c).vetoClaims().single().mode)

            // Deshacer B primero: (X→A) permanece sirviendo a C y B
            // recupera su propia fila.
            DedupMerge.unmerge(db, linkFor(b).id)
            assertNotNull(db.reconDao().vetoForPair("tx-x", a))
            assertNotNull(db.reconDao().vetoForPair("tx-x", b))
            assertEquals(
                DedupVetoClaim.REPOINTED,
                linkFor(c).vetoClaims().single().mode
            )
            // Deshacer C: el veto repuntado vuelve a C.
            DedupMerge.unmerge(db, linkFor(c).id)
            assertNotNull(db.reconDao().vetoForPair("tx-x", b))
            assertNotNull(db.reconDao().vetoForPair("tx-x", c))
            assertNull(db.reconDao().vetoForPair("tx-x", a))
        }

    @Test
    fun `shared claims converge under the inverse undo order`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            val c = db.expenseDao().insert(walletExpense(ts = t0 + 300_000))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = b))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = c))
            DedupMerge.merge(db, a, b)
            DedupMerge.merge(db, a, c, allowSuccessive = true)

            // Orden inverso: C primero (MERGED recrea), luego B.
            DedupMerge.unmerge(db, linkFor(c).id)
            assertNotNull(db.reconDao().vetoForPair("tx-x", a))
            assertNotNull(db.reconDao().vetoForPair("tx-x", c))
            DedupMerge.unmerge(db, linkFor(b).id)
            assertNotNull(db.reconDao().vetoForPair("tx-x", b))
            assertNotNull(db.reconDao().vetoForPair("tx-x", c))
            assertNull(db.reconDao().vetoForPair("tx-x", a))
        }

    @Test
    fun `user revocation deactivates claims permanently`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            val c = db.expenseDao().insert(walletExpense(ts = t0 + 300_000))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = b))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = c))
            DedupMerge.merge(db, a, b)
            DedupMerge.merge(db, a, c, allowSuccessive = true)

            val vetoRow = db.reconDao().vetoForPair("tx-x", a)!!
            ReconUndo.revokeVeto(db, vetoRow.id)
            // Fila borrada y TODAS las reclamaciones vivas inactivas.
            assertNull(db.reconDao().vetoForPair("tx-x", a))
            assertTrue(linkFor(b).vetoClaims().none { it.active })
            assertTrue(linkFor(c).vetoClaims().none { it.active })

            DedupMerge.unmerge(db, linkFor(b).id)
            DedupMerge.unmerge(db, linkFor(c).id)
            // Ninguna reclamación revocada resucita.
            assertNull(db.reconDao().vetoForPair("tx-x", a))
            assertNull(db.reconDao().vetoForPair("tx-x", b))
            assertNull(db.reconDao().vetoForPair("tx-x", c))
        }

    @Test
    fun `veto created by the user after the union is untouchable`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = b))
            DedupMerge.merge(db, a, b)
            // Veto independiente del usuario sobre OTRO txid.
            val mine = db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-y", expenseId = a))
            DedupMerge.unmerge(db, linkFor(b).id)
            assertEquals(mine, db.reconDao().vetoForPair("tx-y", a)!!.id)
            assertNotNull(db.reconDao().vetoForPair("tx-x", b))
        }

    // ---------- canonical delete (§8.2c) ----------

    @Test
    fun `deleting a canonical restores every absorbed in one tx`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            val c = db.expenseDao().insert(walletExpense(ts = t0 + 300_000))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = b))
            DedupMerge.merge(db, a, b)
            DedupMerge.merge(db, a, c, allowSuccessive = true)

            ExpenseRepository(db.expenseDao(), db).deleteById(a)
            assertNull(db.expenseDao().getById(a))
            assertNotNull(db.expenseDao().getById(b))
            assertNotNull(db.expenseDao().getById(c))
            assertTrue(db.dedupDao().allLinks().isEmpty())
            // Sin vetos nuevos — un borrado no es «mantener separados».
            assertTrue(db.dedupDao().allVetoes().isEmpty())
            // El veto compartido volvió a su absorbido.
            assertNotNull(db.reconDao().vetoForPair("tx-x", b))
        }

    @Test
    fun `delete aborts entirely when an absorbed id is occupied`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            DedupMerge.merge(db, a, b)
            // Un gasto ocupa el id que el undo debe restaurar.
            val squatter = db.expenseDao().insert(
                trExpense(merchant = "OTRO").copy(id = b)
            )
            val repo = ExpenseRepository(db.expenseDao(), db)
            var threw = false
            try {
                repo.deleteById(a)
            } catch (e: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
            // Rollback total: canónico, link y ocupante intactos.
            assertNotNull(db.expenseDao().getById(a))
            assertNotNull(db.dedupDao().linkForAbsorbed(b))
            assertNotNull(db.expenseDao().getById(squatter))
        }

    @Test
    fun `unmerge fails cleanly when the absorbed id is occupied`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            DedupMerge.merge(db, a, b)
            db.expenseDao().insert(trExpense(merchant = "OTRO").copy(id = b))
            val link = linkFor(b)
            val u = DedupMerge.unmerge(db, link.id)
            assertTrue(u is DedupMerge.Result.Failed)
            assertNotNull(db.dedupDao().linkForAbsorbed(b))
            assertEquals(
                setOf(trPkg, walletPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(a)!!)
            )
        }

    // ---------- backup/restore then undo (E9) ----------

    @Test
    fun `backup v7 restore then unmerge works on the fresh database`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = b))
            DedupMerge.merge(db, a, b)
            val json = (BackupManager.export(db) as
                BackupManager.ExportResult.Success).json

            val db2 = Room.inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                SpentIADatabase::class.java
            ).allowMainThreadQueries().build()
            try {
                val r = BackupManager.restore(db2, json)
                assertTrue("restore: $r", r is BackupManager.RestoreResult.Success)
                val link = db2.dedupDao().linkForAbsorbed(b)!!
                val u = DedupMerge.unmerge(db2, link.id)
                assertTrue(u is DedupMerge.Result.Unmerged)
                assertNotNull(db2.expenseDao().getById(b))
                assertNotNull(db2.reconDao().vetoForPair("tx-x", b))
                assertNotNull(db2.dedupDao().vetoForPair(a, b))
            } finally {
                db2.close()
            }
        }

    // ---------- aliases (§8.3) ----------

    @Test
    fun `alias accepts original pair and full inversion only`() =
        runBlocking {
            val alias = MerchantAliasEntity(
                identityA = "hd guimar ii", pkgA = walletPkg,
                identityB = "superdino", pkgB = trPkg
            )
            val aliases = listOf(alias)
            val trExp = trExpense()
            val wExp = walletExpense()
            // Pareja original: SUPERDINO en TR vs HD GUIMAR II en Wallet.
            assertTrue(
                PaymentCapture.aliasCorroborated(
                    aliases, trPkg, "SUPERDINO", wExp
                )
            )
            // Inversión completa: HD GUIMAR II en Wallet vs SUPERDINO en TR.
            assertTrue(
                PaymentCapture.aliasCorroborated(
                    aliases, walletPkg, "HD GUIMAR II", trExp
                )
            )
            // Paquetes intercambiados: rechazado.
            val wSuperdino = walletExpense(merchant = "SUPERDINO")
            val trGuimar = trExpense(merchant = "HD GUIMAR II")
            assertTrue(
                !PaymentCapture.aliasCorroborated(
                    aliases, walletPkg, "SUPERDINO", trGuimar
                )
            )
            assertTrue(
                !PaymentCapture.aliasCorroborated(
                    aliases, trPkg, "HD GUIMAR II", wSuperdino
                )
            )
            // Mismo comercio desde otra fuente: rechazado.
            val otherPkg = walletExpense().copy(sourcePackage = "com.other.app")
            assertTrue(
                !PaymentCapture.aliasCorroborated(
                    aliases, trPkg, "SUPERDINO", otherPkg
                )
            )
            // No transitivo: (superdino↔hd guimar ii) + (hd guimar ii↔xyz)
            // no conecta superdino↔xyz.
            val aliases2 = aliases + MerchantAliasEntity(
                identityA = "hd guimar ii", pkgA = walletPkg,
                identityB = "xyz", pkgB = trPkg
            )
            assertTrue(
                !PaymentCapture.aliasCorroborated(
                    aliases2, trPkg, "SUPERDINO", trExpense(merchant = "XYZ")
                )
            )
        }

    @Test
    fun `confirmed alias corroborates a captured event end to end`() =
        runBlocking {
            val w = db.expenseDao().insert(walletExpense())
            // Sin alias: el evento TR no se fusiona (solo sugerencia).
            val first = PaymentCapture.process(
                db, trPkg, null,
                "Gastaste 14,99 € en SUPERDINO.",
                sbnKey = "s1", postTime = t0 + 60_000
            )
            assertTrue(first is PaymentCapture.CaptureResult.Inserted)

            MerchantAliases.add(
                db, "superdino", trPkg, "hd guimar ii", walletPkg
            )
            val second = PaymentCapture.process(
                db, trPkg, null,
                "Gastaste 14,99 € en SUPERDINO.",
                sbnKey = "s2", postTime = t0 + 90_000
            )
            assertTrue(second is PaymentCapture.CaptureResult.Merged)
            val merged = (second as PaymentCapture.CaptureResult.Merged).expense
            assertEquals(w, merged.id)

            // Revocar el alias vuelve a exigir corroboración léxica.
            val alias = db.dedupDao().allAliases().single()
            MerchantAliases.revoke(db, alias.id)
            assertTrue(
                !PaymentCapture.aliasCorroborated(
                    db.dedupDao().allAliases(), trPkg, "SUPERDINO",
                    db.expenseDao().getById(w)!!
                )
            )
        }

    @Test
    fun `merge with confirmAlias persists the observed endpoint pair`() =
        runBlocking {
            val (_, _, r) = mergedPair(confirmAlias = true)
            assertTrue(r is DedupMerge.Result.Merged)
            val alias = db.dedupDao().allAliases().single()
            // Extremos completos (identidad, paquete), normalizados.
            assertEquals(
                setOf(
                    listOf("hd guimar ii", walletPkg),
                    listOf("superdino", trPkg)
                ),
                setOf(
                    listOf(alias.identityA, alias.pkgA),
                    listOf(alias.identityB, alias.pkgB)
                )
            )
        }

    // ---------- suggestions exclusions ----------

    @Test
    fun `suggest excludes bank-bank same-package corroborated and vetoed pairs`() =
        runBlocking {
            // Banco↔banco: nunca.
            db.expenseDao().insert(trExpense())
            db.expenseDao().insert(
                trExpense(merchant = "HD GUIMAR II", ts = t0 + 60_000)
                    .copy(sourcePackage = "com.bbva.bbvacontigo")
            )
            assertTrue(DedupReview.suggest(db).isEmpty())
        }

    @Test
    fun `suggest excludes corroborated vetoed and issuer-mismatched pairs`() =
        runBlocking {
            // Mismo comercio corroborado → no es sugerencia.
            db.expenseDao().insert(trExpense())
            db.expenseDao().insert(walletExpense(merchant = "SUPERDINO"))
            assertTrue(DedupReview.suggest(db).isEmpty())

            // Emisor distinto → excluido.
            db.expenseDao().deleteAll()
            db.expenseDao().insert(trExpense())
            db.expenseDao().insert(
                walletExpense().copy(
                    rawText = "HD GUIMAR II 14,99 € con BBVA Visa Card",
                    issuerEvidence = "bbva"
                )
            )
            assertTrue(DedupReview.suggest(db).isEmpty())

            // Veto por pareja → excluido.
            db.expenseDao().deleteAll()
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            db.dedupDao().insertVeto(DedupVetoEntity(expenseIdA = a, expenseIdB = b))
            assertTrue(DedupReview.suggest(db).isEmpty())
        }

    @Test
    fun `keepSeparate is idempotent and revokeVeto frees the pair`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            val v1 = DedupReview.keepSeparate(db, a, b)
            val v2 = DedupReview.keepSeparate(db, b, a)
            assertNotNull(v1)
            assertEquals(v1, v2)
            assertEquals(1, db.dedupDao().allVetoes().size)
            DedupReview.revokeVeto(db, v1!!)
            assertTrue(db.dedupDao().allVetoes().isEmpty())
        }

    @Test
    fun `unmerge unknown link reports NotFound`() = runBlocking {
        assertTrue(DedupMerge.unmerge(db, 999) is DedupMerge.Result.NotFound)
    }

    // ---------- auditoría: escrituras sobre enlaces obsoletos ----------

    @Test
    fun `field and claim transfers to the same heir never clobber`() =
        runBlocking {
            // A←B, A←C — campo compartido Y vetos compartidos en dos
            // txid: al deshacer B, la unión de C hereda la entrada de
            // fieldsAdded Y las dos reclamaciones sin pisarse.
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense(cat = 5))
            val c = db.expenseDao().insert(walletExpense(cat = 5, ts = t0 + 300_000))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = b))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-y", expenseId = b))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = c))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-y", expenseId = c))
            DedupMerge.merge(db, a, b)
            DedupMerge.merge(db, a, c, allowSuccessive = true)

            DedupMerge.unmerge(db, linkFor(b).id)
            val linkC = db.dedupDao().linksForCanonical(a).single()
            // La contribución del campo Y las dos reclamaciones
            // repuntadas coexisten en el mismo enlace.
            assertTrue(
                PaymentCapture.parseFieldsAdded(Gson(), linkC.fieldsAdded)
                    .containsKey("categoryId")
            )
            val claims = linkC.vetoClaims().filter { it.active }
            assertEquals(2, claims.size)
            assertTrue(
                claims.all {
                    it.mode == DedupVetoClaim.REPOINTED && it.vetoId != null
                }
            )
            // Filas efectivas: (tx-x/tx-y → A) siguen sirviendo a C y
            // B recuperó sus vetos originales.
            assertNotNull(db.reconDao().vetoForPair("tx-x", a))
            assertNotNull(db.reconDao().vetoForPair("tx-x", b))
            assertNotNull(db.reconDao().vetoForPair("tx-y", b))
            assertEquals(5L, db.expenseDao().getById(a)!!.categoryId)

            DedupMerge.unmerge(db, linkC.id)
            assertNotNull(db.reconDao().vetoForPair("tx-x", c))
            assertNotNull(db.reconDao().vetoForPair("tx-y", c))
            assertNull(db.expenseDao().getById(a)!!.categoryId)
        }

    @Test
    fun `shared veto chains survive undo in reverse order`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense(cat = 5))
            val c = db.expenseDao().insert(walletExpense(cat = 5, ts = t0 + 300_000))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = b))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-x", expenseId = c))
            DedupMerge.merge(db, a, b)
            DedupMerge.merge(db, a, c, allowSuccessive = true)

            // Deshacer C primero (su reclamación era MERGED):
            // recrea (tx-x→C); la fila (tx-x→A) sigue sirviendo a B.
            DedupMerge.unmerge(db, linkFor(c).id)
            assertNotNull(db.reconDao().vetoForPair("tx-x", a))
            assertNotNull(db.reconDao().vetoForPair("tx-x", c))
            assertEquals(5L, db.expenseDao().getById(a)!!.categoryId)
            // Deshacer B: su reclamación REPOINTED devuelve la fila.
            DedupMerge.unmerge(db, linkFor(b).id)
            assertNotNull(db.reconDao().vetoForPair("tx-x", b))
            assertNotNull(db.reconDao().vetoForPair("tx-x", c))
            assertNull(db.expenseDao().getById(a)!!.categoryId)
        }

    // ---------- auditoría: procedencia residual en sourcesAdded ----------

    @Test
    fun `undoing contributor first still removes the shared source`() =
        runBlocking {
            // A<-B, A<-C (misma fuente wallet): undo B transfiere la
            // obligación a C; undo C la elimina — sin residuo.
            val a = db.expenseDao().insert(trExpense())
            val a0 = db.expenseDao().getById(a)!!
            val b = db.expenseDao().insert(walletExpense(cat = 5))
            val c = db.expenseDao().insert(walletExpense(cat = 5, ts = t0 + 300_000))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-s", expenseId = b))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-s", expenseId = c))
            DedupMerge.merge(db, a, b)
            DedupMerge.merge(db, a, c, allowSuccessive = true)

            DedupMerge.unmerge(db, linkFor(b).id)
            // La fuente compartida queda registrada como deuda del
            // enlace superviviente.
            val linkC = db.dedupDao().linksForCanonical(a).single()
            assertTrue(linkC.sourcesAdded!!.split(",").contains(walletPkg))
            assertEquals(
                setOf(trPkg, walletPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(a)!!)
            )
            assertEquals(5L, db.expenseDao().getById(a)!!.categoryId)

            DedupMerge.unmerge(db, linkC.id)
            // Estado final idéntico al original: sin fuente residual.
            assertEquals(a0, db.expenseDao().getById(a)!!)
            assertEquals(
                setOf(walletPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(c)!!)
            )
            assertNotNull(db.reconDao().vetoForPair("tx-s", b))
            assertNotNull(db.reconDao().vetoForPair("tx-s", c))
            assertNull(db.reconDao().vetoForPair("tx-s", a))
        }

    @Test
    fun `undoing later union first removes the shared source`() =
        runBlocking {
            // Orden inverso A<-B, A<-C → undo C → undo B: mismo estado
            // final idéntico al original.
            val a = db.expenseDao().insert(trExpense())
            val a0 = db.expenseDao().getById(a)!!
            val b = db.expenseDao().insert(walletExpense(cat = 5))
            val c = db.expenseDao().insert(walletExpense(cat = 5, ts = t0 + 300_000))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-s", expenseId = b))
            db.reconDao().insertVeto(ReconVetoEntity(transactionId = "tx-s", expenseId = c))
            DedupMerge.merge(db, a, b)
            DedupMerge.merge(db, a, c, allowSuccessive = true)

            DedupMerge.unmerge(db, linkFor(c).id)
            assertEquals(
                setOf(trPkg, walletPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(a)!!)
            )
            assertEquals(5L, db.expenseDao().getById(a)!!.categoryId)

            DedupMerge.unmerge(db, linkFor(b).id)
            assertEquals(a0, db.expenseDao().getById(a)!!)
            assertEquals(
                setOf(walletPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(b)!!)
            )
            assertNotNull(db.reconDao().vetoForPair("tx-s", b))
            assertNotNull(db.reconDao().vetoForPair("tx-s", c))
            assertNull(db.reconDao().vetoForPair("tx-s", a))
        }

    @Test
    fun `legitimate union after undoing both is not blocked`() =
        runBlocking {
            // Sin fuente residual, una nueva pareja wallet posterior
            // se une limpiamente — la guarda seenSources no la
            // interpreta como sugerencia obsoleta.
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            val c = db.expenseDao().insert(walletExpense(ts = t0 + 300_000))
            DedupMerge.merge(db, a, b)
            DedupMerge.merge(db, a, c, allowSuccessive = true)
            DedupMerge.unmerge(db, linkFor(b).id)
            DedupMerge.unmerge(db, db.dedupDao().linksForCanonical(a).single().id)
            assertEquals(
                setOf(trPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(a)!!)
            )

            val d = db.expenseDao().insert(walletExpense(ts = t0 + 600_000))
            assertTrue(DedupMerge.merge(db, a, d) is DedupMerge.Result.Merged)
        }

    @Test
    fun `canonical original sources survive successive undos`() =
        runBlocking {
            // El canónico arrastra una procedencia legítima previa
            // (un recibo Gmail previo) y el absorbido aporta dos
            // fuentes no-bancarias: todo se revierte con precisión y
            // lo original permanece.
            val ownPkg = PaymentCapture.GMAIL_PKG
            val extraPkg = PaymentCapture.PAYPAL_PKG
            val a = db.expenseDao().insert(
                trExpense().copy(seenSources = "$trPkg,$ownPkg")
            )
            val b = db.expenseDao().insert(
                walletExpense().copy(seenSources = "$walletPkg,$extraPkg")
            )
            val c = db.expenseDao().insert(walletExpense(ts = t0 + 300_000))
            DedupMerge.merge(db, a, b)
            DedupMerge.merge(db, a, c, allowSuccessive = true)
            assertEquals(
                setOf(trPkg, ownPkg, walletPkg, extraPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(a)!!)
            )

            DedupMerge.unmerge(db, linkFor(b).id)
            // extraPkg era solo de B y sale ya; wallet sigue viva
            // porque la unión de C la necesita.
            assertEquals(
                setOf(trPkg, ownPkg, walletPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(a)!!)
            )
            DedupMerge.unmerge(db, db.dedupDao().linksForCanonical(a).single().id)
            assertEquals(
                setOf(trPkg, ownPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(a)!!)
            )
            assertEquals(
                setOf(walletPkg, extraPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(b)!!)
            )
        }

    // ---------- auditoría: revalidación intra-transacción ----------

    @Test
    fun `merge rejects pairs invalidated by edits after suggestion`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            assertTrue(DedupReview.suggest(db).isNotEmpty())

            // Importe editado entre sugerencia y confirmación.
            db.expenseDao().update(
                db.expenseDao().getById(b)!!.copy(amountCents = 1500)
            )
            val r = DedupMerge.merge(db, a, b)
            assertTrue(r is DedupMerge.Result.Conflicted)
            // Nada se escribió: ambos movimientos intactos, sin link.
            assertNotNull(db.expenseDao().getById(b))
            assertTrue(db.dedupDao().allLinks().isEmpty())
            assertEquals(
                setOf(trPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(a)!!)
            )
        }

    @Test
    fun `merge rejects stale window currency state and issuer`() =
        runBlocking {
            // Ventana: timestamps que se separan tras la sugerencia.
            var a = db.expenseDao().insert(trExpense())
            var b = db.expenseDao().insert(walletExpense())
            db.expenseDao().update(
                db.expenseDao().getById(b)!!
                    .copy(timestamp = t0 + PaymentCapture.DEDUP_WINDOW_MS + 1)
            )
            assertTrue(DedupMerge.merge(db, a, b) is DedupMerge.Result.Conflicted)

            // Divisa distinta.
            db.expenseDao().deleteAll()
            a = db.expenseDao().insert(trExpense())
            b = db.expenseDao().insert(walletExpense().copy(currency = "USD"))
            assertTrue(DedupMerge.merge(db, a, b) is DedupMerge.Result.Conflicted)

            // Estado: RELEASED no se absorbe.
            db.expenseDao().deleteAll()
            a = db.expenseDao().insert(trExpense())
            b = db.expenseDao().insert(
                walletExpense().copy(chargeState = ChargeState.RELEASED)
            )
            assertTrue(DedupMerge.merge(db, a, b) is DedupMerge.Result.Conflicted)

            // Emisor: evidencia Wallet validada distinta del banco.
            db.expenseDao().deleteAll()
            a = db.expenseDao().insert(trExpense())
            b = db.expenseDao().insert(
                walletExpense().copy(
                    rawText = "HD GUIMAR II 14,99 € con BBVA Visa Card",
                    issuerEvidence = "bbva"
                )
            )
            assertTrue(DedupMerge.merge(db, a, b) is DedupMerge.Result.Conflicted)
        }

    // ---------- auditoría: procedencia institucional ----------

    @Test
    fun `merchant naming a bank never accredits that issuer`() =
        runBlocking {
            // TRADE REPUBLIC STORE pagado con tarjeta BBVA: el comercio
            // nombra al banco, pero la cláusula validada dice BBVA.
            val tr = db.expenseDao().insert(
                trExpense(merchant = "TRADE REPUBLIC STORE")
            )
            val wBbva = db.expenseDao().insert(
                walletExpense(merchant = "TRADE REPUBLIC STORE").copy(
                    rawText = "TRADE REPUBLIC STORE 14,99 € con BBVA Visa Card",
                    issuerEvidence = "bbva"
                )
            )
            assertEquals(
                "bbva",
                PaymentCapture.institutionalIssuer(db.expenseDao().getById(wBbva)!!)
            )
            // Ni sugerencia ni merge — ni siquiera con alias que cubre
            // la puerta de comercio.
            assertTrue(DedupReview.suggest(db).isEmpty())
            MerchantAliases.add(
                db, "trade republic store", trPkg,
                "trade republic store", walletPkg
            )
            assertTrue(DedupMerge.merge(db, tr, wBbva) is DedupMerge.Result.Conflicted)
            assertTrue(DedupMerge.merge(db, wBbva, tr) is DedupMerge.Result.Conflicted)
            // Y la ruta de corroboración del matcher tampoco acredita.
            assertTrue(
                !PaymentCapture.issuerMatch(
                    walletPkg,
                    "TRADE REPUBLIC STORE 14,99 € con BBVA Visa Card",
                    db.expenseDao().getById(tr)!!
                )
            )
        }

    @Test
    fun `validated wallet evidence still pairs with its bank`() =
        runBlocking {
            // Control positivo: la evidencia Wallet validada sigue
            // acreditando al emisor correcto.
            val tr = db.expenseDao().insert(trExpense())
            val w = db.expenseDao().insert(walletExpense())
            assertTrue(
                PaymentCapture.issuerMatch(
                    walletPkg,
                    "HD GUIMAR II 14,99 € con Trade Republic Visa Card",
                    db.expenseDao().getById(tr)!!
                )
            )
            assertTrue(DedupMerge.merge(db, tr, w) is DedupMerge.Result.Merged)
        }

    // ---------- auditoría: seenSources en revalidación ----------

    @Test
    fun `absorbed already carrying canonical source is rejected`() =
        runBlocking {
            // Una fila Wallet que YA fusionó un cargo TR previo
            // (seenSources = wallet+tr) es una segunda compra de la
            // misma fuente — la sugerencia obsoleta se rechaza.
            val a = db.expenseDao().insert(trExpense())
            val c = db.expenseDao().insert(
                walletExpense().copy(seenSources = "$walletPkg,$trPkg")
            )
            val r = DedupMerge.merge(db, a, c)
            assertTrue(r is DedupMerge.Result.Conflicted)
            assertNotNull(db.expenseDao().getById(c))
            assertTrue(db.dedupDao().allLinks().isEmpty())
        }

    @Test
    fun `successive same-source unions need express authorization`() =
        runBlocking {
            // TR A + Wallet B + Wallet C: tras A←B, la fuente wallet
            // ya está representada en A. Sin autorización expresa la
            // unión se rechaza — podría ser una segunda compra real.
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            val c = db.expenseDao().insert(walletExpense(ts = t0 + 300_000))
            assertTrue(DedupMerge.merge(db, a, b) is DedupMerge.Result.Merged)
            assertTrue(DedupMerge.merge(db, a, c) is DedupMerge.Result.Conflicted)
            // Con la autorización expresa (§8.2b) la unión es válida.
            assertTrue(
                DedupMerge.merge(db, a, c, allowSuccessive = true)
                    is DedupMerge.Result.Merged
            )
            assertEquals(2, db.dedupDao().linksForCanonical(a).size)
        }

    @Test
    fun `stale suggestion path keeps two legitimate purchases`() =
        runBlocking {
            // Recorrido completo: dos compras reales (cargo TR visto
            // en Wallet dos veces). La sugerencia inicial contempla
            // ambos pares; tras confirmar A←B, la sugerencia obsoleta
            // A←C queda rechazada sin escrituras.
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            val c = db.expenseDao().insert(walletExpense(ts = t0 + 300_000))
            val suggestions = DedupReview.suggest(db)
            assertTrue(suggestions.any { it.canonicalId == a })

            assertTrue(DedupMerge.merge(db, a, b) is DedupMerge.Result.Merged)
            val stale = DedupMerge.merge(db, a, c)
            assertTrue(stale is DedupMerge.Result.Conflicted)
            // Dos gastos legítimos: la unión A←B y la segunda compra C.
            assertNotNull(db.expenseDao().getById(c))
            assertEquals(2, db.expenseDao().getAll().size)
            assertEquals(1, db.dedupDao().linksForCanonical(a).size)
        }

    // ---------- auditoría: cláusula de tarjeta estricta ----------

    @Test
    fun `wallet text without valid card clause never accredits`() =
        runBlocking {
            // Ruta automática: "con Revolut Visa" sin "Card" no es la
            // cláusula validada → no acredita emisor → no fusiona.
            val r = PaymentCapture.process(
                db, "com.revolut.revolut", null,
                "You paid 12,34 € at MERCADONA",
                sbnKey = "r1", postTime = t0
            )
            assertTrue(r is PaymentCapture.CaptureResult.Inserted)
            val w = PaymentCapture.process(
                db, walletPkg, null,
                "MERCADONA 12,34 € con Revolut Visa",
                sbnKey = "w1", postTime = t0 + 60_000
            )
            assertTrue(w is PaymentCapture.CaptureResult.Inserted)
            assertEquals(2, db.expenseDao().getAll().size)
        }

    @Test
    fun `historical row without issuerEvidence stays unknown`() =
        runBlocking {
            // Fila histórica: texto con cláusula de tarjeta pero SIN
            // issuerEvidence persistido → emisor desconocido (el texto
            // pudo editarse a mano). Ni sugerencia ni merge manual.
            val rev = db.expenseDao().insert(
                trExpense().copy(sourcePackage = "com.revolut.revolut")
            )
            val w = db.expenseDao().insert(
                walletExpense().copy(
                    rawText = "HD GUIMAR II 14,99 € con Revolut Visa Card",
                    issuerEvidence = null
                )
            )
            assertNull(
                PaymentCapture.institutionalIssuer(db.expenseDao().getById(w)!!)
            )
            assertTrue(DedupReview.suggest(db).isEmpty())
            assertTrue(DedupMerge.merge(db, rev, w) is DedupMerge.Result.Conflicted)
        }

    // ---------- auditoría: sbnKey null explícito + repunte seguro ----------

    @Test
    fun `event ref serializes explicit null sbnKey through backup`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            db.captureEventDao().insert(eventFor(b, walletPkg, null, t0 + 1, 111))
            DedupMerge.merge(db, a, b)
            // El null viaja explícito — el validador lo exige.
            val link = linkFor(b)
            assertTrue(link.absorbedEventRefs!!.contains("\"sbnKey\":null"))
            val json = (BackupManager.export(db) as
                BackupManager.ExportResult.Success).json
            val db2 = Room.inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                SpentIADatabase::class.java
            ).allowMainThreadQueries().build()
            try {
                val r = BackupManager.restore(db2, json)
                assertTrue("restore: $r", r is BackupManager.RestoreResult.Success)
                val u = DedupMerge.unmerge(db2, db2.dedupDao().linkForAbsorbed(b)!!.id)
                assertTrue(u is DedupMerge.Result.Unmerged)
            } finally {
                db2.close()
            }
        }

    @Test
    fun `events only repoint while still attached to the canonical`() =
        runBlocking {
            val a = db.expenseDao().insert(trExpense())
            val b = db.expenseDao().insert(walletExpense())
            val e = db.captureEventDao().insert(eventFor(b, walletPkg, "k1", t0 + 1, 111))
            val other = db.expenseDao().insert(trExpense(merchant = "OTRO", ts = t0 + 5_000))
            DedupMerge.merge(db, a, b)
            // La correlación se movió fuera del canónico (p. ej. otra
            // ruta de reasignación) — el repunte no la toca.
            db.captureEventDao().repointTo(e, other)
            DedupMerge.unmerge(db, linkFor(b).id)
            assertEquals(other, db.captureEventDao().getAll().single { it.id == e }.expenseId)
            assertTrue(db.captureEventDao().eventsForExpense(b).isEmpty())
        }

    // ---------- auditoría: seenSources tras cambio de sourcePackage ----------

    @Test
    fun `unmerge leaves no residual provenance when sourcePackage moved`() =
        runBlocking {
            // Canónico Wallet, absorbido TR (mejor rango): la unión
            // mueve sourcePackage a TR y añade su fuente.
            val a = db.expenseDao().insert(walletExpense())
            val b = db.expenseDao().insert(trExpense())
            assertTrue(DedupMerge.merge(db, a, b) is DedupMerge.Result.Merged)
            assertEquals(trPkg, db.expenseDao().getById(a)!!.sourcePackage)
            assertEquals(
                setOf(walletPkg, trPkg),
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(a)!!)
            )
            // Undo: sourcePackage vuelve a Wallet y la procedencia TR
            // no queda residual.
            DedupMerge.unmerge(db, linkFor(b).id)
            val e = db.expenseDao().getById(a)!!
            assertEquals(walletPkg, e.sourcePackage)
            assertEquals(setOf(walletPkg), PaymentCapture.seenSourcesOf(e))
            assertNotNull(db.expenseDao().getById(b))
        }
}
