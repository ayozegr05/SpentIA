package com.spentia.app.core

import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.repository.TripRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.LocalDate
import java.time.ZoneId

/**
 * Synthetic regression coverage for TripLinker: which movements get
 * linked to a trip on creation (backfill) and when a new movement
 * arrives (autoTripId). All fixtures are invented; Room in-memory only.
 *
 * The recurring-merchant exclusion is heuristic: RecurringDetector
 * flags a merchant by interval/amount patterns and TripLinker then
 * excludes EVERY expense at that merchant — including a one-off
 * purchase made during the trip.
 */
@RunWith(RobolectricTestRunner::class)
class TripLinkerTest {

    private lateinit var db: SpentIADatabase
    private lateinit var tripRepo: TripRepository

    private val zone: ZoneId = ZoneId.systemDefault()
    private fun ts(year: Int, month: Int, day: Int): Long =
        LocalDate.of(year, month, day).atStartOfDay(zone).toInstant().toEpochMilli()

    private var tripId = -1L
    private var otherTripId = -1L
    private lateinit var ids: MutableMap<String, Long>

    private fun expense(
        merchant: String,
        cents: Long,
        year: Int,
        month: Int,
        day: Int,
        type: String? = ExpenseType.EXPENSE,
        tripId: Long? = null,
        payMethod: String? = null,
        installmentPlanId: Long? = null,
        installmentNo: Int? = null,
        tripManual: Boolean = false
    ) = ExpenseEntity(
        amountCents = cents,
        merchant = merchant,
        currency = "EUR",
        categoryId = null,
        sourcePackage = "com.test.synthetic",
        rawText = null,
        timestamp = ts(year, month, day),
        type = type,
        payMethod = payMethod,
        installmentPlanId = installmentPlanId,
        installmentNo = installmentNo,
        tripId = tripId,
        tripManual = tripManual
    )

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
        tripRepo = TripRepository(db, db.tripDao())
        ids = mutableMapOf()

        // An unrelated earlier trip, plus the trip under test (Dec 1-12).
        otherTripId = db.tripDao().insert(
            TripEntity(name = "Puente Nov", startDate = ts(2025, 11, 20), endDate = ts(2025, 11, 25))
        )
        tripId = db.tripDao().insert(
            TripEntity(name = "Escapada Dic", startDate = ts(2025, 12, 1), endDate = ts(2025, 12, 12))
        )

        val fixtures = mapOf(
            "inside" to expense("Cafetería Sol", 1_200, 2025, 12, 5),
            "outside" to expense("Restaurante", 3_400, 2025, 12, 20),
            "income" to expense("Nómina", 200_000, 2025, 12, 3, type = ExpenseType.INCOME),
            "installmentPlan" to expense(
                "Electro Tienda", 5_000, 2025, 12, 4, installmentPlanId = 99
            ),
            "installmentNo" to expense(
                "Electro Tienda", 3_000, 2025, 12, 4, installmentNo = 2
            ),
            "paypal" to expense(
                "Online Shop", 2_100, 2025, 12, 6, payMethod = "PayPal"
            ),
            // "GymFit" detected as recurring: Sep/Oct/Nov, ~30d, same amount.
            "recSep" to expense("GymFit", 999, 2025, 9, 12),
            "recOct" to expense("GymFit", 999, 2025, 10, 12),
            "recNov" to expense("GymFit", 999, 2025, 12 - 1, 12),
            // One-off at the SAME recurring merchant inside the trip.
            "oneOffRecurring" to expense("GymFit", 999, 2025, 12, 5),
            // Same pattern but the one-off costs >20% — breaks detection.
            "cineSep" to expense("CinePlus", 1_500, 2025, 9, 12),
            "cineOct" to expense("CinePlus", 1_500, 2025, 10, 12),
            "cineNov" to expense("CinePlus", 1_500, 2025, 11, 12),
            "oneOffCine" to expense("CinePlus", 4_000, 2025, 12, 5),
            // Already assigned to another trip — backfill must not touch it.
            "preAssigned" to expense(
                "Hotel Norte", 8_000, 2025, 12, 5, tripId = otherTripId
            ),
            // Assigned to THIS trip but outside its range — gets unlinked.
            "staleLink" to expense(
                "Souvenir", 900, 2025, 12, 20, tripId = tripId
            ),
            // Manual override: PayPal charge deliberately included in the
            // trip — survives backfill while inside the dates.
            "manualPayPal" to expense(
                "Reserva PayPal", 4_200, 2025, 12, 6,
                payMethod = "PayPal", tripId = tripId, tripManual = true
            ),
            // Manual override outside the trip range — still unlinked.
            "manualOutside" to expense(
                "Reserva PayPal", 1_100, 2025, 12, 20,
                payMethod = "PayPal", tripId = tripId, tripManual = true
            )
        )
        fixtures.forEach { (key, e) -> ids[key] = db.expenseDao().insert(e) }
    }

    @After
    fun tearDown() = db.close()

    private suspend fun tripOf(key: String): Long? =
        db.expenseDao().getById(ids.getValue(key))?.tripId

    // ---- backfill: linking a trip created after the movements ----

    @Test
    fun `backfill enlaza solo el gasto elegible dentro de las fechas`() = runBlocking {
        TripLinker.backfill(db, db.tripDao().getAll().first { it.id == tripId })

        assertEquals(tripId, tripOf("inside"))
        assertNull(tripOf("outside"))
        assertNull(tripOf("income"))
        assertNull(tripOf("installmentPlan"))
        assertNull(tripOf("installmentNo"))
        assertNull(tripOf("paypal"))
    }

    @Test
    fun `backfill excluye el gasto puntual de un comercio detectado como recurrente`() = runBlocking {
        TripLinker.backfill(db, db.tripDao().getAll().first { it.id == tripId })
        // Heuristic: the merchant is flagged recurring, so even its
        // one-off charge inside the trip is excluded — documented
        // imperfection, not asserted as "correct" product behavior.
        assertNull(tripOf("oneOffRecurring"))
    }

    @Test
    fun `heuristica fragil un puntual con importe distinto rompe la deteccion`() = runBlocking {
        TripLinker.backfill(db, db.tripDao().getAll().first { it.id == tripId })
        // CinePlus's one-off is >20% off its usual amount, so the whole
        // merchant stops being detected as recurring and the one-off
        // DOES get linked. Documents the detector's fragility.
        assertEquals(tripId, tripOf("oneOffCine"))
    }

    @Test
    fun `backfill no toca gastos ya asignados a otro viaje`() = runBlocking {
        TripLinker.backfill(db, db.tripDao().getAll().first { it.id == tripId })
        assertEquals(otherTripId, tripOf("preAssigned"))
    }

    @Test
    fun `backfill desvincula lo que ya no cumple fecha o elegibilidad`() = runBlocking {
        TripLinker.backfill(db, db.tripDao().getAll().first { it.id == tripId })
        assertNull(tripOf("staleLink"))
    }

    @Test
    fun `backfill respeta el override manual dentro de las fechas`() = runBlocking {
        TripLinker.backfill(db, db.tripDao().getAll().first { it.id == tripId })
        // PayPal would never be auto-linked, but a deliberate manual
        // link inside the range survives the unlink pass.
        assertEquals(tripId, tripOf("manualPayPal"))
        // Outside the range the override is unlinked like anything else.
        assertNull(tripOf("manualOutside"))
    }

    @Test
    fun `enlace legado sin marca manual si se desvincula al perder elegibilidad`() = runBlocking {
        // Legacy link (tripManual = false) on an ineligible expense:
        // treated like an automatic link and unlinked by backfill.
        val legacy = db.expenseDao().insert(
            expense(
                "Online Shop", 2_600, 2025, 12, 7,
                payMethod = "PayPal", tripId = tripId
            )
        )
        TripLinker.backfill(db, db.tripDao().getAll().first { it.id == tripId })
        assertNull(db.expenseDao().getById(legacy)?.tripId)
    }

    @Test
    fun `backfill desvincula ingreso y plazo aunque lleguen con marca manual`() = runBlocking {
        // tripManual=true must never rescue a link for INCOME or
        // installments — the override only applies to PayPal/recurring.
        val manualIncome = db.expenseDao().insert(
            expense(
                "Nómina", 150_000, 2025, 12, 5,
                type = ExpenseType.INCOME, tripId = tripId, tripManual = true
            )
        )
        val manualInst = db.expenseDao().insert(
            expense(
                "Electro Tienda", 9_000, 2025, 12, 5,
                installmentNo = 1, tripId = tripId, tripManual = true
            )
        )
        TripLinker.backfill(db, db.tripDao().getAll().first { it.id == tripId })
        assertNull(db.expenseDao().getById(manualIncome)?.tripId)
        assertFalse(db.expenseDao().getById(manualIncome)!!.tripManual)
        assertNull(db.expenseDao().getById(manualInst)?.tripId)
        assertFalse(db.expenseDao().getById(manualInst)!!.tripManual)
    }

    @Test
    fun `crear el viaje via repositorio dispara el backfill`() = runBlocking {
        val newTripId = tripRepo.add(
            TripEntity(name = "Otro Dic", startDate = ts(2025, 12, 1), endDate = ts(2025, 12, 12))
        )
        assertEquals(newTripId, tripOf("inside"))
        assertNull(tripOf("paypal"))
    }

    @Test
    fun `backfill desvincula un gasto vinculado que deja de ser elegible`() = runBlocking {
        TripLinker.backfill(db, db.tripDao().getAll().first { it.id == tripId })
        assertEquals(tripId, tripOf("inside"))

        // The linked expense becomes an installment → no longer eligible.
        val linked = db.expenseDao().getById(ids.getValue("inside"))!!
        db.expenseDao().update(linked.copy(installmentNo = 1))

        TripLinker.backfill(db, db.tripDao().getAll().first { it.id == tripId })
        assertNull(tripOf("inside"))
    }

    @Test
    fun `editar el viaje a un rango menor desvincula lo que queda fuera`() = runBlocking {
        TripLinker.backfill(db, db.tripDao().getAll().first { it.id == tripId })
        assertEquals(tripId, tripOf("inside"))

        val shrunk = db.tripDao().getAll().first { it.id == tripId }
            .copy(startDate = ts(2025, 12, 1), endDate = ts(2025, 12, 3))
        tripRepo.update(shrunk)

        assertNull(tripOf("inside"))
    }

    // ---- autoTripId: a NEW movement arriving while a trip is active ----

    @Test
    fun `autoTripId enlaza un gasto nuevo elegible dentro del viaje`() = runBlocking {
        val candidate = expense("Tasca", 2_500, 2025, 12, 6)
        assertEquals(tripId, TripLinker.autoTripId(db, candidate))
    }

    @Test
    fun `autoTripId devuelve null fuera de fechas y para cada exclusion`() = runBlocking {
        val cases = listOf(
            "outside" to expense("Tasca", 2_500, 2025, 12, 20),
            "income" to expense("Devolución", 2_500, 2025, 12, 6, type = ExpenseType.INCOME),
            "installmentPlan" to expense("Electro Tienda", 5_000, 2025, 12, 6, installmentPlanId = 7),
            "installmentNo" to expense("Electro Tienda", 3_000, 2025, 12, 6, installmentNo = 1),
            "paypal" to expense("Online Shop", 2_500, 2025, 12, 6, payMethod = "paypal"),
            "recurringMerchant" to expense("GymFit", 999, 2025, 12, 6)
        )
        cases.forEach { (label, candidate) ->
            assertNull("$label should not link", TripLinker.autoTripId(db, candidate))
        }
    }

    @Test
    fun `autoTripId con puntual que rompe la deteccion si enlaza`() = runBlocking {
        // Same fragility through the new-movement path: CinePlus stops
        // being recurring because its one-off differs >20% in amount.
        val candidate = expense("CinePlus", 4_000, 2025, 12, 6)
        assertEquals(tripId, TripLinker.autoTripId(db, candidate))
    }

    // ---- keepLink: does an existing link survive an edit/backfill ----

    @Test
    fun `keepLink conserva el legado overridable si la seleccion no cambio`() {
        // Legacy PayPal link (tripManual=false), still inside the trip:
        // editing other fields must not unlink it.
        val legacy = expense(
            "Online Shop", 2_100, 2025, 12, 6,
            payMethod = "PayPal", tripId = tripId
        )
        assertTrue(TripLinker.keepLink(legacy, tripId, true, emptySet()))
        // An explicit selection change (or backfill) does unlink it.
        assertFalse(TripLinker.keepLink(legacy, tripId, false, emptySet()))
        // Outside the trip's dates the link never survives.
        assertFalse(TripLinker.keepLink(legacy, null, true, emptySet()))
        assertFalse(TripLinker.keepLink(legacy, otherTripId, true, emptySet()))
    }

    @Test
    fun `keepLink nunca conserva ingreso ni plazo aun con marca manual`() {
        val income = expense(
            "Nómina", 1_000, 2025, 12, 6,
            type = ExpenseType.INCOME, tripId = tripId, tripManual = true
        )
        assertFalse(TripLinker.keepLink(income, tripId, true, emptySet()))
        val inst = expense(
            "Electro Tienda", 1_000, 2025, 12, 6,
            installmentNo = 2, tripId = tripId, tripManual = true
        )
        assertFalse(TripLinker.keepLink(inst, tripId, true, emptySet()))
    }

    @Test
    fun `keepLink conserva manual override y elegibles`() {
        val manual = expense(
            "Reserva PayPal", 4_200, 2025, 12, 6,
            payMethod = "PayPal", tripId = tripId, tripManual = true
        )
        assertTrue(TripLinker.keepLink(manual, tripId, false, emptySet()))
        val eligible = expense("Tasca", 2_000, 2025, 12, 6, tripId = tripId)
        assertTrue(TripLinker.keepLink(eligible, tripId, false, emptySet()))
    }

    // ---- normalizeNewLink: persistence-level enforcement on writes ----

    @Test
    fun `normalizeNewLink permite override y elimina lo no enlazable`() {
        // PayPal + manual flag → link kept.
        val paypal = expense(
            "Online Shop", 2_100, 2025, 12, 6,
            payMethod = "PayPal", tripId = tripId, tripManual = true
        )
        assertEquals(tripId, TripLinker.normalizeNewLink(paypal, emptySet()).tripId)
        // PayPal without the flag → never linked.
        assertNull(
            TripLinker.normalizeNewLink(
                paypal.copy(tripManual = false), emptySet()
            ).tripId
        )
        // Income / installments → never linked even with the flag on.
        val income = expense(
            "Nómina", 1_000, 2025, 12, 6,
            type = ExpenseType.INCOME, tripId = tripId, tripManual = true
        )
        TripLinker.normalizeNewLink(income, emptySet()).also {
            assertNull(it.tripId)
            assertFalse(it.tripManual)
        }
        val inst = expense(
            "Electro Tienda", 1_000, 2025, 12, 6,
            installmentPlanId = 9, tripId = tripId, tripManual = true
        )
        TripLinker.normalizeNewLink(inst, emptySet()).also {
            assertNull(it.tripId)
            assertFalse(it.tripManual)
        }
        // Eligible keeps the link; the manual flag is meaningless there.
        val eligible = expense(
            "Tasca", 2_000, 2025, 12, 6, tripId = tripId, tripManual = true
        )
        TripLinker.normalizeNewLink(eligible, emptySet()).also {
            assertEquals(tripId, it.tripId)
            assertFalse(it.tripManual)
        }
    }
}
