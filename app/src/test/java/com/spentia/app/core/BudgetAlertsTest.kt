package com.spentia.app.core

import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.money.FxDates
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.SettingsRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import android.app.NotificationManager
import android.content.Context
import java.util.Calendar

/**
 * FX-01 audit r2 — budget evaluation through the real notify path:
 * net-spend semantics on offset changes (finding 4) and pending
 * threshold promotion when a missing rate resolves (finding 5).
 * Asserts on persistent masks + actual posted notifications.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BudgetAlertsTest {

    private lateinit var db: SpentIADatabase
    private lateinit var settings: SettingsRepository
    private lateinit var fxRates: FxRateRepository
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
        settings = SettingsRepository(context)
        fxRates = FxRateRepository(db.fxRateDao())
        // Categoría 1: presupuesto 100 €.
        db.categoryDao().insertAll(
            listOf(CategoryEntity(1, "Compra", "cart", "#FF00FF", budgetCents = 10_000))
        )
    }

    @After
    fun tearDown() = db.close()

    private fun exp(
        cents: Long, type: String, cat: Long? = 1,
        currency: String = "EUR", timestamp: Long = ts
    ) = ExpenseEntity(
        amountCents = cents, currency = currency, sourcePackage = "t",
        merchant = null, categoryId = cat, rawText = null,
        timestamp = timestamp, type = type,
        fxDate = FxDates.fxDateOf(timestamp)
    )

    private suspend fun evaluate(cat: Long? = 1, t: Long = ts) =
        BudgetAlerts.checkCategory(context, db, settings, fxRates, cat, t)

    private fun notifications() =
        shadowOf(
            context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
        ).activeNotifications.size

    // ---------- Finding 4: offset modifications ----------

    @Test
    fun `deleting an offset reevaluates the net base`() = runBlocking {
        // 110 bruto − 40 devolución = 70 neto → sin alerta.
        db.expenseDao().insert(exp(11_000, ExpenseType.EXPENSE))
        val refundId = db.expenseDao().insert(exp(4_000, ExpenseType.REFUND))
        evaluate()
        assertEquals(0, settings.budgetAlertMask(1, monthKey))
        assertEquals(0, notifications())

        // El borrado sube el neto a 110 → alerta 100%.
        db.expenseDao().deleteById(refundId)
        evaluate()
        assertEquals(2, settings.budgetAlertMask(1, monthKey))
        assertTrue(notifications() > 0)
    }

    @Test
    fun `reclassifying an offset to INCOME reevaluates`() = runBlocking {
        db.expenseDao().insert(exp(11_000, ExpenseType.EXPENSE))
        val refundId = db.expenseDao().insert(exp(4_000, ExpenseType.REFUND))
        evaluate()
        assertEquals(0, settings.budgetAlertMask(1, monthKey))

        // INCOME nunca es offset del gasto → neto pasa a 110.
        val stored = db.expenseDao().getById(refundId)!!
        db.expenseDao().update(stored.copy(type = ExpenseType.INCOME))
        evaluate()
        assertEquals(2, settings.budgetAlertMask(1, monthKey))
    }

    @Test
    fun `moving an offset to another category reevaluates both`() = runBlocking {
        db.categoryDao().insert(
            CategoryEntity(2, "Ocio", "fun", "#00FF00", budgetCents = 10_000)
        )
        db.expenseDao().insert(exp(11_000, ExpenseType.EXPENSE, cat = 1))
        db.expenseDao().insert(exp(5_000, ExpenseType.EXPENSE, cat = 2))
        val off = db.expenseDao().insert(exp(4_000, ExpenseType.REIMBURSEMENT, cat = 1))
        evaluate(1); evaluate(2)
        assertEquals(0, settings.budgetAlertMask(1, monthKey))
        assertEquals(0, settings.budgetAlertMask(2, monthKey))

        val stored = db.expenseDao().getById(off)!!
        db.expenseDao().update(stored.copy(categoryId = 2))
        // Grupo viejo: 110 neto → alerta; grupo nuevo: 50−40=10 → sin.
        evaluate(1); evaluate(2)
        assertEquals(2, settings.budgetAlertMask(1, monthKey))
        assertEquals(0, settings.budgetAlertMask(2, monthKey))
    }

    @Test
    fun `moving an offset to another month reevaluates both months`() = runBlocking {
        db.expenseDao().insert(exp(11_000, ExpenseType.EXPENSE))
        val lastMonth = ts - 40L * 24 * 3600 * 1000
        val off = db.expenseDao().insert(
            exp(4_000, ExpenseType.REFUND, timestamp = ts)
        )
        evaluate()
        assertEquals(0, settings.budgetAlertMask(1, monthKey))

        val stored = db.expenseDao().getById(off)!!
        db.expenseDao().update(
            stored.copy(timestamp = lastMonth, fxDate = FxDates.fxDateOf(lastMonth))
        )
        evaluate()
        assertEquals(2, settings.budgetAlertMask(1, monthKey))
    }

    // ---------- Finding 5: pending threshold promotion ----------

    @Test
    fun `partial 80pct alert promotes to 100pct when rate resolves`() = runBlocking {
        // 85 € conocidos + gasto USD sin tipo → parcial al 80%;
        // pending sigue activo hasta resolver el tipo.
        db.expenseDao().insert(exp(8_500, ExpenseType.EXPENSE))
        db.expenseDao().insert(
            exp(2_000, ExpenseType.EXPENSE, currency = "USD")
        )
        evaluate()
        assertEquals(1, settings.budgetAlertMask(1, monthKey))
        assertTrue(settings.pendingBudgetKeys().isNotEmpty())

        // El tipo se resuelve (1 USD = 1 EUR → neto 105) y la
        // reevaluación agrupada dispara el 100% — nunca antes.
        val resolving = FxRateRepository(db.fxRateDao()) { _ ->
            FxRateRepository.FetchResult(
                FxDates.fxDateOf(ts), mapOf("USD" to 1.0, "GBP" to 0.85)
            )
        }
        BudgetAlerts.evaluatePending(context, db, settings, resolving)
        assertEquals(3, settings.budgetAlertMask(1, monthKey))
        assertTrue(settings.pendingBudgetKeys().isEmpty())
    }
}
