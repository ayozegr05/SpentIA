package com.spentia.app.capture

import androidx.room.Room
import com.spentia.app.core.HoldPatterns
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ChargeState
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.repository.BackupManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * DEDUP-01b invariant matrix: authorization holds, settlements and
 * releases under the approved scope — TR + Plenergy 150 EUR pattern
 * only, conservative behavior everywhere else. All fixtures synthetic.
 */
@RunWith(RobolectricTestRunner::class)
class Dedup01bIntegrityTest {

    private lateinit var db: SpentIADatabase

    private val bank = "de.traderepublic.app"
    private val wallet = "com.google.android.apps.walletnfcrel"

    private val holdText = "Gastaste 150,00 € en Plenergy."
    private val adjustText = "Tu pago se ha ajustado a 38,03 €."
    private val releaseText = "Se ha cancelado el cargo de 150,00 €"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun process(
        pkg: String,
        title: String? = null,
        text: String? = null,
        key: String? = null,
        postTime: Long? = null
    ) = PaymentCapture.process(
        db, pkg, title, text, emptySet(), sbnKey = key, postTime = postTime
    )

    private fun allExpenses() = runBlocking { db.expenseDao().getAll() }
    private fun update(e: com.spentia.app.data.local.entity.ExpenseEntity) =
        runBlocking { db.expenseDao().update(e) }

    // ---------- Genuine Plenergy scenario ----------

    @Test
    fun `plenergy hold then adjustment settles single expense`() = runBlocking {
        val hold = process(bank, text = holdText)
        assertTrue(hold is PaymentCapture.CaptureResult.Inserted)
        val holdRow = allExpenses().single()
        assertEquals(15000L, holdRow.amountCents)
        assertEquals(ChargeState.PENDING, holdRow.chargeState)
        assertFalse(holdRow.countsInTotals())

        val adj = process(bank, text = adjustText)
        assertTrue(adj is PaymentCapture.CaptureResult.Adjusted)

        val all = allExpenses()
        assertEquals(1, all.size)
        val settled = all.single()
        // Same movement, id preserved, final amount, hold cleared.
        assertEquals(holdRow.id, settled.id)
        assertEquals(3803L, settled.amountCents)
        assertNull(settled.chargeState)
        assertTrue(settled.countsInTotals())
        assertEquals("Plenergy", settled.merchant)
        assertTrue(settled.rawText!!.contains("150,00"))
    }

    @Test
    fun `B3 trade republic merchant is Plenergy not header garbage`() = runBlocking {
        process(bank, title = "Trade Republic", text = holdText)
        assertEquals("Plenergy", allExpenses().single().merchant)
    }

    // ---------- Hold identification is narrow ----------

    @Test
    fun `ordinary 150 purchase at another merchant is not a hold`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 150,00 €")
        val e = allExpenses().single()
        assertNull(e.chargeState)
        assertTrue(e.countsInTotals())
    }

    @Test
    fun `plenergy purchase of a different amount is not a hold`() = runBlocking {
        process(bank, text = "Gastaste 42,00 € en Plenergy.")
        assertNull(allExpenses().single().chargeState)
    }

    @Test
    fun `plenergy hold from a different source is not marked`() = runBlocking {
        process("com.revolut.revolut", text = "Gastaste 150,00 € en Plenergy.")
        assertNull(allExpenses().single().chargeState)
    }

    // ---------- Adjustment association policy ----------

    @Test
    fun `adjustment without pending hold is kept with diagnostic`() = runBlocking {
        val r = process(bank, text = adjustText)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val e = allExpenses().single()
        assertEquals(3803L, e.amountCents)
        assertNotNull(e.note)
        assertNull(e.chargeState)
    }

    @Test
    fun `two compatible holds never associate arbitrarily`() = runBlocking {
        process(bank, text = holdText)
        process(bank, text = holdText)
        assertEquals(2, allExpenses().count { it.chargeState == ChargeState.PENDING })

        val r = process(bank, text = adjustText)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val all = allExpenses()
        assertEquals(3, all.size)
        assertEquals(2, all.count { it.chargeState == ChargeState.PENDING })
        assertTrue(all.single { it.chargeState == null }.note!!.contains("ambigu"))
    }

    @Test
    fun `adjustment outside the 15 minute window is not associated`() = runBlocking {
        val t0 = System.currentTimeMillis()
        process(bank, text = holdText, key = "h", postTime = t0)
        // Publicado 20 min tras la retención: fuera de la ventana real.
        val r = process(bank, text = adjustText, key = "a", postTime = t0 + 20L * 60 * 1000)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val all = allExpenses().sortedBy { it.id }
        assertEquals(2, all.size)
        assertEquals(15000L, all[0].amountCents)
        assertEquals(ChargeState.PENDING, all[0].chargeState)
        assertNotNull(all[1].note)
    }

    @Test
    fun `two independent refuels with same final amount settle separately`() = runBlocking {
        val t0 = System.currentTimeMillis()
        process(bank, text = holdText, key = "h1", postTime = t0)
        val a1 = process(bank, text = adjustText, key = "a1", postTime = t0 + 60_000)
        assertTrue(a1 is PaymentCapture.CaptureResult.Adjusted)

        process(bank, text = holdText, key = "h2", postTime = t0 + 120_000)
        val a2 = process(bank, text = adjustText, key = "a2", postTime = t0 + 180_000)
        assertTrue(a2 is PaymentCapture.CaptureResult.Adjusted)

        val all = allExpenses()
        assertEquals(2, all.size)
        assertTrue(all.all { it.amountCents == 3803L && it.chargeState == null })
    }

    @Test
    fun `exact replay of adjustment delivery is suppressed`() = runBlocking {
        val t0 = System.currentTimeMillis()
        process(bank, text = holdText, key = "h", postTime = t0)
        process(bank, text = adjustText, key = "a", postTime = t0 + 60_000)
        val replay = process(bank, text = adjustText, key = "a", postTime = t0 + 60_000)
        assertTrue(replay is PaymentCapture.CaptureResult.Replayed)
        assertEquals(1, allExpenses().size)
    }

    // ---------- Release policy ----------

    @Test
    fun `release of a pending hold neutralizes it`() = runBlocking {
        process(bank, text = holdText)
        val r = process(bank, text = releaseText)
        assertTrue(r is PaymentCapture.CaptureResult.Released)
        val e = allExpenses().single()
        assertEquals(ChargeState.RELEASED, e.chargeState)
        assertFalse(e.countsInTotals())
        assertEquals(15000L, e.amountCents)
    }

    @Test
    fun `release without hold is diagnostic only never income`() = runBlocking {
        val r = process(bank, text = releaseText)
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `release never blocks a later purchase`() = runBlocking {
        process(bank, text = releaseText)
        val buy = process(bank, text = "Gastaste 60,00 € en Plenergy.")
        assertTrue(buy is PaymentCapture.CaptureResult.Inserted)
        val e = allExpenses().single()
        assertEquals(6000L, e.amountCents)
        assertNull(e.chargeState)
    }

    @Test
    fun `release with different amount does not neutralize the hold`() = runBlocking {
        process(bank, text = holdText)
        val r = process(bank, text = "Se ha cancelado el cargo de 100,00 €")
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        val e = allExpenses().single()
        assertEquals(ChargeState.PENDING, e.chargeState)
        assertEquals(15000L, e.amountCents)
    }

    @Test
    fun `ambiguous release keeps both holds untouched`() = runBlocking {
        process(bank, text = holdText)
        process(bank, text = holdText)
        val r = process(bank, text = releaseText)
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        assertEquals(2, allExpenses().count { it.chargeState == ChargeState.PENDING })
    }

    // ---------- Protections ----------

    @Test
    fun `manual edit of the hold blocks automatic association`() = runBlocking {
        process(bank, text = holdText)
        val hold = allExpenses().single()
        update(hold.copy(userEdited = true))

        val r = process(bank, text = adjustText)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val all = allExpenses()
        assertEquals(2, all.size)
        val edited = all.single { it.id == hold.id }
        assertEquals(15000L, edited.amountCents)
        assertEquals(ChargeState.PENDING, edited.chargeState)
    }

    @Test
    fun `installment linked charge is excluded from adjustment`() = runBlocking {
        process(bank, text = holdText)
        val hold = allExpenses().single()
        update(hold.copy(installmentPlanId = hold.id, installmentNo = 1, installmentTotal = 3))

        val r = process(bank, text = adjustText)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val all = allExpenses()
        assertEquals(2, all.size)
        val anchor = all.single { it.id == hold.id }
        assertEquals(15000L, anchor.amountCents)
        assertEquals(ChargeState.PENDING, anchor.chargeState)
    }

    @Test
    fun `release does not touch an installment linked hold`() = runBlocking {
        process(bank, text = holdText)
        val hold = allExpenses().single()
        update(hold.copy(installmentPlanId = hold.id, installmentNo = 1, installmentTotal = 3))
        val r = process(bank, text = releaseText)
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        assertEquals(ChargeState.PENDING, allExpenses().single().chargeState)
    }

    // ---------- Wallet + bank both orders ----------

    @Test
    fun `wallet first then tr still identifies and settles the hold`() = runBlocking {
        process(wallet, text = "PLENERGY 150,00 € con Trade Republic Visa Card")
        val m = process(bank, text = holdText)
        assertTrue(m is PaymentCapture.CaptureResult.Merged)
        assertEquals(ChargeState.PENDING, allExpenses().single().chargeState)

        val a = process(bank, text = adjustText)
        assertTrue(a is PaymentCapture.CaptureResult.Adjusted)
        val all = allExpenses()
        assertEquals(1, all.size)
        assertEquals(3803L, all.single().amountCents)
    }

    @Test
    fun `tr first then wallet keeps the pending hold`() = runBlocking {
        process(bank, text = holdText)
        val m = process(wallet, text = "PLENERGY 150,00 € con Trade Republic Visa Card")
        assertTrue(m is PaymentCapture.CaptureResult.Merged)
        assertEquals(ChargeState.PENDING, allExpenses().single().chargeState)

        val a = process(bank, text = adjustText)
        assertTrue(a is PaymentCapture.CaptureResult.Adjusted)
        assertEquals(1, allExpenses().size)
        assertEquals(3803L, allExpenses().single().amountCents)
    }

    // ---------- Stale hold timeout ----------

    @Test
    fun `stale hold is promoted by startup maintenance`() = runBlocking {
        process(bank, text = holdText)
        val hold = allExpenses().single()
        update(hold.copy(
            timestamp = System.currentTimeMillis() -
                HoldPatterns.HOLD_TIMEOUT_MS - 60_000
        ))
        val settled = HoldPatterns.settleStaleHolds(db)
        assertEquals(1, settled)
        val e = allExpenses().single()
        assertNull(e.chargeState)
        assertTrue(e.countsInTotals())
        assertEquals(15000L, e.amountCents)
    }

    @Test
    fun `fresh hold is not promoted by startup maintenance`() = runBlocking {
        process(bank, text = holdText)
        assertEquals(0, HoldPatterns.settleStaleHolds(db))
        assertEquals(ChargeState.PENDING, allExpenses().single().chargeState)
    }

    @Test
    fun `released hold is not revived by startup maintenance`() = runBlocking {
        process(bank, text = holdText)
        process(bank, text = releaseText)
        val released = allExpenses().single()
        update(released.copy(
            timestamp = System.currentTimeMillis() -
                HoldPatterns.HOLD_TIMEOUT_MS - 60_000
        ))
        assertEquals(0, HoldPatterns.settleStaleHolds(db))
        assertEquals(ChargeState.RELEASED, allExpenses().single().chargeState)
    }

    // ---------- Genuine income preserved ----------

    @Test
    fun `genuine income and refund wording still count as income`() = runBlocking {
        process(bank, text = "Has recibido 50,00 € de Juan")
        process(bank, text = "Reembolso de 12,00 € de AMAZON")
        assertEquals(2, allExpenses().count { it.type == ExpenseType.INCOME })
    }

    // ---------- Backup round trip ----------

    @Test
    fun `chargeState survives export and restore round trip`() = runBlocking {
        process(bank, text = holdText)
        process(bank, text = releaseText)
        process(bank, text = holdText)
        process(bank, text = adjustText)

        val exported = (BackupManager.export(db)
            as BackupManager.ExportResult.Success).json
        assertTrue(exported.contains("chargeState"))
        assertEquals(
            BackupManager.RestoreResult.Success,
            BackupManager.restore(db, exported)
        )
        val all = allExpenses()
        assertEquals(2, all.size)
        assertEquals(1, all.count { it.chargeState == ChargeState.RELEASED })
        assertEquals(1, all.count { it.chargeState == null })
    }

    // ---------- Audit round 2: currency, chronology, installments ----------

    @Test
    fun `adjustment in a different currency never settles the hold`() = runBlocking {
        process(bank, text = holdText)
        val r = process(bank, text = "Tu pago se ha ajustado a 38,03 $.")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val all = allExpenses()
        assertEquals(2, all.size)
        val hold = all.single { it.chargeState == ChargeState.PENDING }
        assertEquals(15000L, hold.amountCents)
        assertEquals("EUR", hold.currency)
    }

    @Test
    fun `release in a different currency never releases the hold`() = runBlocking {
        process(bank, text = holdText)
        val r = process(bank, text = "Se ha cancelado el cargo de 150,00 $")
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        val e = allExpenses().single()
        assertEquals(ChargeState.PENDING, e.chargeState)
        assertEquals(15000L, e.amountCents)
    }

    @Test
    fun `adjustment predating the hold is never associated`() = runBlocking {
        val t0 = System.currentTimeMillis()
        process(bank, text = holdText, key = "h", postTime = t0)
        // Publicado ANTES que la retención: fuera de la ventana por abajo.
        val r = process(bank, text = adjustText, key = "a", postTime = t0 - 5L * 60 * 1000)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val all = allExpenses()
        assertEquals(2, all.size)
        assertEquals(15000L, all.single { it.chargeState == ChargeState.PENDING }.amountCents)
    }

    private suspend fun seedConfirmedCuota(amountCents: Long = 15000): Long {
        val id = db.expenseDao().insert(
            com.spentia.app.data.local.entity.ExpenseEntity(
                amountCents = amountCents,
                currency = "EUR",
                merchant = "Cuota tarjeta",
                categoryId = null,
                sourcePackage = com.spentia.app.core.InstallmentPlans.CONFIRMED_SOURCE,
                rawText = null,
                payMethod = "PayPal",
                installmentPlanId = 777L,
                installmentNo = 1,
                installmentTotal = 3
            )
        )
        return id
    }

    @Test
    fun `hold notification is never absorbed into a confirmed installment`() = runBlocking {
        val cuotaId = seedConfirmedCuota()
        val cuotaBefore = db.expenseDao().getById(cuotaId)!!

        val r = process(bank, text = holdText)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)

        // El movimiento del plan queda íntegramente intacto.
        assertEquals(cuotaBefore, db.expenseDao().getById(cuotaId))
        val hold = allExpenses().single { it.id != cuotaId }
        assertEquals(ChargeState.PENDING, hold.chargeState)
    }

    @Test
    fun `wallet twin merged into cuota does not swallow the tr hold`() = runBlocking {
        val cuotaId = seedConfirmedCuota()
        // Wallet llega primero y se absorbe legítimamente en la cuota
        // confirmada (mismo importe). La retención TR posterior NO debe
        // fusionarse con el movimiento del plan.
        process(wallet, text = "CUOTA TARJETA 150,00 € con Trade Republic Visa Card")
        val cuotaAfterWallet = db.expenseDao().getById(cuotaId)!!

        val r = process(bank, text = holdText)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(ChargeState.PENDING, allExpenses().single { it.id != cuotaId }.chargeState)
        assertEquals(cuotaAfterWallet, db.expenseDao().getById(cuotaId))
        assertEquals(777L, db.expenseDao().getById(cuotaId)!!.installmentPlanId)

        // La liquidación produce un único gasto de la retención.
        val a = process(bank, text = adjustText)
        assertTrue(a is PaymentCapture.CaptureResult.Adjusted)
        assertEquals(2, allExpenses().size)
        assertEquals(3803L, allExpenses().single { it.id != cuotaId }.amountCents)
    }

    // ---------- Audit round 2: stale edits, budgets ----------

    // ---------- Audit round 3: real chronology, atomic edits ----------

    @Test
    fun `adjustment posted before the hold never settles it`() = runBlocking {
        val t0 = System.currentTimeMillis()
        process(bank, text = holdText, key = "h", postTime = t0)
        // El ajuste fue PUBLICADO antes de la retención: aunque se
        // procese después, su postTime lo sitúa fuera de la ventana.
        val r = process(bank, text = adjustText, key = "a", postTime = t0 - 60_000)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val all = allExpenses()
        assertEquals(2, all.size)
        assertEquals(15000L, all.single { it.chargeState == ChargeState.PENDING }.amountCents)
    }

    @Test
    fun `release posted before the hold never releases it`() = runBlocking {
        val t0 = System.currentTimeMillis()
        process(bank, text = holdText, key = "h", postTime = t0)
        val r = process(bank, text = releaseText, key = "r", postTime = t0 - 60_000)
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        assertEquals(ChargeState.PENDING, allExpenses().single().chargeState)
    }

    @Test
    fun `adjustment posted inside the real window settles`() = runBlocking {
        val t0 = System.currentTimeMillis()
        process(bank, text = holdText, key = "h", postTime = t0)
        // postTime 5 minutos tras la retención — dentro de la ventana real.
        val r = process(bank, text = adjustText, key = "a", postTime = t0 + 5 * 60_000)
        assertTrue(r is PaymentCapture.CaptureResult.Adjusted)
        assertEquals(3803L, allExpenses().single().amountCents)
    }

    @Test
    fun `concurrent stale save cannot revert a settlement`() = runBlocking {
        repeat(4) {
            db.expenseDao().deleteAll()
            val t0 = System.currentTimeMillis()
            process(bank, text = holdText, key = "h$it", postTime = t0)
            val snapshot = allExpenses().single() // formulario abierto antes
            val repo = com.spentia.app.data.repository.ExpenseRepository(
                db.expenseDao(), db
            )
            coroutineScope {
                val a = async(Dispatchers.IO) {
                    process(bank, text = adjustText, key = "a$it",
                        postTime = t0 + 60_000)
                }
                val b = async(Dispatchers.IO) {
                    repo.update(snapshot.copy(note = "nota"), original = snapshot)
                }
                a.await(); b.await()
            }
            val e = allExpenses().single { it2 -> it2.id == snapshot.id }
            // Independientemente del entrelazado: importe definitivo y
            // estado liquidado conservados; la nota aplica.
            assertEquals(3803L, e.amountCents)
            assertNull(e.chargeState)
            assertEquals("nota", e.note)
        }
    }

    @Test
    fun `delayed processing does not extend the publication window`() = runBlocking {
        val t0 = System.currentTimeMillis()
        // Retención publicada hace 20 min, procesada ahora; ajuste
        // publicado 16 min tras ella: fuera de la ventana entre
        // publicaciones aunque el procesamiento sea "ahora".
        process(bank, text = holdText, key = "h", postTime = t0 - 20L * 60_000)
        val r = process(bank, text = adjustText, key = "a", postTime = t0 - 4L * 60_000)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val all = allExpenses()
        assertEquals(2, all.size)
        assertEquals(15000L, all.single { it.chargeState == ChargeState.PENDING }.amountCents)
    }

    @Test
    fun `delayed delivery inside the window still settles`() = runBlocking {
        val t0 = System.currentTimeMillis()
        // Ambas publicaciones atrasadas pero a 10 min entre sí: la
        // ventana real las cubre, el retraso de procesamiento no importa.
        process(bank, text = holdText, key = "h", postTime = t0 - 20L * 60_000)
        val r = process(bank, text = adjustText, key = "a", postTime = t0 - 10L * 60_000)
        assertTrue(r is PaymentCapture.CaptureResult.Adjusted)
        assertEquals(3803L, allExpenses().single().amountCents)
    }

    @Test
    fun `delayed release inside the window releases`() = runBlocking {
        val t0 = System.currentTimeMillis()
        process(bank, text = holdText, key = "h", postTime = t0 - 20L * 60_000)
        val r = process(bank, text = releaseText, key = "r", postTime = t0 - 10L * 60_000)
        assertTrue(r is PaymentCapture.CaptureResult.Released)
        assertEquals(ChargeState.RELEASED, allExpenses().single().chargeState)
    }

    @Test
    fun `delayed release outside the window is diagnostic only`() = runBlocking {
        val t0 = System.currentTimeMillis()
        process(bank, text = holdText, key = "h", postTime = t0 - 20L * 60_000)
        val r = process(bank, text = releaseText, key = "r", postTime = t0 - 4L * 60_000)
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        assertEquals(ChargeState.PENDING, allExpenses().single().chargeState)
    }

    @Test
    fun `hold without publication evidence is never auto modified`() = runBlocking {
        // Fila PENDING sin evento de captura (p.ej. histórica o seed):
        // sin postTime de la retención no se puede medir la ventana —
        // no se toca automáticamente.
        db.expenseDao().insert(
            com.spentia.app.data.local.entity.ExpenseEntity(
                amountCents = 15000, currency = "EUR",
                merchant = "Plenergy", categoryId = null,
                sourcePackage = bank, rawText = holdText,
                chargeState = ChargeState.PENDING
            )
        )
        val r = process(bank, text = adjustText, key = "a",
            postTime = System.currentTimeMillis())
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val all = allExpenses()
        assertEquals(2, all.size)
        assertEquals(15000L, all.single { it.chargeState == ChargeState.PENDING }.amountCents)
    }

    @Test
    fun `stale form save preserves settled amount and state`() = runBlocking {
        process(bank, text = holdText)
        val snapshot = allExpenses().single() // abierto antes del ajuste
        process(bank, text = adjustText)      // liquidación: 3803, settled

        val repo = com.spentia.app.data.repository.ExpenseRepository(db.expenseDao(), db)
        repo.update(snapshot.copy(note = "nota del usuario"), original = snapshot)

        val e = allExpenses().single()
        assertEquals(3803L, e.amountCents)
        assertNull(e.chargeState)
        assertEquals("nota del usuario", e.note)
    }

    @Test
    fun `stale form save preserves released state`() = runBlocking {
        process(bank, text = holdText)
        val snapshot = allExpenses().single()
        process(bank, text = releaseText) // RELEASED tras abrir el formulario

        val repo = com.spentia.app.data.repository.ExpenseRepository(db.expenseDao(), db)
        repo.update(snapshot.copy(note = "nota"), original = snapshot)

        val e = allExpenses().single()
        assertEquals(15000L, e.amountCents)
        assertEquals(ChargeState.RELEASED, e.chargeState)
    }

    @Test
    fun `pending hold never counts in budget category totals`() = runBlocking {
        val catId = db.categoryDao().insert(
            com.spentia.app.data.local.entity.CategoryEntity(
                name = "Gasolina", icon = "car", colorHex = "#00FF00",
                budgetCents = 10000
            )
        )
        process(bank, text = holdText)
        val hold = allExpenses().single()
        update(hold.copy(categoryId = catId))

        val now = System.currentTimeMillis()
        val total = db.expenseDao().sumCategoryBetween(
            catId, now - 3_600_000, now + 3_600_000
        )
        assertEquals(0L, total)

        process(bank, text = adjustText)
        val settled = db.expenseDao().sumCategoryBetween(
            catId, now - 3_600_000, now + 3_600_000
        )
        assertEquals(3803L, settled)
    }

    @Test
    fun `unknown chargeState in a backup is rejected`() = runBlocking {
        process(bank, text = holdText)
        process(bank, text = releaseText)
        val exported = (BackupManager.export(db)
            as BackupManager.ExportResult.Success).json
        val tampered = exported.replace("\"RELEASED\"", "\"BOGUS\"")
        val r = BackupManager.restore(db, tampered)
        assertTrue(r is BackupManager.RestoreResult.Invalid)
    }
}
