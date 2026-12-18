package com.spentia.app.assistant

import androidx.room.Room
import org.robolectric.RuntimeEnvironment
import com.spentia.app.data.assistant.LocalAssistant
import com.spentia.app.data.assistant.LocalAssistant.AssistantAnswer
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.TripRepository
import com.spentia.app.ui.chat.ChatViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import android.os.Looper
import java.time.LocalDate
import java.time.ZoneId

/**
 * Fully synthetic fixtures only. The assistant must resolve everything
 * on-device: these tests never touch the network clients because
 * LocalAssistant has no dependency that could reach them.
 */
@RunWith(RobolectricTestRunner::class)
class LocalAssistantTest {

    private lateinit var db: SpentIADatabase
    private lateinit var assistant: LocalAssistant

    private val zone: ZoneId = ZoneId.systemDefault()
    private val today: LocalDate = LocalDate.of(2025, 12, 10)

    private fun ts(year: Int, month: Int, day: Int): Long =
        LocalDate.of(year, month, day).atStartOfDay(zone).toInstant().toEpochMilli()

    private var tripGraciosa = -1L
    private var tripAsturias = -1L
    private var tripCrossYear = -1L
    private var tripLondres = -1L

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()

        val catId = db.categoryDao().insert(
            CategoryEntity(name = "Comida", icon = "🍽", colorHex = "#4CAF50")
        )

        tripGraciosa = db.tripDao().insert(
            TripEntity(name = "La Graciosa", startDate = ts(2025, 8, 3), endDate = ts(2025, 8, 10))
        )
        tripAsturias = db.tripDao().insert(
            TripEntity(name = "Asturias", startDate = ts(2024, 7, 12), endDate = ts(2024, 7, 20))
        )
        tripCrossYear = db.tripDao().insert(
            TripEntity(name = "Nieve", startDate = ts(2024, 12, 28), endDate = ts(2025, 1, 3))
        )
        tripLondres = db.tripDao().insert(
            TripEntity(name = "Londres", startDate = ts(2025, 6, 9), endDate = ts(2025, 6, 13))
        )
        // "Retiro" exists but has no movements associated.
        db.tripDao().insert(
            TripEntity(name = "Retiro", startDate = ts(2025, 9, 1), endDate = ts(2025, 9, 5))
        )

        val expenses = listOf(
            expense("Mercadona", 6_240, 2025, 3, 14),
            expense("Mercadona", 4_810, 2025, 6, 2),
            expense("Mercadona", 4_630, 2025, 11, 21),
            expense("Amazon", 1_999, 2025, 5, 5),
            expense("Amazon Fresh", 850, 2025, 5, 6),
            expense("FerryLine", 8_500, 2025, 8, 3, tripId = tripGraciosa),
            expense("Hotel Isla", 30_000, 2025, 8, 4, tripId = tripGraciosa),
            expense("Devolución hotel", 6_750, 2025, 8, 5, tripId = tripGraciosa, type = ExpenseType.INCOME),
            expense("Sidrería Norte", 9_820, 2024, 7, 14, tripId = tripAsturias),
            expense("Hotel Covadonga", 22_000, 2024, 7, 15, tripId = tripAsturias),
            expense("Forfait", 4_500, 2024, 12, 30, tripId = tripCrossYear),
            expense("Refugio", 7_800, 2025, 1, 2, tripId = tripCrossYear),
            // Multi-currency fixtures: never summed across currencies.
            expense("Duty Free", 6_000, 2025, 4, 1),
            expense("Duty Free", 4_500, 2025, 4, 1, currency = "USD"),
            expense("Oyster", 3_000, 2025, 6, 10, tripId = tripLondres, currency = "GBP"),
            expense("Pub", 2_000, 2025, 6, 11, tripId = tripLondres, currency = "GBP"),
            expense("Tour refund", 500, 2025, 6, 12, tripId = tripLondres,
                currency = "GBP", type = ExpenseType.INCOME),
            expense("Harrods", 1_500, 2025, 6, 11, tripId = tripLondres)
        )
        expenses.forEach { db.expenseDao().insert(it.copy(categoryId = catId)) }

        assistant = LocalAssistant(
            ExpenseRepository(db.expenseDao(), db),
            TripRepository(db, db.tripDao()),
            FxRateRepository(db.fxRateDao())
        )
    }

    @After
    fun tearDown() = db.close()

    private fun expense(
        merchant: String,
        cents: Long,
        year: Int,
        month: Int,
        day: Int,
        tripId: Long? = null,
        type: String? = ExpenseType.EXPENSE,
        currency: String = "EUR"
    ) = ExpenseEntity(
        amountCents = cents,
        merchant = merchant,
        currency = currency,
        categoryId = null,
        sourcePackage = "com.test.synthetic",
        rawText = null,
        timestamp = ts(year, month, day),
        type = type,
        tripId = tripId
    )

    private fun resolve(q: String): AssistantAnswer =
        runBlocking { assistant.resolve(q, today) }

    // ---- merchant totals ----

    @Test
    fun `total por comercio sin periodo suma todo el historial`() {
        val a = resolve("¿cuánto gasté en Mercadona?") as AssistantAnswer.Merchant
        assertEquals("Mercadona", a.name)
        assertEquals(15_680L, a.amounts["EUR"]!!.spentCents)
        assertEquals(3, a.count)
        assertEquals("en todo tu historial", a.periodLabel)
    }

    @Test
    fun `total por comercio con mes sin año usa la ocurrencia mas reciente`() {
        // Hoy = dic-2025: "noviembre" se resuelve a nov-2025, no al de 2024.
        val a = resolve("cuanto gaste en mercadona en noviembre") as AssistantAnswer.Merchant
        assertEquals(4_630L, a.amounts["EUR"]!!.spentCents)
        assertEquals(1, a.count)
        assertTrue(a.periodLabel.contains("2025"))
    }

    @Test
    fun `total por comercio con mes y año explicitos`() {
        val a = resolve("¿cuánto gasté en Mercadona en marzo de 2025?") as AssistantAnswer.Merchant
        assertEquals(6_240L, a.amounts["EUR"]!!.spentCents)
    }

    @Test
    fun `comercio mas especifico gana al generico`() {
        // "Amazon Fresh" contiene "Amazon": el mas largo resuelve, sin ambiguedad.
        val a = resolve("cuánto gasté en amazon fresh") as AssistantAnswer.Merchant
        assertEquals("Amazon Fresh", a.name)
        assertEquals(850L, a.amounts["EUR"]!!.spentCents)
    }

    @Test
    fun `comercio ambiguo pide clarificacion sin inventar`() {
        val a = resolve("¿cuánto gasté en Amazon?")
        assertTrue(a is AssistantAnswer.Ambiguous)
        val c = (a as AssistantAnswer.Ambiguous).candidates
        assertTrue("Amazon" in c && "Amazon Fresh" in c)
    }

    @Test
    fun `comercio sin movimientos en el periodo lo explica sin cifras`() {
        // Mercadona existe pero no tiene movimientos en febrero-2025.
        val a = resolve("¿cuánto gasté en Mercadona en febrero?") as AssistantAnswer.Merchant
        assertTrue(a.amounts.isEmpty())
        assertEquals(0, a.count)

        val text = runBlocking {
            assistant.answer("¿cuánto gasté en Mercadona en febrero?", today)
        }
        assertTrue(text.contains("No tienes movimientos"))
        assertTrue(text.contains("Mercadona"))
        assertTrue(!text.contains("€") && !text.contains("$") && !text.contains("£"))
    }

    @Test
    fun `viaje sin movimientos lo explica sin cifras`() {
        val a = resolve("cuánto llevo en el viaje de Retiro") as AssistantAnswer.Trip
        assertTrue(a.amounts.isEmpty())
        assertEquals(0, a.count)

        val text = runBlocking {
            assistant.answer("cuánto llevo en el viaje de Retiro", today)
        }
        assertTrue(text.contains("no tiene gastos asociados"))
        assertTrue(text.contains("Retiro"))
        assertTrue(!text.contains("€") && !text.contains("$") && !text.contains("£"))
    }

    @Test
    fun `comercio inexistente responde no encontrado`() {
        val a = resolve("¿cuánto gasté en Zara?")
        assertTrue(a is AssistantAnswer.NotFound)
    }

    // ---- trip totals ----

    @Test
    fun `viaje excluye ingresos vinculados de los totales`() {
        // "Devolución hotel" is INCOME linked to the trip: the type
        // cannot tell refunds from other income, so it is left out of
        // the totals entirely — never shown as "devueltos".
        val a = resolve("¿cuánto llevo en el viaje de La Graciosa?") as AssistantAnswer.Trip
        assertEquals("La Graciosa", a.name)
        assertEquals(38_500L, a.amounts["EUR"]!!.spentCents)
        assertEquals(2, a.count)
        val text = runBlocking {
            assistant.answer("¿cuánto llevo en el viaje de La Graciosa?", today)
        }
        assertTrue(!text.contains("devueltos"))
        assertTrue(text.contains("385,00 €"))
    }

    @Test
    fun `viaje se reconoce sin la palabra viaje`() {
        val a = resolve("cuanto llevo en la graciosa") as AssistantAnswer.Trip
        assertEquals(38_500L, a.amounts["EUR"]!!.spentCents)
    }

    @Test
    fun `viaje inexistente pide clarificacion con candidatos`() {
        val a = resolve("¿cuánto gasté en el viaje?")
        assertTrue(a is AssistantAnswer.Ambiguous)
        assertEquals(5, (a as AssistantAnswer.Ambiguous).candidates.size)
    }

    // ---- trip year balance ----

    @Test
    fun `balance anual filtra por fecha del movimiento no del viaje`() {
        // "Nieve" cruza el cambio de año: en 2024 solo Forfait (45,00)
        // y en 2025 solo Refugio (78,00) — aunque el viaje es uno solo.
        val a24 = resolve("balance de viajes de 2024") as AssistantAnswer.TripYear
        val nieve24 = a24.rows.first { it.tripName == "Nieve" }
        assertEquals(4_500L, nieve24.amounts["EUR"]!!.spentCents)
        assertEquals(1, nieve24.count)

        val a25 = resolve("¿cuál fue el balance de viajes en 2025?") as AssistantAnswer.TripYear
        val nieve25 = a25.rows.first { it.tripName == "Nieve" }
        assertEquals(7_800L, nieve25.amounts["EUR"]!!.spentCents)
        val graciosa = a25.rows.first { it.tripName == "La Graciosa" }
        assertEquals(38_500L, graciosa.amounts["EUR"]!!.spentCents)
        // 38 500 + 7 800 + 1 500 (Harrods EUR en Londres) — por moneda, nunca mezclado
        assertEquals(47_800L, a25.spentTotals["EUR"])
        assertEquals(5_000L, a25.spentTotals["GBP"])
    }

    @Test
    fun `balance anual sin movimientos lo dice`() {
        val a = resolve("balance de viajes 2023") as AssistantAnswer.TripYear
        assertTrue(a.rows.isEmpty())
        assertTrue(a.spentTotals.isEmpty())
    }

    // ---- multi-currency: amounts are never summed across currencies ----

    @Test
    fun `comercio multimoneda separa EUR y USD sin total combinado`() {
        val a = resolve("¿cuánto gasté en Duty Free?") as AssistantAnswer.Merchant
        assertEquals(6_000L, a.amounts["EUR"]!!.spentCents)
        assertEquals(4_500L, a.amounts["USD"]!!.spentCents)

        val text = runBlocking { assistant.answer("¿cuánto gasté en Duty Free?", today) }
        assertTrue(text.contains("EUR"))
        assertTrue(text.contains("USD"))
        assertTrue(text.contains("60,00 €") && text.contains("45,00 $"))
        // No misleading combined total (105,00 must not appear)
        assertTrue(!text.contains("105,00"))
    }

    @Test
    fun `viaje multimoneda separa gastado devueltos y neto por moneda`() {
        val a = resolve("cuánto llevo en el viaje de Londres") as AssistantAnswer.Trip
        assertEquals(5_000L, a.amounts["GBP"]!!.spentCents)
        assertEquals(0L, a.amounts["GBP"]!!.refundedCents)
        assertEquals(1_500L, a.amounts["EUR"]!!.spentCents)
        assertEquals(3, a.count)

        val text = runBlocking {
            assistant.answer("cuánto llevo en el viaje de Londres", today)
        }
        assertTrue(text.contains("GBP") && text.contains("EUR"))
        assertTrue(text.contains("£") && text.contains("€"))
    }

    @Test
    fun `balance anual multimoneda lista netos por moneda sin sumarlos`() {
        val a = resolve("balance de viajes de 2025") as AssistantAnswer.TripYear
        assertEquals(5_000L, a.spentTotals["GBP"])
        assertEquals(47_800L, a.spentTotals["EUR"])

        val text = runBlocking {
            assistant.answer("balance de viajes de 2025", today)
        }
        assertTrue(text.contains("478,00 €") && text.contains("50,00 £"))
        // Londres row keeps both currencies visible, unmixed
        assertTrue(text.contains("Londres"))
    }

    @Test
    fun `viajes sin año pide el año`() {
        val a = resolve("dame el balance de viajes")
        assertTrue(a is AssistantAnswer.AskYear)
    }

    // ---- unsupported / misc ----

    @Test
    fun `pregunta fuera de alcance responde localmente`() {
        assertTrue(resolve("¿merece la pena cambiar de banco?") is AssistantAnswer.Unsupported)
    }

    @Test
    fun `respuestas renderizan sin asteriscos sueltos`() {
        val text = runBlocking { assistant.answer("¿cuánto gasté en Mercadona?", today) }
        assertTrue(text.contains("156,80 €"))
        assertTrue(!text.contains("**Mercadona** **")) // no double-space markup breakage
    }

    // ---- ChatViewModel wiring: local answers reach UI state ----

    @Test
    fun `ChatViewModel responde localmente y nunca toca red`() {
        // Cero red is structural: ChatViewModel only holds LocalAssistant,
        // which only holds Room repositories — no API client is reachable.
        val vm = ChatViewModel(assistant)
        vm.send("¿cuánto gasté en Mercadona?")
        val last = awaitAnswer(vm)
        assertTrue(!last.isUser)
        assertTrue(last.text.contains("Mercadona"))
        assertTrue(last.text.contains("156,80 €"))
    }

    @Test
    fun `ChatViewModel responde tambien a lo no soportado sin red`() {
        val vm = ChatViewModel(assistant)
        vm.send("¿debería invertir en bolsa?")
        val last = awaitAnswer(vm)
        assertTrue(!last.isUser)
        assertTrue(last.text.isNotBlank())
    }

    /**
     * The answer coroutine hops between the main looper and Room's IO
     * dispatcher, so pump the main looper until it settles.
     */
    private fun awaitAnswer(vm: ChatViewModel): com.spentia.app.ui.chat.ChatMessage {
        repeat(200) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (!vm.uiState.value.isLoading &&
                vm.uiState.value.messages.last().isUser.not()
            ) {
                return vm.uiState.value.messages.last()
            }
            Thread.sleep(10)
        }
        throw AssertionError("ChatViewModel never answered")
    }

    @Test
    fun `normalize quita tildes y signos`() {
        assertEquals("cuanto gaste en mercadona", assistant.normalize("¿Cuánto GASTÉ en Mercadona?"))
    }
}
