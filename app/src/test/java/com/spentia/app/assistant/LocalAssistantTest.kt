package com.spentia.app.assistant

import androidx.room.Room
import org.robolectric.RuntimeEnvironment
import com.spentia.app.data.assistant.LocalAssistant
import com.spentia.app.data.assistant.LocalAssistant.AssistantAnswer
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ChargeState
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.FxRateEntity
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.TripRepository
import com.spentia.app.ui.chat.ChatViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            CategoryEntity(
                name = "Comida", icon = "🍽",
                colorHex = "#4CAF50", budgetCents = 800_00
            )
        )
        val catGasolina = db.categoryDao().insert(
            CategoryEntity(name = "Gasolina", icon = "⛽", colorHex = "#FF5722")
        )
        val catOcio = db.categoryDao().insert(
            CategoryEntity(name = "Ocio", icon = "🎮", colorHex = "#9C27B0")
        )
        val catSalud = db.categoryDao().insert(
            CategoryEntity(
                name = "Salud", icon = "💊",
                colorHex = "#03A9F4", budgetCents = 90_00
            )
        )
        // Name collision on purpose: a category AND a trip called
        // "Retiro" — the assistant must clarify, never pick silently.
        db.categoryDao().insert(
            CategoryEntity(name = "Retiro", icon = "🏖", colorHex = "#795548")
        )
        val catHogar = db.categoryDao().insert(
            CategoryEntity(
                name = "Hogar", icon = "🏠",
                colorHex = "#607D8B", budgetCents = 50_00
            )
        )
        val catLibros = db.categoryDao().insert(
            CategoryEntity(
                name = "Libros", icon = "📚",
                colorHex = "#8D6E63", budgetCents = 100_00
            )
        )
        val catRopa = db.categoryDao().insert(
            CategoryEntity(
                name = "Ropa", icon = "👕",
                colorHex = "#E91E63", budgetCents = 50_00
            )
        )
        val catTransporte = db.categoryDao().insert(
            CategoryEntity(
                name = "Transporte", icon = "🚌",
                colorHex = "#FF9800", budgetCents = 30_00
            )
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

        // ---- fixtures for the new intents (December 2025 = this month) ----
        listOf(
            // Gasolina: 75,00 in Dec + 30,00 in Nov for comparisons.
            expense("Repsol", 40_00, 2025, 12, 3).copy(categoryId = catGasolina),
            expense("Repsol", 35_00, 2025, 12, 7).copy(categoryId = catGasolina),
            expense("Repsol", 30_00, 2025, 11, 15).copy(categoryId = catGasolina),
            // Ocio: 20,00 spend − 5,00 reimbursement + pending/released
            // holds that must never count + a USD expense without rate.
            expense("Cine", 20_00, 2025, 12, 5).copy(categoryId = catOcio),
            expense("Reembolso Ana", 5_00, 2025, 12, 2,
                type = ExpenseType.REIMBURSEMENT).copy(categoryId = catOcio),
            expense("HoldAuth", 50_00, 2025, 12, 6)
                .copy(categoryId = catOcio, chargeState = ChargeState.PENDING),
            expense("ReleasedAuth", 60_00, 2025, 12, 6)
                .copy(categoryId = catOcio, chargeState = ChargeState.RELEASED),
            expense("DollarShop", 10_00, 2025, 12, 8, currency = "USD")
                .copy(categoryId = catOcio),
            expense("PoundShop", 20_00, 2025, 12, 9, currency = "GBP")
                .copy(categoryId = catOcio),
            expense("PoundPub", 42_50, 2025, 12, 5, currency = "GBP")
                .copy(categoryId = catOcio),
            // Salud: 85,00 spend − 5,00 refund = 80,00 net (~89% of a
            // 90,00 budget → near the limit).
            expense("Farmacia", 85_00, 2025, 12, 2).copy(categoryId = catSalud),
            expense("Farmacia", 5_00, 2025, 12, 4,
                type = ExpenseType.REFUND).copy(categoryId = catSalud),
            // Ordinary income — must never reduce spending.
            expense("Nómina", 200_000, 2025, 12, 1, type = ExpenseType.INCOME),
            // Merchant whose name contains the "Ocio" category — the
            // collision resolves through clarification.
            expense("Ocio Bar", 9_00, 2025, 12, 10),
            // Hogar: 45,00 known + a USD refund WITHOUT rate — the
            // missing offset can invalidate any crossing → the budget
            // verdict is undetermined (BudgetAlerts deferral).
            expense("Bazar", 45_00, 2025, 12, 9).copy(categoryId = catHogar),
            expense("Bazar", 10_00, 2025, 12, 9, currency = "USD",
                type = ExpenseType.REFUND).copy(categoryId = catHogar),
            // Libros: 20,00 known (20% of budget) + USD spend without
            // rate → the missing spend defers the verdict.
            expense("Librería", 20_00, 2025, 12, 9)
                .copy(categoryId = catLibros),
            expense("Librería", 30_00, 2025, 12, 9, currency = "USD")
                .copy(categoryId = catLibros),
            // Ropa: 45,00 known (90% of 50,00 — the 80% crossing is
            // certain) + USD spend without rate → verdict + partial.
            expense("Tienda", 45_00, 2025, 12, 9).copy(categoryId = catRopa),
            expense("Tienda", 30_00, 2025, 12, 9, currency = "USD")
                .copy(categoryId = catRopa),
            // Transporte: 35,00 known > 30,00 budget (certain excess)
            // + USD spend without rate → overspend is only a bound.
            expense("Bici", 35_00, 2025, 12, 9)
                .copy(categoryId = catTransporte),
            expense("Bici", 20_00, 2025, 12, 9, currency = "USD")
                .copy(categoryId = catTransporte),
            // Octubre: a single USD expense with no rate — a period
            // whose known total is zero but not empty.
            expense("DutyShop", 25_00, 2025, 10, 15, currency = "USD"),
            // La Graciosa extra movements in Nov/Dec so trip-scoped
            // comparisons have distinct spending per period.
            expense("Ferry", 20_00, 2025, 11, 20, tripId = tripGraciosa),
            expense("Ferry", 30_00, 2025, 12, 3, tripId = tripGraciosa)
        ).forEach { db.expenseDao().insert(it) }

        // ECB reference rates for the GBP fixtures: one pinned (final)
        // and one provisional — both still "estimates" per FX-01.
        db.fxRateDao().insertIfAbsent(
            listOf(
                FxRateEntity(
                    requestDate = "2025-12-09", effectiveDate = "2025-12-09",
                    base = "EUR", quote = "GBP", rateMicros = 850_000,
                    source = FxRateEntity.SOURCE_ECB, pinned = true, fetchedAt = 0L
                ),
                FxRateEntity(
                    requestDate = "2025-12-05", effectiveDate = "2025-12-05",
                    base = "EUR", quote = "GBP", rateMicros = 850_000,
                    source = FxRateEntity.SOURCE_ECB, pinned = false, fetchedAt = 0L
                )
            )
        )

        assistant = LocalAssistant(
            ExpenseRepository(db.expenseDao(), db),
            TripRepository(db, db.tripDao()),
            CategoryRepository(db, db.categoryDao()),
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
        // Cualquier redacción válida explica la ausencia sin cifras.
        assertTrue(text.contains("Mercadona"))
        assertTrue(text.contains("no", ignoreCase = true))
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
        assertTrue(text.contains("no tiene gastos", ignoreCase = true))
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
        assertEquals(43_500L, a.amounts["EUR"]!!.spentCents)
        assertEquals(4, a.count)
        val text = runBlocking {
            assistant.answer("¿cuánto llevo en el viaje de La Graciosa?", today)
        }
        assertTrue(!text.contains("devueltos"))
        assertTrue(text.contains("435,00 €"))
    }

    @Test
    fun `viaje se reconoce sin la palabra viaje`() {
        val a = resolve("cuanto llevo en la graciosa") as AssistantAnswer.Trip
        assertEquals(43_500L, a.amounts["EUR"]!!.spentCents)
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
        assertEquals(43_500L, graciosa.amounts["EUR"]!!.spentCents)
        // 43 500 + 7 800 + 1 500 (Harrods EUR en Londres) — por moneda, nunca mezclado
        assertEquals(52_800L, a25.spentTotals["EUR"])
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
        assertEquals(52_800L, a.spentTotals["EUR"])

        val text = runBlocking {
            assistant.answer("balance de viajes de 2025", today)
        }
        assertTrue(text.contains("528,00 €") && text.contains("50,00 £"))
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

    // ---- Session history: shared ViewModel state across destinations ----

    @Test
    fun `historial se conserva completo y en orden al releer el ViewModel`() {
        // Tab re-entry reads the SAME ViewModel: StateFlow replays the
        // full history to the new subscriber — greeting, question,
        // answer, in order.
        val vm = ChatViewModel(assistant)
        vm.send("¿cuánto gasté en Mercadona?")
        awaitAnswer(vm)
        val snapshot = vm.uiState.value.messages
        val reentered = vm.uiState.value.messages
        assertEquals(snapshot.size, reentered.size)
        assertEquals(snapshot.map { it.text }, reentered.map { it.text })
        assertFalse(reentered[0].isUser)          // greeting
        assertTrue(reentered[1].isUser)           // question
        assertFalse(reentered[2].isUser)          // answer
    }

    @Test
    fun `orden del historial alterna usuario y asistente`() {
        val vm = ChatViewModel(assistant)
        vm.send("¿cuánto gasté en Mercadona?")
        awaitAnswer(vm)
        vm.send("¿debería invertir en bolsa?")
        awaitAnswer(vm)
        val msgs = vm.uiState.value.messages
        assertEquals(5, msgs.size) // greeting + (user, answer) x2
        assertFalse(msgs[0].isUser)
        assertTrue(msgs[1].isUser)
        assertFalse(msgs[2].isUser)
        assertTrue(msgs[3].isUser)
        assertFalse(msgs[4].isUser)
    }

    @Test
    fun `historial solo en memoria y un ViewModel nuevo solo tiene el saludo`() {
        // Documented limit: the session lives in the ViewModel, so a
        // process death starts fresh — no persistence by design.
        val vm = ChatViewModel(assistant)
        vm.send("¿cuánto gasté en Mercadona?")
        awaitAnswer(vm)
        assertTrue(vm.uiState.value.messages.size > 1)
        val fresh = ChatViewModel(assistant)
        assertEquals(1, fresh.uiState.value.messages.size)
        assertFalse(fresh.uiState.value.messages[0].isUser)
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

    // ---- category totals ----

    @Test
    fun `categoria total en el mes actual`() {
        val a = resolve("¿cuánto gasté en la categoría gasolina este mes?")
            as AssistantAnswer.Category
        assertEquals("Gasolina", a.name)
        assertEquals(7_500L, a.amounts["EUR"]!!.spentCents)
        assertEquals(2, a.count)
        assertTrue(a.totals.complete)
    }

    @Test
    fun `categoria custom se resuelve como entidad`() {
        // "Salud" is a user-created category.
        val a = resolve("¿cuánto gasté en mi categoría Salud?")
            as AssistantAnswer.Category
        assertEquals("Salud", a.name)
        // 85,00 gasto − 5,00 devolución = 80,00 neto.
        assertEquals(8_500L, a.amounts["EUR"]!!.spentCents)
        assertEquals(5_00L, a.amounts["EUR"]!!.refundedCents)
        assertEquals(8_000L, a.totals.knownCents)
    }

    @Test
    fun `categoria en otro mes usa la ocurrencia mas reciente`() {
        val a = resolve("¿cuánto gasté en gasolina en noviembre?")
            as AssistantAnswer.Category
        assertEquals(3_000L, a.totals.knownCents)
    }

    @Test
    fun `colision categoria y comercio pide clarificacion`() {
        // "Ocio" is a category and "Ocio Bar" a merchant containing it.
        val a = resolve("¿cuánto gasté en ocio?")
        assertTrue(a is AssistantAnswer.Ambiguous)
        val c = (a as AssistantAnswer.Ambiguous).candidates.joinToString()
        assertTrue(c.contains("categoría") && c.contains("comercio"))
    }

    @Test
    fun `colision categoria y viaje pide clarificacion`() {
        // "Retiro" exists as both a category and a trip.
        val a = resolve("¿cuánto gasté en retiro?")
        assertTrue(a is AssistantAnswer.Ambiguous)
        val c = (a as AssistantAnswer.Ambiguous).candidates.joinToString()
        assertTrue(c.contains("categoría") && c.contains("viaje"))
    }

    @Test
    fun `la palabra categoria desambigua hacia la categoria`() {
        val a = resolve("¿cuánto gasté en la categoría ocio?")
            as AssistantAnswer.Category
        assertEquals("Ocio", a.name)
    }

    // ---- spending summaries and rankings ----

    @Test
    fun `resumen del mes con totales netos reintegros y media`() {
        val a = resolve("resúmeme mis gastos de diciembre") as AssistantAnswer.Summary
        assertEquals(22, a.movementCount)
        assertEquals(16, a.expenseCount)
        // 354,00 EUR + 73,53 EUR(GBP) netos; 90,00 USD sin tipo.
        assertEquals(42_753L, a.net.knownCents)
        assertEquals(5, a.net.missingCount)
        assertEquals(1_000L, a.offsets.knownCents)
        assertEquals(3_646L, a.averageCents)
        assertTrue(a.averagePartial)
        // Income (Nómina) and holds must never enter the base:
        val text = runBlocking {
            assistant.answer("resúmeme mis gastos de diciembre", today)
        }
        assertTrue(text.contains("427,53"))
        assertTrue(text.contains("sin tipo"))
    }

    @Test
    fun `resumen sin periodo usa el mes actual y lo dice`() {
        val a = resolve("¿cuánto gasté?") as AssistantAnswer.Summary
        assertTrue(a.periodLabel.contains("diciembre"))
    }

    @Test
    fun `categoria con mas gasto del mes`() {
        val a = resolve("¿en qué categoría gasté más este mes?")
            as AssistantAnswer.Ranking
        assertEquals("categoría", a.kind)
        assertEquals("Ocio", a.rows.first().name)
        // Ocio: 20,00 EUR − 5,00 + 23,53 + 50,00 (GBP) − USD sin tipo.
        assertEquals(8_853L, a.rows.first().totals.knownCents)
        assertEquals(1, a.rows.first().totals.missingCount)
    }

    @Test
    fun `top comercios con limite explicito`() {
        val a = resolve("¿cuáles son los 3 comercios donde más gasté este mes?")
            as AssistantAnswer.Ranking
        assertEquals("comercio", a.kind)
        assertEquals(3, a.rows.size)
        assertEquals("Farmacia", a.rows[0].name)
        assertEquals("Repsol", a.rows[1].name)
        assertEquals("PoundPub", a.rows[2].name)
    }

    // ---- period comparisons ----

    @Test
    fun `comparacion categoria este mes vs anterior`() {
        val a = resolve("¿gasté más en gasolina este mes o el anterior?")
            as AssistantAnswer.Compare
        assertEquals("gasto en Gasolina", a.subject)
        assertEquals(3_000L, a.first.totals.knownCents)
        assertEquals(7_500L, a.second.totals.knownCents)
        assertEquals(4_500L, a.diffCents)
        assertEquals(150.0, a.pctChange!!, 0.01)
        assertTrue(!a.partial)
    }

    @Test
    fun `comparacion meses explicitos`() {
        val a = resolve("compara mis gastos de noviembre y diciembre")
            as AssistantAnswer.Compare
        assertEquals("gasto total", a.subject)
        // Nov: Mercadona 46,30 + Repsol 30,00 + Ferry (viaje) 20,00.
        assertEquals(9_630L, a.first.totals.knownCents)
        assertEquals(42_753L, a.second.totals.knownCents)
        // Diciembre tiene un movimiento sin tipo → parcial, sin %.
        assertTrue(a.partial)
        assertEquals(null, a.pctChange)
    }

    @Test
    fun `comparacion con baseline cero no inventa porcentaje`() {
        // Octubre solo tiene un movimiento USD sin tipo: conocido 0.
        val a = resolve("compara mis gastos de octubre y diciembre")
            as AssistantAnswer.Compare
        assertEquals(0L, a.first.totals.knownCents)
        assertEquals(1, a.first.totals.missingCount)
        assertEquals(null, a.pctChange)
        val text = runBlocking {
            assistant.answer("compara mis gastos de octubre y diciembre", today)
        }
        assertTrue(!text.contains("%"))
        assertTrue(text.contains("sin tipo"))
    }

    // ---- budgets ----

    @Test
    fun `presupuesto restante de una categoria`() {
        val a = resolve("¿cuánto me queda de presupuesto en salud?")
            as AssistantAnswer.Budget
        assertEquals(9_000L, a.row.budgetCents)
        assertEquals(8_000L, a.row.net.knownCents)
        assertEquals(1_000L, a.row.remainingCents)
        assertTrue(a.row.nearLimit)
    }

    @Test
    fun `presupuestos superados listado honesto`() {
        // Solo Transporte supera con certeza (35,00 > 30,00); Hogar y
        // Libros quedan pendientes por tipos de cambio.
        val a = resolve("¿qué presupuestos he superado este mes?")
            as AssistantAnswer.BudgetOverview
        assertEquals(listOf("Transporte"), a.rows.map { it.name })
        assertEquals(2, a.pendingCount)
    }

    @Test
    fun `categorias cerca del limite`() {
        val a = resolve("¿qué categorías se acercan a su límite?")
            as AssistantAnswer.BudgetOverview
        // Ropa (90% conocido, cruce cierto aunque parcial) y Salud
        // (89%); Hogar y Libros quedan pendientes, no en la lista.
        assertEquals(listOf("Ropa", "Salud"), a.rows.map { it.name })
        assertEquals(2, a.pendingCount)
    }

    @Test
    fun `categoria sin presupuesto lo explica`() {
        val a = resolve("¿cuánto me queda de presupuesto en gasolina?")
        assertTrue(a is AssistantAnswer.Clarify)
        assertTrue((a as AssistantAnswer.Clarify).message.contains("no tiene presupuesto"))
    }

    // ---- financial integrity ----

    @Test
    fun `retenciones pendientes y liberadas no cuentan`() {
        // HoldAuth 50,00 (PENDING) y ReleasedAuth 60,00 (RELEASED) en
        // Ocio: el neto de Ocio los ignora completamente.
        val a = resolve("¿cuánto gasté en la categoría ocio?")
            as AssistantAnswer.Category
        assertEquals(8_853L, a.totals.knownCents)
    }

    @Test
    fun `ingreso ordinario nunca rebaja el gasto`() {
        // Nómina 2.000,00 INCOME en diciembre no reduce ningún total.
        val a = resolve("resúmeme mis gastos de diciembre") as AssistantAnswer.Summary
        assertEquals(42_753L, a.net.knownCents)
        assertEquals(5, a.net.missingCount) // los USD sin tipo
    }

    @Test
    fun `conversion parcial nunca se presenta completa`() {
        val text = runBlocking {
            assistant.answer("¿cuánto gasté en la categoría ocio?", today)
        }
        // La línea EUR lleva ≈ (referencia BCE) y el "sin tipo" honesto.
        assertTrue(text.contains("≈"))
        assertTrue(text.contains("sin tipo") || text.contains("sin tipo de cambio"))
    }

    @Test
    fun `multiples divisas en categoria no se suman entre si`() {
        val a = resolve("¿cuánto gasté en la categoría ocio?")
            as AssistantAnswer.Category
        assertEquals(1_000L, a.amounts["USD"]!!.spentCents)
        assertEquals(6_250L, a.amounts["GBP"]!!.spentCents)
        assertEquals(2_000L, a.amounts["EUR"]!!.spentCents)
    }

    @Test
    fun `pregunta de gasto sin entidad usa resumen no historial completo`() {
        // "¿cuánto gasté?" no se interpreta como todo el historial:
        // responde el mes actual y lo etiqueta.
        val a = resolve("¿cuánto llevo gastado?") as AssistantAnswer.Summary
        assertTrue(a.periodLabel.contains("diciembre"))
    }

    // ---- FX integrity: missing rates are never silently skipped ----

    @Test
    fun `comercio con divisa sin tipo marca el faltante`() {
        // Duty Free: EUR 60,00 + USD 45,00 sin tipo — el equivalente
        // EUR nunca se presenta como total completo.
        val a = resolve("¿cuánto gasté en Duty Free?") as AssistantAnswer.Merchant
        assertEquals(1, a.totals.missingCount)
        val text = runBlocking {
            assistant.answer("¿cuánto gasté en Duty Free?", today)
        }
        assertTrue(text.contains("sin tipo"))
        assertTrue(!text.contains("105,00"))
    }

    @Test
    fun `viaje con divisa sin tipo marca el faltante`() {
        // Londres: GBP 50,00 (Oyster+Pub) sin tipo + EUR 15,00.
        val a = resolve("cuánto llevo en el viaje de Londres") as AssistantAnswer.Trip
        assertEquals(2, a.totals.missingCount)
        val text = runBlocking {
            assistant.answer("cuánto llevo en el viaje de Londres", today)
        }
        assertTrue(text.contains("sin tipo"))
    }

    // ---- budget integrity: BudgetAlerts asymmetric deferral ----

    @Test
    fun `presupuesto con reintegro sin tipo no afirma el restante`() {
        // Hogar: 45,00 conocidos (90%) + devolución USD sin tipo que
        // puede invalidar el cruce → ningún veredicto definitivo.
        val a = resolve("¿cuánto me queda de presupuesto en hogar?")
            as AssistantAnswer.Budget
        assertTrue(a.row.undetermined)
        val text = runBlocking {
            assistant.answer("¿cuánto me queda de presupuesto en hogar?", today)
        }
        assertTrue(!text.contains("quedan"))
        assertTrue(text.contains("no puedo confirmar"))
    }

    @Test
    fun `presupuesto con gasto sin tipo bajo umbral difiere el veredicto`() {
        // Libros: 20,00 conocidos (20%) + gasto USD sin tipo → el
        // pendiente puede cruzar el umbral → sin veredicto.
        val a = resolve("¿cuánto me queda de presupuesto en libros?")
            as AssistantAnswer.Budget
        assertTrue(a.row.undetermined)
    }

    @Test
    fun `presupuesto con cruce cierto se afirma pero se marca parcial`() {
        // Ropa: 45,00 conocidos (90% de 50,00 → cruce del 80% cierto)
        // + gasto USD sin tipo → el restante es solo una COTA.
        val a = resolve("¿cuánto me queda de presupuesto en ropa?")
            as AssistantAnswer.Budget
        assertTrue(!a.row.undetermined)
        assertTrue(a.row.nearLimit)
        val text = runBlocking {
            assistant.answer("¿cuánto me queda de presupuesto en ropa?", today)
        }
        assertTrue(text.contains("como máximo"))
        assertTrue(text.contains("parcial"))
    }

    @Test
    fun `presupuesto excedido con gasto sin tipo es solo una cota`() {
        // Transporte: 35,00 conocidos > 30,00 → el exceso cierto es
        // ≥5,00; el gasto USD sin tipo solo puede aumentarlo.
        val a = resolve("¿cuánto me queda de presupuesto en transporte?")
            as AssistantAnswer.Budget
        assertTrue(!a.row.undetermined)
        assertTrue(a.row.exceeded)
        assertTrue(a.row.partial)
        val text = runBlocking {
            assistant.answer(
                "¿cuánto me queda de presupuesto en transporte?", today
            )
        }
        assertTrue(text.contains("al menos"))
        assertTrue(!text.contains("quedan"))
    }

    @Test
    fun `presupuesto anual pide un mes concreto`() {
        // Los presupuestos son mensuales: nunca se compara el gasto
        // anual contra un presupuesto mensual.
        val a = resolve("¿cuánto me queda de presupuesto este año?")
        assertTrue(a is AssistantAnswer.Clarify)
        val b = resolve("¿qué presupuestos he superado este año?")
        assertTrue(b is AssistantAnswer.Clarify)
    }

    @Test
    fun `comparacion parcial no afirma direccion de la diferencia`() {
        // Diciembre tiene USD sin tipo: la diferencia conocida se
        // muestra como tal, nunca "solo puede ser mayor".
        val text = runBlocking {
            assistant.answer("compara mis gastos de noviembre y diciembre", today)
        }
        assertTrue(text.contains("Diferencia conocida"))
        assertTrue(text.contains("cualquier dirección"))
        assertTrue(!text.contains("puede ser mayor"))
    }

    // ---- period interpretation ----

    @Test
    fun `comparacion conserva el año de cada mes`() {
        val a = resolve("compara diciembre 2025 y enero 2026")
            as AssistantAnswer.Compare
        assertEquals("en diciembre de 2025", a.first.label)
        assertEquals("en enero de 2026", a.second.label)
        // Enero 2026 es futuro respecto a today (10-dic-2025): cero.
        assertEquals(0L, a.second.totals.knownCents)
    }

    @Test
    fun `mes sin año cuando otro lo tiene pide clarificacion`() {
        val a = resolve("compara diciembre 2025 y enero")
        assertTrue(a is AssistantAnswer.Clarify)
    }

    @Test
    fun `año final compartido aplica a toda la enumeracion`() {
        val a = resolve("compara enero y febrero de 2025")
            as AssistantAnswer.Compare
        assertEquals("en enero de 2025", a.first.label)
        assertEquals("en febrero de 2025", a.second.label)
    }

    @Test
    fun `viaje nombrado respeta el periodo pedido`() {
        // La Graciosa acumula 435,00 en total pero solo 30,00 en
        // diciembre — el filtro de periodo aísla el mes pedido.
        val a = resolve("¿cuánto gasté en el viaje de La Graciosa este mes?")
            as AssistantAnswer.Trip
        assertEquals(1, a.count)
        assertEquals(3_000L, a.amounts["EUR"]!!.spentCents)
        assertEquals("en diciembre de 2025", a.periodLabel)
        val text = runBlocking {
            assistant.answer(
                "¿cuánto gasté en el viaje de La Graciosa este mes?", today
            )
        }
        assertTrue(text.contains("30,00 €"))
        assertTrue(!text.contains("435,00"))
    }

    // ---- rankings: missing conversions warn about order ----

    @Test
    fun `ranking con conversiones pendientes advierte el orden parcial`() {
        val a = resolve("¿cuáles son los 3 comercios donde más gasté este mes?")
            as AssistantAnswer.Ranking
        assertTrue(a.partial)
        val text = runBlocking {
            assistant.answer(
                "¿cuáles son los 3 comercios donde más gasté este mes?", today
            )
        }
        assertTrue(text.contains("orden parcial") || text.contains("sin tipo"))
    }

    // ---- relative periods ----

    @Test
    fun `mes anterior se interpreta como noviembre no todo el historial`() {
        val a = resolve("¿cuánto gasté en gasolina el mes anterior?")
            as AssistantAnswer.Category
        assertEquals("en noviembre de 2025", a.periodLabel)
        assertEquals(3_000L, a.totals.knownCents)
    }

    @Test
    fun `ano anterior se interpreta como el año previo`() {
        val a = resolve("¿cuánto gasté en mercadona el año anterior?")
            as AssistantAnswer.Merchant
        assertEquals(0, a.count)
        assertTrue(a.periodLabel.contains("2024"))
    }

    @Test
    fun `presupuesto del mes anterior evalua ese mes`() {
        val a = resolve("¿cuánto me queda de presupuesto en salud el mes anterior?")
            as AssistantAnswer.Budget
        assertEquals("en noviembre de 2025", a.periodLabel)
        // Salud no tiene movimientos en noviembre → queda todo.
        assertEquals(9_000L, a.row.remainingCents)
    }

    // ---- comparison subjects ----

    @Test
    fun `comparacion con viaje como sujeto filtra por tripId`() {
        // La Graciosa: 20,00 en noviembre vs 30,00 en diciembre —
        // nunca el gasto global de esos meses.
        val a = resolve(
            "compara mis gastos en el viaje de La Graciosa en noviembre y diciembre"
        ) as AssistantAnswer.Compare
        assertTrue(a.subject.contains("viaje"))
        assertEquals(2_000L, a.first.totals.knownCents)
        assertEquals(3_000L, a.second.totals.knownCents)
        assertEquals(1_000L, a.diffCents)
        assertEquals(50.0, a.pctChange!!, 0.01)
    }

    @Test
    fun `comparacion con sujeto desconocido no se vuelve global`() {
        // "zara" no existe: no se sustituye por el gasto total.
        val a = resolve("compara mis gastos en zara en noviembre y diciembre")
        assertTrue(
            a is AssistantAnswer.NotFound || a is AssistantAnswer.Clarify
        )
    }

    @Test
    fun `comparacion con sujeto ambiguo pide clarificacion`() {
        // "Ocio" es categoría y a la vez el comercio "Ocio Bar".
        val a = resolve("compara mis gastos en ocio este mes y el anterior")
        assertTrue(a is AssistantAnswer.Ambiguous)
    }

    // ---- "el anterior" resolves against its period context ----

    @Test
    fun `este ano y el anterior comparan el año actual contra el previo`() {
        // Nieve cruza el año: Forfait 45,00 en dic-2024, Refugio
        // 78,00 en ene-2025 — totales distintos por lado.
        val a = resolve(
            "compara mis gastos en el viaje de Nieve de este año y el anterior"
        ) as AssistantAnswer.Compare
        assertEquals("en 2024", a.first.label)
        assertEquals("en 2025", a.second.label)
        assertEquals(4_500L, a.first.totals.knownCents)
        assertEquals(7_800L, a.second.totals.knownCents)
        assertEquals(3_300L, a.diffCents)
    }

    @Test
    fun `este mes y el anterior siguen siendo meses`() {
        // Gasolina: 30,00 en nov-2025 y 75,00 en dic-2025.
        val a = resolve(
            "compara mis gastos en gasolina de este mes y el anterior"
        ) as AssistantAnswer.Compare
        assertEquals("en noviembre de 2025", a.first.label)
        assertEquals("en diciembre de 2025", a.second.label)
        assertEquals(30_00L, a.first.totals.knownCents)
        assertEquals(75_00L, a.second.totals.knownCents)
    }

    @Test
    fun `ano explicito y el anterior resuelven el año previo a ese`() {
        // "el anterior" se ancla a 2024 → 2023, no al año pasado.
        val a = resolve("compara mis gastos de 2024 y el anterior")
            as AssistantAnswer.Compare
        assertEquals("en 2023", a.first.label)
        assertEquals("en 2024", a.second.label)
        assertEquals(0L, a.first.totals.knownCents)
        assertEquals(36_320L, a.second.totals.knownCents)
    }

    @Test
    fun `el anterior sin periodo de referencia pide clarificacion`() {
        assertTrue(resolve("¿cuánto gasté el anterior?")
            is AssistantAnswer.Clarify)
        assertTrue(resolve("compara mis gastos del anterior")
            is AssistantAnswer.Clarify)
    }

    // ---- typo tolerance (determinista, solo sin ambigüedad) ----

    @Test
    fun `errata en el comercio se resuelve mostrando la correccion`() {
        val a = resolve("cuanto gaste en mercadna") as AssistantAnswer.Merchant
        assertEquals("Mercadona", a.name)
        assertEquals("mercadna", a.correctedFrom)

        val text = runBlocking { assistant.answer("cuanto gaste en mercadna", today) }
        assertTrue(text.contains("**Mercadona**"))
        // La corrección es visible — nunca una reescritura silenciosa.
        assertTrue(text.contains("«mercadna»"))
        assertTrue(text.contains("156,80 €"))
    }

    @Test
    fun `errata en el mes resuelve ese mes`() {
        val a = resolve("resumeme mis gastos de noviemvre") as AssistantAnswer.Summary
        assertTrue(a.periodLabel.contains("noviembre"))
    }

    @Test
    fun `erratas en palabras clave mantienen el intent`() {
        // "cuabto" ~ "cuanto", "gaset" ~ "gaste": el comercio sigue
        // resolviéndose por coincidencia exacta del nombre.
        val a = resolve("cuabto gaset en mercadona") as AssistantAnswer.Merchant
        assertEquals("Mercadona", a.name)
    }

    @Test
    fun `nombre de comercio exacto no se interpreta como errata de intencion`() = runBlocking {
        // "rubio" está a 1 edición de "subio" (palabra de comparación):
        // un nombre real de comercio nunca es candidato de errata de
        // intención — la pregunta de gasto resuelve a Merchant.
        db.expenseDao().insert(expense("Rubio", 18_00, 2025, 12, 5))
        val a = resolve("¿cuánto gasté en Rubio?") as AssistantAnswer.Merchant
        assertEquals("Rubio", a.name)
        assertEquals(18_00L, a.amounts["EUR"]!!.spentCents)
        assertEquals(null, a.correctedFrom)
    }

    @Test
    fun `nombre de viaje exacto no se interpreta como errata de intencion`() = runBlocking {
        // "baja" está a 1 edición de "bajo" (comparación): el viaje
        // resuelve a Trip, nunca a una comparación.
        val tripBaja = db.tripDao().insert(
            TripEntity(
                name = "Baja",
                startDate = ts(2025, 3, 1),
                endDate = ts(2025, 3, 5)
            )
        )
        db.expenseDao().insert(
            expense("Hotel", 50_00, 2025, 12, 4, tripId = tripBaja)
        )
        val a = resolve("cuánto llevo en el viaje de Baja") as AssistantAnswer.Trip
        assertEquals("Baja", a.name)
        assertEquals(50_00L, a.amounts["EUR"]!!.spentCents)
    }

    @Test
    fun `categoria cuyo nombre contiene palabra de comparacion no se confunde`() = runBlocking {
        // "trabajo" contiene "bajo" (palabra de comparación) como
        // subcadena: un nombre de entidad nunca dispara una intención
        // literal — la pregunta resuelve a Category, nunca a Compare.
        val catTrabajo = db.categoryDao().insert(
            CategoryEntity(name = "Trabajo", icon = "💼", colorHex = "#607D8B")
        )
        db.expenseDao().insert(
            expense("Taxi", 22_00, 2025, 12, 6).copy(categoryId = catTrabajo)
        )
        db.expenseDao().insert(
            expense("Taxi", 10_00, 2025, 11, 3).copy(categoryId = catTrabajo)
        )
        val a = resolve("¿cuánto gasté en Trabajo?") as AssistantAnswer.Category
        assertEquals("Trabajo", a.name)
        assertEquals(32_00L, a.amounts["EUR"]!!.spentCents)
        assertEquals(2, a.count)
        assertEquals("en todo tu historial", a.periodLabel)
    }

    @Test
    fun `intencion de comparacion literal como palabra independiente sigue resolviendo`() {
        // "compara" escrito literalmente como token propio sí expresa
        // la intención — la detección literal se conserva.
        val a = resolve("compara mis gastos este mes y el anterior")
        assertTrue(a is AssistantAnswer.Compare)
    }

    @Test
    fun `categoria llamada Mayo no se confunde con el mes`() = runBlocking {
        // "Mayo" como nombre de entidad no es un filtro temporal:
        // el total es todo el historial de la categoría.
        val catMayo = db.categoryDao().insert(
            CategoryEntity(name = "Mayo", icon = "🌷", colorHex = "#E91E63")
        )
        db.expenseDao().insert(
            expense("Flor", 30_00, 2025, 5, 10).copy(categoryId = catMayo)
        )
        db.expenseDao().insert(
            expense("Flor", 20_00, 2025, 6, 10).copy(categoryId = catMayo)
        )
        val a = resolve("¿cuánto gasté en la categoría Mayo?") as AssistantAnswer.Category
        assertEquals("Mayo", a.name)
        assertEquals(50_00L, a.amounts["EUR"]!!.spentCents)
        assertEquals(2, a.count)
        assertEquals("en todo tu historial", a.periodLabel)
    }

    @Test
    fun `mes sin marcador no se reclama por una categoria llamada Mayo`() = runBlocking {
        // La categoría "Mayo" existe, pero la pregunta no la marca —
        // "mayo" es el mes y la respuesta es el resumen del periodo.
        val catMayo = db.categoryDao().insert(
            CategoryEntity(name = "Mayo", icon = "🌷", colorHex = "#E91E63")
        )
        val baseline = resolve("¿cuánto gasté en mayo?") as AssistantAnswer.Summary
        db.expenseDao().insert(
            expense("Flor", 30_00, 2025, 5, 10).copy(categoryId = catMayo)
        )
        db.expenseDao().insert(
            expense("Flor", 20_00, 2025, 6, 10).copy(categoryId = catMayo)
        )
        val a = resolve("¿cuánto gasté en mayo?") as AssistantAnswer.Summary
        assertTrue(a.periodLabel.contains("mayo"))
        // Differential: the mayo movement adds its 30 € and one movement;
        // the june movement (20 €) contributes nothing — the answer is the
        // mayo period, not the whole "Mayo" category.
        assertEquals(baseline.net.knownCents + 30_00L, a.net.knownCents)
        assertEquals(baseline.expenseCount + 1, a.expenseCount)
        assertEquals(baseline.movementCount + 1, a.movementCount)
    }

    @Test
    fun `periodo mencionado aparte de la entidad Mayo si se aplica`() = runBlocking {
        // La mención de junio es independiente del nombre de la
        // categoría — sí filtra el periodo.
        val catMayo = db.categoryDao().insert(
            CategoryEntity(name = "Mayo", icon = "🌷", colorHex = "#E91E63")
        )
        db.expenseDao().insert(
            expense("Flor", 30_00, 2025, 5, 10).copy(categoryId = catMayo)
        )
        db.expenseDao().insert(
            expense("Flor", 20_00, 2025, 6, 10).copy(categoryId = catMayo)
        )
        val a = resolve("¿cuánto gasté en la categoría Mayo en junio?") as AssistantAnswer.Category
        assertEquals("Mayo", a.name)
        assertEquals(20_00L, a.amounts["EUR"]!!.spentCents)
        assertEquals(1, a.count)
        assertTrue(a.periodLabel.contains("junio"))
    }

    @Test
    fun `categoria que comparte token con intencion no bloquea la comparacion`() = runBlocking {
        // Existe una categoría llamada "Bajo", pero el "bajó" de la
        // pregunta es la intención de comparación — una palabra de
        // intención independiente funciona aunque otra entidad
        // comparta el token. La comparación filtra Comida.
        db.categoryDao().insert(
            CategoryEntity(name = "Bajo", icon = "📉", colorHex = "#795548")
        )
        val catComida = db.categoryDao().insert(
            CategoryEntity(name = "Comida", icon = "🍔", colorHex = "#FF9800")
        )
        db.expenseDao().insert(
            expense("Bar", 40_00, 2025, 12, 5).copy(categoryId = catComida)
        )
        db.expenseDao().insert(
            expense("Bar", 30_00, 2025, 11, 5).copy(categoryId = catComida)
        )
        val a = resolve("¿bajó el gasto en la categoría Comida este mes?")
        assertTrue(a is AssistantAnswer.Compare)
        assertEquals("gasto en Comida", (a as AssistantAnswer.Compare).subject)
    }

    @Test
    fun `mencion marcada de categoria con nombre de intencion resuelve a la categoria`() = runBlocking {
        // "la categoría Bajo" marca explícitamente la entidad — la
        // mención resuelve a Category aunque "bajo" sea vocabulario
        // de comparación.
        val catBajo = db.categoryDao().insert(
            CategoryEntity(name = "Bajo", icon = "📉", colorHex = "#795548")
        )
        db.expenseDao().insert(
            expense("Ticket", 15_00, 2025, 12, 7).copy(categoryId = catBajo)
        )
        val a = resolve("¿cuánto gasté en la categoría Bajo?") as AssistantAnswer.Category
        assertEquals("Bajo", a.name)
        assertEquals(15_00L, a.amounts["EUR"]!!.spentCents)
        assertEquals("en todo tu historial", a.periodLabel)
    }

    @Test
    fun `errata en palabra de intencion sigue resolviendo el ranking`() {
        // "comerco" ~ "comercio" a 1 edición: no es nombre de entidad,
        // así que la tolerancia a erratas de intención se conserva —
        // la pregunta resuelve al ranking de comercios.
        val a = resolve("top 3 comerco con mas gasto")
        assertTrue(a is AssistantAnswer.Ranking)
        assertEquals("comercio", (a as AssistantAnswer.Ranking).kind)
    }

    @Test
    fun `errata con colision entre tipos sigue pidiendo aclaracion`() {
        // "retyro" ~ "Retiro": existe como categoría Y como viaje —
        // dos candidatos → aclaración, nunca una elección silenciosa.
        val a = resolve("cuanto gaste en retyro")
        assertTrue(a is AssistantAnswer.Ambiguous)
    }

    @Test
    fun `mayor no se confunde con el mes de mayo`() {
        // "mayor" está a distancia 1 de "mayo" pero es vocabulario del
        // ranking — nunca se reinterpreta como el mes.
        val a = resolve("que categoria tiene mayor gasto")
        assertTrue(a is AssistantAnswer.Ranking)
        assertEquals("en diciembre de 2025", (a as AssistantAnswer.Ranking).periodLabel)
    }

    @Test
    fun `errata sin candidato sigue siendo no encontrado`() {
        val a = resolve("cuanto gaste en xyzquop")
        assertTrue(a is AssistantAnswer.NotFound)
    }

    @Test
    fun `sugerencias de notfound no se etiquetan como solo comercios`() = runBlocking {
        // La lista de candidatos mezcla comercios, categorías y viajes —
        // la etiqueta no puede llamarlos solo "Comercios registrados".
        val a = resolve("cuanto gaste en xyzquop") as AssistantAnswer.NotFound
        val text = assistant.answer("cuanto gaste en xyzquop", today)
        assertTrue(a.candidates.isNotEmpty())
        assertTrue(text.contains("Sugerencias:"))
        assertFalse(text.contains("Comercios registrados"))
    }

    @Test
    fun `el asistente no tiene ninguna dependencia de red`() {
        // Garantía estructural: el asistente solo recibe repositorios
        // Room — ningún cliente remoto puede colarse por inyección.
        val paramTypes = LocalAssistant::class.java.constructors
            .flatMap { it.parameterTypes.toList() }
        assertTrue(paramTypes.isNotEmpty())
        assertTrue(paramTypes.all { it.name.contains(".repository.") })
        assertTrue(
            LocalAssistant::class.java.declaredFields.none {
                it.type.`package`?.name?.contains("remote") == true
            }
        )
    }
}
