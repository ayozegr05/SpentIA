package com.spentia.app.ui.dashboard

import android.os.Looper
import androidx.room.Room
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
        // Collecting showReconBanner subscribes reconPendingCount
        // upstream (stateIn WhileSubscribed) — like the real screen.
        collectJob = collectScope.launch {
            vm.showReconBanner.collect { bannerVisible = it }
        }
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
        org.junit.Assert.fail(
            "banner state did not reach expectation " +
                "(pending=${vm.reconPendingCount.value}, " +
                "visible=${vm.showReconBanner.value}, " +
                "collected=$bannerVisible)"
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
    fun `dismissal hides the banner until new suggestions arrive`() {
        runBlocking {
            db.expenseDao().insert(trExpense())
            db.expenseDao().insert(walletExpense())
        }
        await { vm.reconPendingCount.value == 1 && bannerVisible == true }
        vm.dismissReconBanner()
        await { bannerVisible == false }
        // Same pending set stays dismissed — no repeated notice.
        assertFalse(vm.showReconBanner.value)
        // Genuinely new pending work pushes the count past the
        // dismissed mark — the banner resurfaces. (Each new pair can
        // produce several candidate suggestions — every matching
        // bank↔wallet combination counts.)
        runBlocking {
            db.expenseDao().insert(
                trExpense(merchant = "OTRO COMERCIO", ts = t0 + 3_600_000)
            )
            db.expenseDao().insert(
                walletExpense(
                    merchant = "OTRO NOMBRE", ts = t0 + 3_700_000
                )
            )
        }
        await {
            vm.reconPendingCount.value > 1 && bannerVisible == true
        }
    }
}
