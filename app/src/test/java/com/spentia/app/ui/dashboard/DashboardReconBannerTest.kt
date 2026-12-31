package com.spentia.app.ui.dashboard

import android.os.Looper
import androidx.room.Room
import androidx.room.withTransaction
import com.spentia.app.core.DedupMerge
import com.spentia.app.core.DedupReview
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.GeminiRepository
import com.spentia.app.data.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows

/**
 * DEDUP-04d: the dashboard banner's state comes from the live
 * suggestion count — recomputed by the engine on every change to
 * expenses, dedup unions or vetoes — and from a session-only
 * dismissal. Regressions over the real engines and in-memory Room;
 * no persisted counter exists that could go stale.
 */
@RunWith(RobolectricTestRunner::class)
class DashboardReconBannerTest {

    private lateinit var db: SpentIADatabase
    private lateinit var vm: DashboardViewModel

    private val trPkg = "de.traderepublic.app"
    private val walletPkg = PaymentCapture.WALLET_PKG
    private val t0 = 1_766_188_800_000L

    private val collectScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var collectJob: Job? = null
    private var bannerVisible: Boolean? = null

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, SpentIADatabase::class.java)
            .allowMainThreadQueries().build()
        vm = DashboardViewModel(
            db, context,
            ExpenseRepository(db.expenseDao(), db),
            CategoryRepository(db, db.categoryDao()),
            GeminiRepository(),
            SettingsRepository(context),
            FxRateRepository(db.fxRateDao())
        )
        // The screen collects both StateFlows; each stateIn is
        // WhileSubscribed, so both need an active collector here.
        collectJob = collectScope.launch {
            vm.showReconBanner.collect { bannerVisible = it }
        }
        collectScope.launch { vm.reconPendingCount.collect { } }
    }

    @After
    fun tearDown() {
        collectJob?.cancel()
        collectScope.coroutineContext[Job]?.cancel()
        db.close()
    }

    private fun trExpense(
        merchant: String = "SUPERDINO",
        cents: Long = 1499,
        ts: Long = t0
    ) = ExpenseEntity(
        amountCents = cents, currency = "EUR", merchant = merchant,
        categoryId = null, sourcePackage = trPkg,
        rawText = "Gastaste ${cents / 100.0} € en $merchant.",
        timestamp = ts, type = ExpenseType.EXPENSE, seenSources = trPkg
    )

    private fun walletExpense(
        merchant: String = "HD GUIMAR II",
        cents: Long = 1499,
        ts: Long = t0 + 120_000
    ) = ExpenseEntity(
        amountCents = cents, currency = "EUR", merchant = merchant,
        categoryId = null, sourcePackage = walletPkg,
        rawText = "$merchant ${cents / 100.0} € con Trade Republic Visa Card",
        timestamp = ts, type = ExpenseType.EXPENSE,
        seenSources = walletPkg, issuerEvidence = "traderepublic"
    )

    /** Pump the main looper until the flows reach the wanted state —
     *  suggestion counts recompute on viewModelScope + Room's
     *  invalidation executor. */
    private fun await(pred: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val looper = Shadows.shadowOf(Looper.getMainLooper())
            looper.idle()
            looper.runToEndOfTasks()
            if (pred()) return
            Thread.sleep(20)
        }
        val engine = runBlocking {
            DedupReview.suggest(db).map {
                it.canonicalId to it.absorbedId
            }
        }
        val vetoIds = runBlocking {
            db.dedupDao().allVetoes().map { it.expenseIdA to it.expenseIdB }
        }
        org.junit.Assert.fail(
            "banner state did not reach expectation " +
                "(pending=${vm.reconPendingCount.value}, " +
                "visible=${vm.showReconBanner.value}, " +
                "collected=$bannerVisible, enginePairs=$engine, " +
                "vetoes=$vetoIds)"
        )
    }

    // ---------- absence / presence ----------

    @Test
    fun `no pending suggestions keeps the banner hidden`() {
        await { bannerVisible == false }
        assertEquals(0, vm.reconPendingCount.value)
        assertFalse(vm.showReconBanner.value)
    }

    @Test
    fun `a pending suggestion shows the banner with the count`() {
        runBlocking {
            db.expenseDao().insert(trExpense())
            db.expenseDao().insert(walletExpense())
        }
        await { vm.reconPendingCount.value == 1 }
        assertTrue(vm.showReconBanner.value)
        assertEquals(true, bannerVisible)
    }

    // ---------- updates after resolving ----------

    @Test
    fun `keeping the pair separate silences the banner`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        await { vm.reconPendingCount.value == 1 }
        runBlocking { DedupReview.keepSeparate(db, a, b) }
        await { vm.reconPendingCount.value == 0 && bannerVisible == false }
    }

    @Test
    fun `revoking the veto brings the banner back`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        runBlocking { DedupReview.keepSeparate(db, a, b) }
        await { vm.reconPendingCount.value == 0 && bannerVisible == false }
        val veto = runBlocking { db.dedupDao().allVetoes().single() }
        runBlocking { DedupReview.revokeVeto(db, veto.id) }
        await { vm.reconPendingCount.value == 1 && bannerVisible == true }
    }

    @Test
    fun `merging and undoing keep the banner silent`() {
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        await { vm.reconPendingCount.value == 1 }
        val merged = runBlocking { DedupMerge.merge(db, a, b) }
            as DedupMerge.Result.Merged
        await { vm.reconPendingCount.value == 0 && bannerVisible == false }
        // Undo restores the absorbed movement but writes the pair
        // veto — the suggestion must NOT resurface as a stale notice.
        runBlocking { DedupMerge.unmerge(db, merged.linkId) }
        await { bannerVisible == false }
        assertEquals(0, vm.reconPendingCount.value)
        assertEquals(
            1, runBlocking { db.dedupDao().allVetoes().size }
        )
    }

    // ---------- session dismissal ----------

    @Test
    fun `dismissal hides the current pending set`() {
        runBlocking {
            db.expenseDao().insert(trExpense())
            db.expenseDao().insert(walletExpense())
        }
        await { vm.reconPendingCount.value == 1 && bannerVisible == true }
        vm.dismissReconBanner()
        await { bannerVisible == false }
        // The same pending set stays dismissed — no repeated notice.
        assertFalse(vm.showReconBanner.value)
    }

    @Test
    fun `resolving a dismissed pair does not reactivate the banner`() {
        // Two pairs >24h apart — each yields exactly one suggestion.
        val a1 = runBlocking { db.expenseDao().insert(trExpense()) }
        val b1 = runBlocking { db.expenseDao().insert(walletExpense()) }
        runBlocking {
            db.expenseDao().insert(
                trExpense(
                    merchant = "ZENDRA MALL", ts = t0 + 172_800_000
                )
            )
            db.expenseDao().insert(
                walletExpense(
                    merchant = "QUIVER INN", ts = t0 + 172_920_000
                )
            )
        }
        await { vm.reconPendingCount.value == 2 && bannerVisible == true }
        vm.dismissReconBanner()
        await { bannerVisible == false }
        // Resolving one pair shrinks the count but the remaining
        // pair is still the dismissed one — the banner stays hidden.
        runBlocking { DedupReview.keepSeparate(db, a1, b1) }
        await { vm.reconPendingCount.value == 1 && bannerVisible == false }
    }

    @Test
    fun `a new pair revives the banner at the same pending count`() {
        // The count-comparison bug: dismiss 1, resolve it, see 1 new
        // — the total is unchanged but the PAIR is different.
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        await { vm.reconPendingCount.value == 1 && bannerVisible == true }
        vm.dismissReconBanner()
        await { bannerVisible == false }
        runBlocking { DedupReview.keepSeparate(db, a, b) }
        await { vm.reconPendingCount.value == 0 && bannerVisible == false }
        // A different pair at the SAME total count revives the banner.
        runBlocking {
            db.expenseDao().insert(
                trExpense(
                    merchant = "ZENDRA MALL", ts = t0 + 172_800_000
                )
            )
            db.expenseDao().insert(
                walletExpense(
                    merchant = "QUIVER INN", ts = t0 + 172_920_000
                )
            )
        }
        await { vm.reconPendingCount.value == 1 && bannerVisible == true }
    }

    @Test
    fun `an atomic veto-plus-insert swap revives the banner`() {
        // Under the old count comparison this fails: the total stays
        // 1 through the whole swap, so pending == dismissed forever.
        // Pair identity sees a suggestion the user never dismissed.
        val a = runBlocking { db.expenseDao().insert(trExpense()) }
        val b = runBlocking { db.expenseDao().insert(walletExpense()) }
        await { vm.reconPendingCount.value == 1 && bannerVisible == true }
        vm.dismissReconBanner()
        await { bannerVisible == false }
        // Single Room transaction: veto A-B AND insert C-D atomically
        // — the observer can only ever see the final total (1).
        runBlocking {
            db.withTransaction {
                DedupReview.keepSeparate(db, a, b)
                db.expenseDao().insert(
                    trExpense(
                        merchant = "ZENDRA MALL", ts = t0 + 172_800_000
                    )
                )
                db.expenseDao().insert(
                    walletExpense(
                        merchant = "QUIVER INN", ts = t0 + 172_920_000
                    )
                )
            }
        }
        await { vm.reconPendingCount.value == 1 && bannerVisible == true }
    }
}
