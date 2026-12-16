package com.spentia.app.capture

import androidx.room.Room
import com.spentia.app.core.HoldPatterns
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ChargeState
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.repository.BackupManager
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
        process(bank, text = holdText)
        val hold = allExpenses().single()
        update(hold.copy(
            timestamp = System.currentTimeMillis() - 20L * 60 * 1000
        ))

        val r = process(bank, text = adjustText)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val all = allExpenses().sortedBy { it.id }
        assertEquals(2, all.size)
        assertEquals(15000L, all[0].amountCents)
        assertEquals(ChargeState.PENDING, all[0].chargeState)
        assertNotNull(all[1].note)
    }

    @Test
    fun `two independent refuels with same final amount settle separately`() = runBlocking {
        process(bank, text = holdText, key = "h1", postTime = 1)
        val a1 = process(bank, text = adjustText, key = "a1", postTime = 2)
        assertTrue(a1 is PaymentCapture.CaptureResult.Adjusted)

        process(bank, text = holdText, key = "h2", postTime = 3)
        val a2 = process(bank, text = adjustText, key = "a2", postTime = 4)
        assertTrue(a2 is PaymentCapture.CaptureResult.Adjusted)

        val all = allExpenses()
        assertEquals(2, all.size)
        assertTrue(all.all { it.amountCents == 3803L && it.chargeState == null })
    }

    @Test
    fun `exact replay of adjustment delivery is suppressed`() = runBlocking {
        process(bank, text = holdText, key = "h", postTime = 1)
        process(bank, text = adjustText, key = "a", postTime = 2)
        val replay = process(bank, text = adjustText, key = "a", postTime = 2)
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
