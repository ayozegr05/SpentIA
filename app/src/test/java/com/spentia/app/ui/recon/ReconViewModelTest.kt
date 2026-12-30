package com.spentia.app.ui.recon

import android.content.Context
import android.os.Looper
import androidx.room.Room
import com.spentia.app.core.DedupMerge
import com.spentia.app.core.MerchantAliases
import com.spentia.app.core.PaymentCapture
import com.spentia.app.core.TrCsvImport
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.DedupLinkEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.ReconLinkEntity
import com.spentia.app.data.local.entity.ReconVetoEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * DEDUP-04c: the review surface delegates every action to the real
 * engines — these tests drive the ViewModel over an in-memory db with
 * the production DedupMerge/DedupReview/ReconUndo/MerchantAliases and
 * verify the listed state and the honest result reporting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReconViewModelTest {

    private lateinit var db: SpentIADatabase
    private lateinit var vm: ReconViewModel
    private lateinit var context: Context

    private val trPkg = "de.traderepublic.app"
    private val walletPkg = PaymentCapture.WALLET_PKG
    private val t0 = 1_766_188_800_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(
            context, SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
        vm = ReconViewModel(db)
    }

    @After
    fun tearDown() = db.close()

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

    /** Pump the main looper until the ViewModel reaches the wanted
     *  state — engine calls run on Dispatchers.IO in viewModelScope. */
    private fun await(pred: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val looper = Shadows.shadowOf(Looper.getMainLooper())
            looper.idle()
            looper.runToEndOfTasks()
            if (pred()) return
            Thread.sleep(20)
        }
        fail("ViewModel did not reach the expected state")
    }

    /** refresh() flips loading=true synchronously, so this waits for
     *  a FRESH reload — fixture inserts made after VM construction are
     *  always observed (the init-time load races ahead of them). */
    private fun settle() {
        vm.refresh()
        await { !vm.loading && !vm.busy }
    }

    private fun suggestionFor(a: Long, b: Long): ReconViewModel.SuggestionUi =
        vm.suggestions.firstOrNull {
            it.suggestion.canonicalId == a && it.suggestion.absorbedId == b
        } ?: error("suggestion $a/$b not listed")

    // ---------- empty state ----------

    @Test
    fun `empty database lists every section empty`() {
        settle()
        assertTrue(vm.suggestions.isEmpty())
        assertTrue(vm.unions.isEmpty())
        assertTrue(vm.reconLinks.isEmpty())
        assertTrue(vm.dedupVetoes.isEmpty())
        assertTrue(vm.reconVetoes.isEmpty())
    }

    // ---------- suggestions ----------

    @Test
    fun `SUPERDINO and HD GUIMAR II appear as a suggestion`() {
        val a = db.expenseDao().let { runBlocking { it.insert(trExpense()) } }
        val b = db.expenseDao().let { runBlocking { it.insert(walletExpense()) } }
        settle()
        val s = suggestionFor(a, b)
        assertEquals("SUPERDINO", s.canonical.merchant)
        assertEquals("HD GUIMAR II", s.absorbed.merchant)
        assertEquals(1499, s.suggestion.amountCents)
        assertEquals(trPkg, s.suggestion.canonicalPackage)
        assertEquals(walletPkg, s.suggestion.absorbedPackage)
    }

    @Test
    fun `confirm merge unites and removes the suggestion`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        vm.confirmMerge(suggestionFor(a, b), rememberAlias = false)
        settle()
        assertEquals("Movimientos unidos", vm.message)
        assertTrue(vm.suggestions.isEmpty())
        assertEquals(1, vm.unions.size)
        assertNull(runBlocking { db.expenseDao().getById(b) })
    }

    @Test
    fun `merge with remember alias persists the correspondence`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        vm.confirmMerge(suggestionFor(a, b), rememberAlias = true)
        settle()
        val aliases = runBlocking { MerchantAliases.list(db) }
        assertEquals(1, aliases.size)
        // Endpoints are normalized lexicographically by the engine.
        assertEquals("hd guimar ii", aliases.single().identityA)
        assertEquals("superdino", aliases.single().identityB)
    }

    @Test
    fun `merge without the checkbox creates no alias`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        vm.confirmMerge(suggestionFor(a, b), rememberAlias = false)
        settle()
        assertTrue(runBlocking { MerchantAliases.list(db) }.isEmpty())
    }

    @Test
    fun `stale suggestion reports the conflict and writes nothing`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        val c = runBlocking {
            db.expenseDao().insert(walletExpense(ts = t0 + 300_000))
        }
        settle()
        val stale = suggestionFor(a, c)
        // Otra unión consume A primero — la sugerencia A<-C quedó vieja.
        vm.confirmMerge(suggestionFor(a, b), rememberAlias = false)
        settle()
        vm.consumeMessage() // toast consumido, como haría la UI
        vm.confirmMerge(stale, rememberAlias = false)
        settle()
        assertNotNull(vm.message)
        assertTrue(vm.message!!.startsWith("No se pudieron unir"))
        // Nada se escribió: C sigue existiendo como movimiento propio.
        assertNotNull(runBlocking { db.expenseDao().getById(c) })
        assertEquals(
            1, runBlocking { db.dedupDao().linksForCanonical(a).size }
        )
    }

    // ---------- keep separate + vetoes ----------

    @Test
    fun `keep separate writes the veto and hides the suggestion`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        vm.keepSeparate(suggestionFor(a, b))
        settle()
        assertTrue(vm.suggestions.isEmpty())
        assertEquals(1, vm.dedupVetoes.size)
        assertNotNull(
            runBlocking { db.dedupDao().vetoForPair(a, b) }
        )
    }

    @Test
    fun `revoking a veto makes the pair evaluable again`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        vm.keepSeparate(suggestionFor(a, b))
        settle()
        val veto = vm.dedupVetoes.single()
        vm.revokeDedupVeto(veto.veto.id)
        settle()
        assertTrue(vm.dedupVetoes.isEmpty())
        assertNotNull(
            vm.suggestions.firstOrNull {
                it.suggestion.canonicalId == a &&
                    it.suggestion.absorbedId == b
            }
        )
    }

    // ---------- unions ----------

    @Test
    fun `unmerge restores the absorbed and writes the pair veto`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        vm.confirmMerge(suggestionFor(a, b), rememberAlias = false)
        settle()
        val link = vm.unions.single().link
        vm.unmerge(link.id)
        settle()
        assertNotNull(runBlocking { db.expenseDao().getById(b) })
        assertNotNull(
            runBlocking { db.dedupDao().vetoForPair(a, b) }
        )
        assertTrue(vm.unions.isEmpty())
    }

    @Test
    fun `unmerge reports post-union edits as preserved conflicts`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense(cat = 5)) }
        settle()
        vm.confirmMerge(suggestionFor(a, b), rememberAlias = false)
        settle()
        runBlocking {
            db.expenseDao().update(
                db.expenseDao().getById(a)!!.copy(categoryId = 9)
            )
        }
        vm.consumeMessage() // toast de la unión, consumido
        vm.unmerge(vm.unions.single().link.id)
        settle()
        assertNotNull(vm.message)
        assertTrue(vm.message!!.contains("ediciones"))
        assertTrue(vm.message!!.contains("categoryId"))
        assertEquals(
            9L, runBlocking { db.expenseDao().getById(a)!!.categoryId }
        )
    }

    // ---------- CSV links ----------

    @Test
    fun `csv link is listed and separate removes it with a veto`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        runBlocking {
            db.reconDao().insertLink(
                ReconLinkEntity(
                    transactionId = "tx-1", expenseId = a,
                    linkKind = TrCsvImport.LINK_KIND_IMPORT,
                    matchTier = "STRONG"
                )
            )
        }
        settle()
        assertEquals(1, vm.reconLinks.size)
        vm.separateRecon(vm.reconLinks.single().link.id)
        settle()
        assertTrue(vm.reconLinks.isEmpty())
        assertNotNull(
            runBlocking { db.reconDao().vetoForPair("tx-1", a) }
        )
    }

    @Test
    fun `materialize without snapshot refuses honestly`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        runBlocking {
            db.reconDao().insertLink(
                ReconLinkEntity(
                    transactionId = "tx-2", expenseId = a,
                    linkKind = TrCsvImport.LINK_KIND_IMPORT,
                    matchTier = "STRONG"
                )
            )
        }
        settle()
        vm.materializeRecon(vm.reconLinks.single().link.id)
        settle()
        assertNotNull(vm.message)
        // El enlace sigue vivo — separar sigue disponible.
        assertEquals(1, vm.reconLinks.size)
    }

    @Test
    fun `recon veto is listed and revoked explicitly`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        runBlocking {
            db.reconDao().insertVeto(
                ReconVetoEntity(transactionId = "tx-9", expenseId = a)
            )
        }
        settle()
        assertEquals(1, vm.reconVetoes.size)
        vm.revokeReconVeto(vm.reconVetoes.single().veto.id)
        settle()
        assertTrue(vm.reconVetoes.isEmpty())
        assertNull(runBlocking { db.reconDao().vetoForPair("tx-9", a) })
    }

    // ---------- aliases ----------

    @Test
    fun `revoking an alias never undoes a past union`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        vm.confirmMerge(suggestionFor(a, b), rememberAlias = true)
        settle()
        val alias = runBlocking { MerchantAliases.list(db).single() }
        vm.revokeAlias(alias.id)
        settle()
        assertTrue(runBlocking { MerchantAliases.list(db) }.isEmpty())
        // La unión permanece — se deshace individualmente.
        assertEquals(1, vm.unions.size)
        assertNull(runBlocking { db.expenseDao().getById(b) })
    }

    @Test
    fun `undo dialog lists the absorbed side from the snapshot`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        vm.confirmMerge(suggestionFor(a, b), rememberAlias = false)
        settle()
        val u = vm.unions.single()
        assertEquals("SUPERDINO", u.canonical?.merchant)
        assertEquals("HD GUIMAR II", u.absorbed?.merchant)
        assertEquals(walletPkg, u.absorbed?.sourcePackage)
    }

    // ---------- busy rejection (Codex P2) ----------

    @Test
    fun `second action during a pending operation is rejected loudly`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        // First action accepted and still in flight.
        assertTrue(vm.keepSeparate(suggestionFor(a, b)))
        assertTrue(vm.busy)
        // The second is refused and says so — never a silent drop.
        assertFalse(vm.keepSeparate(suggestionFor(a, b)))
        assertEquals(
            "Ya hay una operación en curso — espera a que termine",
            vm.message
        )
        settle()
        assertFalse(vm.busy)
    }

    @Test
    fun `a refused action writes nothing`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        assertTrue(vm.keepSeparate(suggestionFor(a, b)))
        // Refused before reaching the engine — the merge never runs.
        assertFalse(
            vm.confirmMerge(suggestionFor(a, b), rememberAlias = true)
        )
        settle()
        // Only the veto exists: no link, both movements intact, no alias.
        assertEquals(1, vm.dedupVetoes.size)
        assertTrue(vm.unions.isEmpty())
        assertNotNull(runBlocking { db.expenseDao().getById(b) })
        assertTrue(runBlocking { MerchantAliases.list(db) }.isEmpty())
    }

    @Test
    fun `controls recover after success and after an engine error`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        assertTrue(vm.keepSeparate(suggestionFor(a, b)))
        settle()
        vm.consumeMessage()
        // Controls are free again after success — a new action runs.
        assertFalse(vm.busy)
        assertTrue(vm.revokeDedupVeto(vm.dedupVetoes.single().veto.id))
        settle()
        vm.consumeMessage()
        // An engine-level failure also releases the controls.
        assertFalse(vm.busy)
        assertTrue(vm.unmerge(9999L))
        settle()
        assertFalse(vm.busy)
        assertEquals("La unión ya no existe", vm.message)
        // And real actions still work afterwards.
        assertTrue(vm.keepSeparate(suggestionFor(a, b)))
        settle()
        assertEquals(1, vm.dedupVetoes.size)
    }

    // ---------- message queue (Codex P2) ----------

    @Test
    fun `a refused notice survives the pending result and drains in order`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        // First op in flight; second refused — the notice is queued.
        assertTrue(vm.keepSeparate(suggestionFor(a, b)))
        assertFalse(vm.keepSeparate(suggestionFor(a, b)))
        assertEquals(
            "Ya hay una operación en curso — espera a que termine",
            vm.message
        )
        settle()
        // The first op's result queued BEHIND the rejection — it did
        // not overwrite the notice the user has not consumed yet.
        assertEquals(
            "Ya hay una operación en curso — espera a que termine",
            vm.message
        )
        // Both notices drain in order — no duplicates, no loss.
        vm.consumeMessage()
        assertEquals("Se mantendrán separados", vm.message)
        vm.consumeMessage()
        assertNull(vm.message)
        // An extra consume is a safe no-op.
        vm.consumeMessage()
        assertNull(vm.message)
    }

    @Test
    fun `a failing first operation does not drop the rejection`() {
        settle()
        // First op will end in NotFound; the second is refused.
        assertTrue(vm.unmerge(9999L))
        assertFalse(vm.unmerge(9999L))
        settle()
        assertEquals(
            "Ya hay una operación en curso — espera a que termine",
            vm.message
        )
        vm.consumeMessage()
        assertEquals("La unión ya no existe", vm.message)
        vm.consumeMessage()
        assertNull(vm.message)
    }

    @Test
    fun `identical refused notices each surface with a fresh id`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        // In-flight op + TWO refused taps producing identical texts.
        assertTrue(vm.keepSeparate(suggestionFor(a, b)))
        assertFalse(vm.keepSeparate(suggestionFor(a, b)))
        assertFalse(vm.keepSeparate(suggestionFor(a, b)))
        settle()
        // First identical notice is the head…
        val firstId = vm.messageId
        assertEquals(
            "Ya hay una operación en curso — espera a que termine",
            vm.message
        )
        vm.consumeMessage()
        // …the second has the SAME text but a NEW id — a UI effect
        // keyed on messageId re-fires instead of stalling the queue.
        assertEquals(
            "Ya hay una operación en curso — espera a que termine",
            vm.message
        )
        assertFalse(firstId == vm.messageId)
        vm.consumeMessage()
        // …and the pending operation's result surfaces last, in order.
        assertEquals("Se mantendrán separados", vm.message)
        vm.consumeMessage()
        assertNull(vm.message)
    }

    @Test
    fun `ui-style consumption delivers every notice exactly once`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        settle()
        assertTrue(vm.keepSeparate(suggestionFor(a, b)))
        assertFalse(vm.keepSeparate(suggestionFor(a, b)))
        assertFalse(vm.keepSeparate(suggestionFor(a, b)))
        settle()
        // What ReconScreen's LaunchedEffect does: react to each new
        // messageId, show the head and consume it until empty.
        var delivered = 0
        var lastSeenId = 0L
        while (vm.message != null) {
            if (vm.messageId != lastSeenId) {
                delivered++
                lastSeenId = vm.messageId
            }
            vm.consumeMessage()
        }
        assertEquals(3, delivered)
    }
}
