package com.spentia.app.ui.dashboard

import android.os.Looper
import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.GeminiRepository
import com.spentia.app.data.repository.TripRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import java.time.LocalDate
import java.time.ZoneId

/**
 * Regression: editing an expense must keep the trip the user picked by
 * ID even when another trip overlaps the same dates. The old
 * `activeAt` validation returned a single (unordered) trip and could
 * silently drop a valid selection. Fully synthetic fixtures; Room
 * in-memory only.
 */
@RunWith(RobolectricTestRunner::class)
class DashboardViewModelTripTest {

    private lateinit var db: SpentIADatabase
    private lateinit var vm: DashboardViewModel

    private val zone: ZoneId = ZoneId.systemDefault()
    private fun ts(year: Int, month: Int, day: Int): Long =
        LocalDate.of(year, month, day).atStartOfDay(zone).toInstant().toEpochMilli()

    private var tripA = -1L
    private var tripB = -1L
    private var expenseId = -1L

    @Before
    fun setUp() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, SpentIADatabase::class.java)
            .allowMainThreadQueries().build()
        val expenseRepo = ExpenseRepository(db.expenseDao())
        val categoryRepo = CategoryRepository(db, db.categoryDao())
        val tripRepo = TripRepository(db, db.tripDao())
        val geminiRepo = GeminiRepository(expenseRepo, categoryRepo, tripRepo)
        vm = DashboardViewModel(db, context, expenseRepo, categoryRepo, geminiRepo)

        // Two trips covering Dec 8 (tripA inserted first — activeAt's
        // unordered LIMIT 1 would return it and drop a link to tripB).
        tripA = db.tripDao().insert(
            TripEntity(name = "Puente Dic", startDate = ts(2025, 12, 1), endDate = ts(2025, 12, 12))
        )
        tripB = db.tripDao().insert(
            TripEntity(name = "Nieve", startDate = ts(2025, 12, 5), endDate = ts(2025, 12, 20))
        )
        expenseId = db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 2_000, currency = "EUR",
                merchant = "Cafetería", categoryId = null,
                sourcePackage = "com.test.synthetic", rawText = null,
                timestamp = ts(2025, 12, 8), type = ExpenseType.EXPENSE,
                tripId = tripB
            )
        )
    }

    @After
    fun tearDown() = db.close()

    /** updateExpense runs on viewModelScope; pump the main looper and
     *  poll the DB until the edited marker lands (Room IO dispatcher). */
    private suspend fun awaitNote(marker: String): ExpenseEntity {
        repeat(200) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            db.expenseDao().getById(expenseId)?.let {
                if (it.note == marker) return it
            }
            Thread.sleep(10)
        }
        throw AssertionError("updateExpense never persisted note=$marker")
    }

    @Test
    fun `editar conserva el viaje elegido por ID con viajes solapados`() {
        // Edit an unrelated field (note): the link to tripB must stay —
        // tripB exists and covers the date, regardless of what
        // activeAt() would return.
        val current = runBlocking { db.expenseDao().getById(expenseId)!! }
        vm.updateExpense(current.copy(note = "n1"))

        val saved = runBlocking { awaitNote("n1") }
        assertEquals(tripB, saved.tripId)
    }

    @Test
    fun `editar desvincula cuando la fecha sale del viaje elegido`() {
        // Same expense, but moved outside tripB's range (Dec 25) while
        // no trip covers it → link removed.
        val current = runBlocking { db.expenseDao().getById(expenseId)!! }
        vm.updateExpense(current.copy(note = "n2", timestamp = ts(2025, 12, 25)))

        val saved = runBlocking { awaitNote("n2") }
        assertNull(saved.tripId)
    }
}
