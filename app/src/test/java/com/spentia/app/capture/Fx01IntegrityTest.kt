package com.spentia.app.capture

import androidx.room.Room
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ChargeState
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.money.FxDates
import com.spentia.app.data.parser.NotificationParser
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.FxRateRepository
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
 * FX-01 integrity suite — the acceptance-matrix scenarios that need
 * the real capture path: admission → classification → persistence on
 * an in-memory Room database with fully synthetic notification texts.
 * Covers the FX-69e..j end-to-end flows, contextual Bizum rules,
 * replay protection, the hold-detach lifecycle (FX-79..84) and the
 * FX pinning lifecycle of FxRateRepository.
 */
@RunWith(RobolectricTestRunner::class)
class Fx01IntegrityTest {

    private lateinit var db: SpentIADatabase
    private val bank = "es.banco.test"

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(), SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
        db.categoryDao().insertAll(
            listOf(
                CategoryEntity(1, "Restaurantes", "restaurant", "#FF0000"),
                CategoryEntity(2, "Transporte", "car", "#00FF00"),
                CategoryEntity(3, "Viajes", "flight", "#0000FF"),
                CategoryEntity(4, "Compra", "cart", "#FF00FF")
            )
        )
    }

    @After
    fun tearDown() = db.close()

    private suspend fun capture(text: String, pkg: String = bank,
                                postTime: Long? = null, sbnKey: String? = null) =
        PaymentCapture.process(
            db, pkg, null, text, sbnKey = sbnKey, postTime = postTime
        )

    private suspend fun onlyExpense(): ExpenseEntity =
        db.expenseDao().getAll().single()

    // ---------- FX-69e..j: refund flows end-to-end ----------

    @Test
    fun `completed refund admitted and stored as REFUND`() = runBlocking {
        val r = capture("Te hemos devuelto 30,00 €")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(ExpenseType.REFUND, onlyExpense().type)
        assertEquals(3_000L, onlyExpense().amountCents)
    }

    @Test
    fun `completed reimbursement form stored as REFUND`() = runBlocking {
        capture("Te hemos reembolsado 30,00 €")
        assertEquals(ExpenseType.REFUND, onlyExpense().type)
        capture("Reembolso de 10,00 € realizado", postTime = 1_000L)
        val all = db.expenseDao().getAll()
        assertEquals(2, all.size)
        assertTrue(all.all { it.type == ExpenseType.REFUND })
    }

    @Test
    fun `pending refund request creates no movement`() = runBlocking {
        val r = capture("Solicitud de devolución: 30,00 €")
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        assertTrue(db.expenseDao().getAll().isEmpty())
    }

    @Test
    fun `future refund announcement creates no movement`() = runBlocking {
        val r = capture("Te devolveremos 30,00 €")
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        assertTrue(db.expenseDao().getAll().isEmpty())
    }

    @Test
    fun `outgoing return-related charge stays EXPENSE`() = runBlocking {
        val r = capture("Has pagado 5,00 € por gastos de devolución")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(ExpenseType.EXPENSE, onlyExpense().type)
    }

    @Test
    fun `te devolvemos alone never establishes a refund`() = runBlocking {
        // Future/unbounded promise: no movement at all.
        val r = capture("Te devolvemos el importe de tu pedido, 30,00 €")
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        assertTrue(db.expenseDao().getAll().isEmpty())
    }

    // ---------- Audit r3: completed request/fee vs credited refund ----------

    @Test
    fun `completed refund requests create no movement`() = runBlocking {
        // "Solicitud realizada" proves the REQUEST was submitted — never
        // that money was credited. Full path: admission → classify →
        // capture result → persisted rows.
        listOf(
            "Solicitud de 30,00 € de devolución realizada",
            "Solicitud para devolución realizada por 30,00 €",
            "Solicitud de reembolso de 30,00 €",
            "Reembolso pendiente de 30,00 €",
            "Tu reembolso de 30,00 € será procesado",
            "Your refund has been requested for 30.00 EUR"
        ).forEachIndexed { i, text ->
            val r = capture(text, postTime = i.toLong())
            assertTrue(
                "must not create a movement: $text",
                r is PaymentCapture.CaptureResult.Discarded
            )
        }
        assertTrue(db.expenseDao().getAll().isEmpty())
    }

    @Test
    fun `paid refund fee with completed wording stays EXPENSE`() = runBlocking {
        // Explicit outgoing evidence + fee context veto the refund
        // reading even when the text says "devolución realizados".
        val r = capture("Has pagado 5,00 € por gastos de devolución realizados")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(ExpenseType.EXPENSE, onlyExpense().type)
    }

    @Test
    fun `fee-only refund charge stays EXPENSE not INCOME`() = runBlocking {
        // "devolución" alone must not pull a charge into INCOME.
        val r = capture("Gastos de devolución: 5,00 €")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(ExpenseType.EXPENSE, onlyExpense().type)
    }

    @Test
    fun `solicitud does not veto a real credited refund`() = runBlocking {
        // No global "solicitud" ban: reliable completed evidence wins.
        val r = capture(
            "Solicitud registrada. Te hemos devuelto 30,00 € en tu cuenta"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(ExpenseType.REFUND, onlyExpense().type)
    }

    // ---------- Audit r4: negation and paid-for contexts ----------

    @Test
    fun `negated completed refund creates no movement`() = runBlocking {
        // "Aún NO te hemos devuelto" — la negación se aplica a la
        // forma completada: jamás prueba dinero acreditado.
        listOf(
            "Aún no te hemos devuelto 30,00 €",
            "Todavía no te hemos reembolsado 30,00 €",
            "No te hemos devuelto 30,00 €",
            "No  te hemos devuelto 30,00 €", // dos espacios (audit r4b)
            "We haven't refunded you 30.00 EUR"
        ).forEachIndexed { i, text ->
            val r = capture(text, postTime = i.toLong())
            assertTrue(
                "must not create a movement: $text",
                r is PaymentCapture.CaptureResult.Discarded
            )
        }
        assertTrue(db.expenseDao().getAll().isEmpty())
    }

    @Test
    fun `negation is clause-scoped not global`() = runBlocking {
        // La negación veta SU cláusula, no toda la notificación: una
        // devolución realmente abonada en otra cláusula se captura.
        val r = capture(
            "Aún no procesada tu reclamación, pero te hemos devuelto 30,00 €"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(ExpenseType.REFUND, onlyExpense().type)
    }

    @Test
    fun `paid-for completed refund stays EXPENSE`() = runBlocking {
        // "Has pagado ... por la devolución realizada": evidencia
        // saliente explícita — la forma perfectiva describe lo pagado,
        // no un abono recibido.
        val r = capture("Has pagado 5,00 € por la devolución realizada")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(ExpenseType.EXPENSE, onlyExpense().type)
    }

    // ---------- Contextual Bizum reimbursements ----------

    @Test
    fun `bizum mi parte de la cena becomes REIMBURSEMENT with category`() = runBlocking {
        capture("Has recibido un Bizum de Ana: mi parte de la cena 30,00 €")
        val e = onlyExpense()
        assertEquals(ExpenseType.REIMBURSEMENT, e.type)
        assertEquals(1L, e.categoryId) // Restaurantes
    }

    @Test
    fun `bizum contextual variants resolve their categories`() = runBlocking {
        capture("Bizum recibido de Luis: para la cena 30,00 €", postTime = 1L)
        capture("Bizum recibido de Luis: lo de la gasolina 30,00 €", postTime = 2L)
        capture("Bizum recibido de Luis: mi parte del hotel 60,00 €", postTime = 3L)
        capture("Bizum recibido de Luis: para la compra del supermercado 40,00 €", postTime = 4L)
        val all = db.expenseDao().getAll()
        assertEquals(4, all.size)
        assertTrue(all.all { it.type == ExpenseType.REIMBURSEMENT })
        assertEquals(setOf(1L, 2L, 3L, 4L), all.map { it.categoryId }.toSet())
    }

    @Test
    fun `gift work and ambiguous bizum stay INCOME`() = runBlocking {
        capture("Has recibido un Bizum de Ana: feliz cumpleaños 30,00 €", postTime = 1L)
        capture("Bizum recibido de Cliente: trabajo freelance 300,00 €", postTime = 2L)
        capture("Has recibido un Bizum de 30,00 €", postTime = 3L)
        // Marker without spending context → conservative INCOME.
        capture("Bizum recibido de Ana: mi parte 30,00 €", postTime = 4L)
        val all = db.expenseDao().getAll()
        assertEquals(4, all.size)
        assertTrue(all.all { it.type == ExpenseType.INCOME })
    }

    @Test
    fun `generic abono is income, not a commercial refund`() = runBlocking {
        capture("Abono de 30,00 € en tu cuenta")
        assertEquals(ExpenseType.INCOME, onlyExpense().type)
    }

    // ---------- Audit r1: confirmed classification cases ----------

    @Test
    fun `English refund request creates no movement`() = runBlocking {
        // Pending request — never a financial movement.
        val r = capture("Refund request 30.00 EUR")
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        assertTrue(db.expenseDao().getAll().isEmpty())
    }

    @Test
    fun `outgoing refund fee stays EXPENSE`() = runBlocking {
        val r = capture("You paid 5.00 EUR refund fee")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(ExpenseType.EXPENSE, onlyExpense().type)
    }

    @Test
    fun `refund-request variants never create movements`() = runBlocking {
        // Audit r2: una solicitud — presentada, pendiente o anunciada
        // — no acredita dinero; ninguna de estas crea movimiento.
        listOf(
            "Solicitud de reembolso de 30,00 €",
            "Reembolso pendiente de 30,00 €",
            "Tu reembolso de 30,00 € será procesado",
            "Solicitud de devolución realizada 30,00 €",
            "Solicitud de reembolso realizado por el cliente: 30,00 €"
        ).forEachIndexed { i, text ->
            val r = capture(text, postTime = 100L + i)
            assertTrue(
                "$text debe descartarse",
                r is PaymentCapture.CaptureResult.Discarded
            )
        }
        assertTrue(db.expenseDao().getAll().isEmpty())
    }

    @Test
    fun `completed refund wins even when the request is mentioned`() = runBlocking {
        // "solicitud" no vetó globalmente: con evidencia fiable de
        // dinero ya devuelto el REFUND se captura.
        val r = capture(
            "Tu solicitud de devolución ha sido completada: " +
                "te hemos devuelto 30,00 €"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(ExpenseType.REFUND, onlyExpense().type)
    }

    @Test
    fun `transfer for dinner is INCOME, not auto REIMBURSEMENT`() = runBlocking {
        // Contextual REIMBURSEMENT is restricted to recognized incoming
        // Bizum — a transfer with "para la cena" stays INCOME.
        val r = capture(
            "Has recibido una transferencia de 1000 EUR para la cena"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(ExpenseType.INCOME, onlyExpense().type)
    }

    @Test
    fun `isolated devolucion word does not classify REFUND`() {
        // "devolución" alone = pending-ish vocabulary, not evidence of
        // credited money — classification must not produce REFUND.
        assertTrue(
            NotificationParser.detectMovementClass("Devolución 30,00 €")
                is NotificationParser.MovementClass.Classified
        )
        val c = NotificationParser.detectMovementClass("Devolución 30,00 €")
                as NotificationParser.MovementClass.Classified
        assertTrue(c.type == ExpenseType.INCOME || c.type == ExpenseType.EXPENSE)
    }

    // ---------- fxDate stamping & replay ----------

    @Test
    fun `capture stamps fxDate once from postTime`() = runBlocking {
        val t = 1_700_000_000_000L
        capture("Has pagado 12,00 € en Tienda", postTime = t)
        val e = onlyExpense()
        assertEquals(FxDates.fxDateOf(t), e.fxDate)
        assertEquals(t, e.timestamp)
    }

    @Test
    fun `refund replay is Replayed, not duplicated`() = runBlocking {
        val t = 1_700_000_000_000L
        capture("Te hemos devuelto 30,00 €", postTime = t, sbnKey = "k1")
        val r2 = capture("Te hemos devuelto 30,00 €", postTime = t, sbnKey = "k1")
        assertEquals(PaymentCapture.CaptureResult.Replayed, r2)
        assertEquals(1, db.expenseDao().getAll().size)
    }

    // ---------- FX-79..84: manual correction beats the hold lifecycle ----------

    private suspend fun seedHold(): ExpenseEntity {
        val t = System.currentTimeMillis() - 60_000
        val r = capture(
            "Gastaste 150,00 € en Plenergy.",
            pkg = "de.traderepublic.app", postTime = t, sbnKey = "hold1"
        )
        val e = (r as PaymentCapture.CaptureResult.Inserted).expense
        assertEquals(ChargeState.PENDING, e.chargeState)
        return e
    }

    @Test
    fun `reclassifying a PENDING hold detaches it atomically`() = runBlocking {
        val hold = seedHold()
        val repo = ExpenseRepository(db.expenseDao(), db)
        repo.update(hold.copy(type = ExpenseType.REFUND, categoryId = 1L), original = hold)
        val stored = db.expenseDao().getById(hold.id)!!
        assertEquals(ExpenseType.REFUND, stored.type)
        assertNull(stored.chargeState)
        assertTrue(stored.userEdited)
        assertNotNull(stored.rawText) // evidence preserved
    }

    @Test
    fun `delayed release cannot overwrite a corrected hold`() = runBlocking {
        val hold = seedHold()
        val repo = ExpenseRepository(db.expenseDao(), db)
        repo.update(hold.copy(type = ExpenseType.INCOME), original = hold)
        val r = capture(
            "Se ha cancelado el cargo de 150,00 €",
            pkg = "de.traderepublic.app",
            postTime = System.currentTimeMillis(), sbnKey = "rel1"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        val stored = db.expenseDao().getById(hold.id)!!
        assertEquals(ExpenseType.INCOME, stored.type)
        assertNull(stored.chargeState)
    }

    @Test
    fun `delayed adjustment becomes a separate noted movement`() = runBlocking {
        val hold = seedHold()
        val repo = ExpenseRepository(db.expenseDao(), db)
        repo.update(hold.copy(type = ExpenseType.REFUND), original = hold)
        val r = capture(
            "Tu pago se ha ajustado a 38,03 €",
            pkg = "de.traderepublic.app",
            postTime = System.currentTimeMillis(), sbnKey = "adj1"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val inserted = (r as PaymentCapture.CaptureResult.Inserted).expense
        assertTrue(inserted.id != hold.id)
        assertNotNull(inserted.note) // diagnostic note attached
        // The corrected row is untouched.
        assertEquals(
            ExpenseType.REFUND, db.expenseDao().getById(hold.id)!!.type
        )
    }

    @Test
    fun `timeout maintenance never touches a corrected hold`() = runBlocking {
        // Seed a STALE hold (> HOLD_TIMEOUT_MS) so maintenance would
        // promote it if the detach had not removed it from the
        // PENDING lifecycle.
        val stale = System.currentTimeMillis() -
            com.spentia.app.core.HoldPatterns.HOLD_TIMEOUT_MS - 60_000
        val r = capture(
            "Gastaste 150,00 € en Plenergy.",
            pkg = "de.traderepublic.app", postTime = stale, sbnKey = "holdStale"
        )
        val hold = (r as PaymentCapture.CaptureResult.Inserted).expense
        assertEquals(ChargeState.PENDING, hold.chargeState)
        val repo = ExpenseRepository(db.expenseDao(), db)
        repo.update(hold.copy(type = ExpenseType.REFUND), original = hold)
        val changed = com.spentia.app.core.HoldPatterns.settleStaleHolds(db)
        assertEquals(0, changed)
        val stored = db.expenseDao().getById(hold.id)!!
        assertEquals(ExpenseType.REFUND, stored.type)
        assertNull(stored.chargeState)
    }

    @Test
    fun `stale editor never restores the pre-settlement amount`() = runBlocking {
        // Audit r1: editor opened on the 150 hold; the bank settles it
        // to 38.03 while open; the user changes only the TYPE and saves.
        // The settled amount must survive — the form never restores 150.
        val snapshot = seedHold()
        val settle = capture(
            "Tu pago se ha ajustado a 38,03 €",
            pkg = "de.traderepublic.app",
            postTime = System.currentTimeMillis(), sbnKey = "adjStale"
        )
        assertTrue(settle is PaymentCapture.CaptureResult.Adjusted)
        val repo = ExpenseRepository(db.expenseDao(), db)
        repo.update(snapshot.copy(type = ExpenseType.REFUND), original = snapshot)
        val stored = db.expenseDao().getById(snapshot.id)!!
        assertEquals(3_803L, stored.amountCents)
        assertEquals(ExpenseType.REFUND, stored.type)
        assertNull(stored.chargeState)
    }

    @Test
    fun `explicit amount edit still wins over the stored value`() = runBlocking {
        // Intentional corrections remain supported: typing a new amount
        // is a real edit, not a stale field.
        val snapshot = seedHold()
        val repo = ExpenseRepository(db.expenseDao(), db)
        repo.update(
            snapshot.copy(amountCents = 9_999, type = ExpenseType.EXPENSE),
            original = snapshot
        )
        val stored = db.expenseDao().getById(snapshot.id)!!
        assertEquals(9_999L, stored.amountCents)
    }

    @Test
    fun `release never becomes a refund`() = runBlocking {
        // A bank release on a live PENDING hold marks RELEASED — the row
        // stays EXPENSE, excluded from totals, never REFUND.
        val hold = seedHold()
        val r = capture(
            "Se ha cancelado el cargo de 150,00 €",
            pkg = "de.traderepublic.app",
            postTime = System.currentTimeMillis(), sbnKey = "rel2"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Released)
        val stored = db.expenseDao().getById(hold.id)!!
        assertEquals(ChargeState.RELEASED, stored.chargeState)
        assertEquals(ExpenseType.EXPENSE, stored.type)
    }

    // ---------- Pinning lifecycle (fake Fetcher) ----------

    @Test
    fun `effectiveDate equal to requestDate pins the rate`() = runBlocking {
        val repo = FxRateRepository(db.fxRateDao()) { date ->
            if (date == null) FxRateRepository.FetchResult(
                "2026-01-10", mapOf("USD" to 1.08, "GBP" to 0.85)
            ) else FxRateRepository.FetchResult(
                "2026-01-10", mapOf("USD" to 1.08, "GBP" to 0.85)
            )
        }
        val rates = repo.ratesFor(setOf("2026-01-10"))
        assertEquals(2, rates.size)
        assertTrue(rates.values.all { it.pinned })
        assertEquals(1_080_000L, rates["2026-01-10" to "USD"]!!.rateMicros)
    }

    @Test
    fun `weekend request stays provisional until publication passes`() = runBlocking {
        // Sunday request → provider serves Friday's rate; latest is
        // still Friday → provisional. Next session's latest=Monday
        // → promoted to pinned with the same effective date.
        var latest = "2026-01-09"
        val repo = FxRateRepository(db.fxRateDao()) { date ->
            if (date == null) FxRateRepository.FetchResult(
                latest, mapOf("USD" to 1.08)
            ) else FxRateRepository.FetchResult(
                "2026-01-09", mapOf("USD" to 1.08)
            )
        }
        var rates = repo.ratesFor(setOf("2026-01-11"))
        val row = rates["2026-01-11" to "USD"]!!
        assertEquals("2026-01-09", row.effectiveDate)
        assertEquals(false, row.pinned)

        latest = "2026-01-12"
        val repo2 = FxRateRepository(db.fxRateDao()) { date ->
            if (date == null) FxRateRepository.FetchResult(
                latest, mapOf("USD" to 1.08)
            ) else FxRateRepository.FetchResult(
                "2026-01-09", mapOf("USD" to 1.08)
            )
        }
        repo2.revalidateProvisional()
        rates = repo2.ratesFor(setOf("2026-01-11"))
        val promoted = rates["2026-01-11" to "USD"]!!
        assertEquals(true, promoted.pinned)
        assertEquals("2026-01-09", promoted.effectiveDate)
        assertEquals(row.rateMicros, promoted.rateMicros)
    }

    @Test
    fun `provider failure keeps the date Missing, retried next session`() = runBlocking {
        var fail = true
        val repo = FxRateRepository(db.fxRateDao()) { _ ->
            if (fail) error("offline")
            FxRateRepository.FetchResult("2026-01-10", mapOf("USD" to 1.08))
        }
        assertTrue(repo.ratesFor(setOf("2026-01-10")).isEmpty())
        // Same session: no retry loop.
        assertTrue(repo.ratesFor(setOf("2026-01-10")).isEmpty())
        fail = false
        val repo2 = FxRateRepository(db.fxRateDao()) { _ ->
            FxRateRepository.FetchResult("2026-01-10", mapOf("USD" to 1.08))
        }
        assertEquals(1, repo2.ratesFor(setOf("2026-01-10")).size)
    }

    @Test
    fun `incomplete quote coverage is recovered via revalidation`() = runBlocking {
        // Audit r2: el proveedor devuelve USD pero omite GBP — la
        // fecha queda incompleta y se refetchea por la vía normal de
        // revalidación sin tocar la fila USD pinned.
        var latest = "2026-01-12"
        var omitGbp = true
        val repo = FxRateRepository(db.fxRateDao()) { date ->
            FxRateRepository.FetchResult(
                if (date == null) latest else "2026-01-10",
                if (omitGbp) mapOf("USD" to 1.08)
                else mapOf("USD" to 1.08, "GBP" to 0.85)
            )
        }
        var rates = repo.ratesFor(setOf("2026-01-10"))
        assertEquals(1, rates.size) // solo USD
        assertTrue(rates["2026-01-10" to "USD"]!!.pinned)
        // La fecha con cobertura parcial se reintenta — acotado por
        // sesión, sin duplicar peticiones.
        omitGbp = false
        repo.afterExternalEvent(setOf("2026-01-10"))
        rates = repo.ratesFor(setOf("2026-01-10"))
        assertEquals(2, rates.size)
        val gbp = rates["2026-01-10" to "GBP"]!!
        assertEquals(850_000L, gbp.rateMicros)
        // USD pinned intacto — jamás sobrescrito.
        assertEquals(1_080_000L, rates["2026-01-10" to "USD"]!!.rateMicros)
    }

    @Test
    fun `effective date later than request is rejected`() = runBlocking {
        // Audit r2: un proveedor incoherente no puede persistir una
        // fila con effectiveDate futura.
        val repo = FxRateRepository(db.fxRateDao()) { _ ->
            FxRateRepository.FetchResult(
                "2026-01-15", mapOf("USD" to 1.08)
            )
        }
        assertTrue(repo.ratesFor(setOf("2026-01-10")).isEmpty())
    }

    @Test
    fun `external event resets session bounds and revalidates once`() = runBlocking {
        // Audit r4: connectivity restore / day rollover / restore each
        // trigger one fresh resolution pass — bounded per event, still
        // coalesced, never polled.
        var calls = 0
        var latest = "2026-01-09"
        val repo = FxRateRepository(db.fxRateDao()) { date ->
            calls++
            FxRateRepository.FetchResult(
                if (date == null) latest else "2026-01-09",
                mapOf("USD" to 1.08)
            )
        }
        repo.ratesFor(setOf("2026-01-11")) // provisional (Sunday)
        // First revalidation pass fetches once; a second one in the
        // same session is bounded — no polling loop.
        repo.revalidateProvisional()
        val afterReval = calls
        repo.revalidateProvisional()
        assertEquals(afterReval, calls)
        // External event (e.g. connectivity back): bounds reset, one
        // fresh pass promotes the provisional row.
        latest = "2026-01-12"
        repo.afterExternalEvent(setOf("2026-01-11"))
        val row = repo.ratesFor(setOf("2026-01-11"))["2026-01-11" to "USD"]!!
        assertTrue(row.pinned)
        assertTrue(calls > afterReval)
    }
}
