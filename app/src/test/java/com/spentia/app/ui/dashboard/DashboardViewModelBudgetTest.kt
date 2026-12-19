package com.spentia.app.ui.dashboard

import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.money.FxDates
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.GeminiRepository
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.data.repository.TripRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.Calendar

/**
 * FX-01 audit r3 finding 3 — the manual add/edit/delete ACTION paths
 * must reevaluate every affected (category, month) group, including
 * REFUND/REIMBURSEMENT offsets (reevaluateBudgets used to skip them
 * via countsInTotals). Asserts on the real persistent alert mask and
 * posted notifications, not on isolated arithmetic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DashboardViewModelBudgetTest {

    private lateinit var db: SpentIADatabase
    private lateinit var vm: DashboardViewModel
    private lateinit var settings: SettingsRepository
    private lateinit var context: Context

    private val ts = System.currentTimeMillis()
    private val monthKey = "%04d-%02d".format(
        Calendar.getInstance().apply { timeInMillis = ts }.get(Calendar.YEAR),
        Calendar.getInstance().apply { timeInMillis = ts }.get(Calendar.MONTH) + 1
    )

    @Before
    fun setUp() = runBlocking {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(
            context, SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
        val expenseRepo = ExpenseRepository(db.expenseDao(), db)
        vm = DashboardViewModel(
            db, context, expenseRepo,
            CategoryRepository(db, db.categoryDao()),
            GeminiRepository(
                expenseRepo, CategoryRepository(db, db.categoryDao()),
                TripRepository(db, db.tripDao()), FxRateRepository(db.fxRateDao())
            ),
            SettingsRepository(context),
            FxRateRepository(db.fxRateDao())
        )
        settings = SettingsRepository(context)
        // Categoría 1: presupuesto 100 €; categoría 2: presupuesto 100 €.
        db.categoryDao().insertAll(
            listOf(
                CategoryEntity(1, "Compra", "cart", "#FF00FF", budgetCents = 10_000),
                CategoryEntity(2, "Ocio", "fun", "#00FF00", budgetCents = 10_000)
            )
        )
    }

    @After
    fun tearDown() = db.close()

    private fun exp(
        cents: Long, type: String, cat: Long? = 1, timestamp: Long = ts
    ) = ExpenseEntity(
        amountCents = cents, currency = "EUR", sourcePackage = "t",
        merchant = null, categoryId = cat, rawText = null,
        timestamp = timestamp, type = type,
        fxDate = FxDates.fxDateOf(timestamp)
    )

    /** viewModelScope corre en el looper principal; bombéalo y sondea
     *  la máscara persistente hasta que la reevaluación aterrice.
     *  Deadline amplio: Room IO en CI es más lento que en local. */
    private suspend fun awaitMask(cat: Long, expected: Int) {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val looper = Shadows.shadowOf(Looper.getMainLooper())
            looper.idle()
            looper.runToEndOfTasks()
            if (settings.budgetAlertMask(cat, monthKey) == expected) return
            Thread.sleep(20)
        }
        assertEquals(
            "mask never became $expected", expected,
            settings.budgetAlertMask(cat, monthKey)
        )
    }

    private fun notifications() =
        Shadows.shadowOf(
            context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
        ).activeNotifications.size

    @Test
    fun `deleting a refund through deleteExpense reevaluates`() = runBlocking {
        db.expenseDao().insert(exp(11_000, ExpenseType.EXPENSE))
        val refundId = db.expenseDao().insert(exp(4_000, ExpenseType.REFUND))
        // Neto 70 < 100: sin alerta.
        awaitMask(1, 0)

        vm.deleteExpense(refundId)
        awaitMask(1, 2) // 110 neto → 100%
        assertEquals(1, notifications())
    }

    @Test
    fun `reclassifying an offset to INCOME through updateExpense reevaluates`() = runBlocking {
        db.expenseDao().insert(exp(11_000, ExpenseType.EXPENSE))
        val refundId = db.expenseDao().insert(exp(4_000, ExpenseType.REFUND))
        awaitMask(1, 0)

        val stored = db.expenseDao().getById(refundId)!!
        // INCOME nunca es offset: el neto pasa a 110 sin mover
        // categoría ni fecha — el grupo afectado debe reevaluarse.
        vm.updateExpense(stored, stored.copy(type = ExpenseType.INCOME))
        awaitMask(1, 2)
    }

    @Test
    fun `moving an offset to another category through updateExpense reevaluates both`() = runBlocking {
        db.expenseDao().insert(exp(11_000, ExpenseType.EXPENSE, cat = 1))
        db.expenseDao().insert(exp(5_000, ExpenseType.EXPENSE, cat = 2))
        val offId = db.expenseDao().insert(
            exp(4_000, ExpenseType.REIMBURSEMENT, cat = 1)
        )
        awaitMask(1, 0)
        awaitMask(2, 0)

        val stored = db.expenseDao().getById(offId)!!
        vm.updateExpense(stored, stored.copy(categoryId = 2))
        awaitMask(1, 2) // grupo viejo: 110 → 100%
        awaitMask(2, 0) // grupo nuevo: 50−40=10 → sin alerta
    }

    @Test
    fun `addExpense of an expense crossing the threshold fires`() = runBlocking {
        // Semilla directa por DAO — una única acción del VM mantiene el
        // test determinista (dos evaluaciones solapadas pueden aplicar
        // las dos ramas del umbral independiente).
        db.expenseDao().insert(exp(8_500, ExpenseType.EXPENSE))
        db.expenseDao().insert(exp(4_000, ExpenseType.REFUND))
        vm.addExpense(exp(6_000, ExpenseType.EXPENSE))
        awaitMask(1, 2) // 85+60−40=105 → 100%
        assertEquals(1, notifications())
    }

    @Test
    fun `addExpense of an offset reevaluates its group`() = runBlocking {
        // Alta manual de un offset también dispara la política:
        // 110−30=80 → alerta 80% (nunca sin evaluar).
        db.expenseDao().insert(exp(11_000, ExpenseType.EXPENSE))
        vm.addExpense(exp(3_000, ExpenseType.REFUND))
        awaitMask(1, 1)
        assertEquals(1, notifications())
    }

    @Test
    fun `marker dedup survives repeated edits`() = runBlocking {
        val id = db.expenseDao().insert(exp(11_000, ExpenseType.EXPENSE))
        vm.addExpense(exp(1, ExpenseType.EXPENSE))
        awaitMask(1, 2)
        // Segunda evaluación: cada umbral notifica UNA vez — el bit del
        // 80% aún no puesto dispara su alerta (tracking independiente),
        // el del 100% ya consumido jamás se repite. Mismo TAG+id de
        // notificación → sustituye la anterior, no duplica entradas.
        val e = db.expenseDao().getById(id)!!
        vm.updateExpense(e, e.copy(amountCents = 11_001))
        awaitMask(1, 3)
        assertEquals(1, notifications())
        // Una tercera evaluación no produce nada nuevo — dedup real.
        val e2 = db.expenseDao().getById(id)!!
        vm.updateExpense(e2, e2.copy(amountCents = 11_002))
        repeat(50) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertEquals(3, settings.budgetAlertMask(1, monthKey))
        assertEquals(1, notifications())
    }
}
