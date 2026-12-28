package com.spentia.app.core

import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.ReconVetoEntity
import com.spentia.app.data.parser.TrCsvParser
import com.spentia.app.data.repository.BackupManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import java.time.LocalDate
import java.time.ZoneId

/**
 * RECON-01b regression suite: the reverse direction — a Trade
 * Republic CSV row is already canonical when its notification
 * arrives. STRONG evidence absorbs the event into the CSV expense
 * (one `linkKind='capture'` link; later events corroborate it);
 * vetoes, ambiguity and unaccredited provenance keep the movements
 * separate. All fixtures are synthetic — capture events are fed
 * through the real [PaymentCapture.process] pipeline.
 */
@RunWith(RobolectricTestRunner::class)
class ReconCaptureLinkTest {

    private lateinit var db: SpentIADatabase

    private val trPkg = "de.traderepublic.app"
    private val walletPkg = "com.google.android.apps.walletnfcrel"
    private val bbvaPkg = "com.bbva.bbvacontigo"
    private val day = "2026-01-10"
    private val dayMs = LocalDate.parse(day).atTime(12, 0)
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    // ---------- fixtures ----------

    /** A canonical CSV row exactly as TrCsvImport.commit stores it. */
    private fun csvExpense(
        txId: String = "tx-1",
        cents: Long = 1234,
        merchant: String? = "MERCADONA",
        desc: String? = "MERCADONA",
        fxDate: String? = day,
        timestamp: Long = dayMs
    ): Long = runBlocking {
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = cents, currency = "EUR", merchant = merchant,
                categoryId = null, sourcePackage = TrCsvImport.SOURCE_PACKAGE,
                rawText = desc, timestamp = timestamp, note = null,
                type = ExpenseType.EXPENSE,
                seenSources = TrCsvImport.SOURCE_PACKAGE, fxDate = fxDate,
                externalId = txId
            )
        )
    }

    private fun notify(
        pkg: String,
        text: String,
        title: String? = null,
        key: String = "k_${System.nanoTime()}",
        postTime: Long = dayMs + 60_000
    ): PaymentCapture.CaptureResult = runBlocking {
        PaymentCapture.process(db, pkg, title, text, emptySet(), key, postTime)
    }

    private fun row(txId: String = "tx-1") = TrCsvParser.Row(
        lineNo = 1, timestampMs = dayMs, date = day,
        type = "CARD_TRANSACTION", name = "MERCADONA",
        amountCents = -1234, currency = "EUR",
        originalAmountCents = null, originalCurrency = null,
        feeCents = null, taxCents = null,
        description = "MERCADONA", transactionId = txId
    )

    private fun analyze(b: TrCsvParser.Batch) = runBlocking {
        TrCsvImport.analyze(
            b, db.expenseDao().getAll(), emptyList(),
            db.expenseDao().externalIdsFor(TrCsvImport.SOURCE_PACKAGE).toSet(),
            TrCsvImport.ReconState(
                linkedTxIds = db.reconDao().linkedTxIds().toSet(),
                linkedExpenseIds = db.reconDao().linkedExpenseIds().toSet(),
                vetoes = db.reconDao().vetoedPairs()
                    .map { it.transactionId to it.expenseId }.toSet()
            )
        )
    }

    private fun batch(r: TrCsvParser.Row) = TrCsvParser.Batch(
        rows = listOf(r), rejected = emptyList(), unknownColumns = emptyList(),
        minDate = r.date, maxDate = r.date
    )

    // ---------- 1. CSV → TR: the basic reverse link ----------

    @Test
    fun `csv row then tr notification links with kind capture`() = runBlocking {
        csvExpense("tx-1")
        val r = notify(trPkg, "Gastaste 12,34 € en MERCADONA.")

        // Absorbed, never a second movement.
        assertTrue(r is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, db.expenseDao().getAll().size)

        val e = db.expenseDao().getAll().single()
        assertEquals(TrCsvImport.SOURCE_PACKAGE, e.sourcePackage)
        assertEquals("tx-1", e.externalId) // identity kept, never freed
        assertTrue(e.seenSources!!.contains(trPkg))
        assertTrue(e.seenSources!!.contains(TrCsvImport.SOURCE_PACKAGE))

        val link = db.reconDao().linkForTx("tx-1")!!
        assertEquals(TrCsvImport.LINK_KIND_CAPTURE, link.linkKind)
        assertEquals("STRONG", link.matchTier)
        assertEquals("traderepublic", link.issuerObserved)
        assertEquals(e.id, link.expenseId)
        assertTrue(link.captureEvents!!.contains(trPkg))
    }

    // ---------- 2. CSV → TR → Wallet: corroboration on one link ----------

    @Test
    fun `csv then tr then wallet keeps one expense one link`() = runBlocking {
        csvExpense("tx-1")
        notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "t1")
        notify(
            walletPkg, "12,34 € con Trade Republic Visa Card",
            title = "MERCADONA", key = "w1", postTime = dayMs + 600_000
        )

        val e = db.expenseDao().getAll().single()
        assertEquals("traderepublic", e.issuerEvidence)
        listOf(TrCsvImport.SOURCE_PACKAGE, trPkg, walletPkg).forEach {
            assertTrue("missing $it", e.seenSources!!.contains(it))
        }
        val link = db.reconDao().allLinks().single()
        assertTrue(link.sourcesAdded!!.contains(trPkg))
        assertTrue(link.sourcesAdded!!.contains(walletPkg))
        // Both events recorded — nothing invented, all real.
        assertTrue(link.captureEvents!!.contains(trPkg))
        assertTrue(link.captureEvents!!.contains(walletPkg))
    }

    // ---------- 3. CSV → Wallet(TR) → TR: wallet opens the link ----------

    @Test
    fun `csv then wallet with tr card then tr keeps one link`() = runBlocking {
        csvExpense("tx-1")
        notify(
            walletPkg, "12,34 € con Trade Republic Visa Card",
            title = "MERCADONA", key = "w1"
        )
        val e = db.expenseDao().getAll().single()
        assertEquals("traderepublic", e.issuerEvidence) // filled via fieldsAdded
        val link = db.reconDao().linkForTx("tx-1")!!
        assertEquals(TrCsvImport.LINK_KIND_CAPTURE, link.linkKind)
        assertTrue(link.fieldsAdded!!.contains("issuerEvidence"))

        notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "t1",
            postTime = dayMs + 600_000)
        assertEquals(1, db.expenseDao().getAll().size)
        assertEquals(1, db.reconDao().allLinks().size)
        assertTrue(e.seenSources!!.contains(walletPkg))
        assertTrue(
            db.expenseDao().getAll().single().seenSources!!.contains(trPkg)
        )
    }

    // ---------- 4/5. vetoes by provenance ----------

    @Test
    fun `csv then wallet with other-bank card never links`() = runBlocking {
        csvExpense("tx-1")
        val r = notify(
            walletPkg, "12,34 € con BBVA Visa Card",
            title = "MERCADONA", key = "w1"
        )
        // VETO: accredited issuer ≠ reference — own movement kept.
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, db.expenseDao().getAll().size)
        assertEquals(0, db.reconDao().allLinks().size)
        assertEquals(
            "bbva",
            db.expenseDao().getAll().first { it.externalId == null }.issuerEvidence
        )
    }

    @Test
    fun `csv then wallet without issuer evidence never links`() = runBlocking {
        csvExpense("tx-1")
        val r = notify(walletPkg, "12,34 €", title = "MERCADONA", key = "w1")
        // DUBIOUS: no card clause → no link, movement kept.
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, db.expenseDao().getAll().size)
        assertEquals(0, db.reconDao().allLinks().size)
    }

    @Test
    fun `csv then other-bank notification never links`() = runBlocking {
        csvExpense("tx-1")
        val r = notify(bbvaPkg, "Compra de 12,34 € en MERCADONA", key = "b1")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, db.expenseDao().getAll().size)
        assertEquals(0, db.reconDao().allLinks().size)
    }

    @Test
    fun `csv then notification with different merchant never links`() =
        runBlocking {
            csvExpense("tx-1")
            val r = notify(trPkg, "Gastaste 12,34 € en OTRO COMERCIO", key = "t1")
            assertTrue(r is PaymentCapture.CaptureResult.Inserted)
            assertEquals(2, db.expenseDao().getAll().size)
            assertEquals(0, db.reconDao().allLinks().size)
        }

    @Test
    fun `pending hold notification never links`() = runBlocking {
        csvExpense("tx-1", cents = 15000, merchant = "PLENERGY",
            desc = "PLENERGY")
        // Registered hold pattern (TR + Plenergy + 150 €): it stays
        // PENDING — never absorbed into the CSV row.
        val r = notify(trPkg, "Gastaste 150,00 € en Plenergy.", key = "h1")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(0, db.reconDao().allLinks().size)
        assertEquals(
            "PENDING",
            db.expenseDao().getAll().first { it.externalId == null }.chargeState
        )
    }

    // ---------- 6. twins / disequilibrium ----------

    @Test
    fun `twin csv rows keep the notification separate`() = runBlocking {
        csvExpense("tx-1")
        csvExpense("tx-2")
        // Two indistinguishable canonical rows claiming the same event
        // → ambiguity: both movements kept, registered for review.
        val r = notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "t1")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(3, db.expenseDao().getAll().size)
        assertEquals(0, db.reconDao().allLinks().size)
    }

    @Test
    fun `second event from the same source keeps its own movement`() =
        runBlocking {
            csvExpense("tx-1")
            notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "t1")
            // A second TR event (new key/time — a legitimate twin
            // purchase or an indistinguishable repost) can never
            // re-consume the linked row: the source is already
            // represented there. The movement is kept separate.
            val r2 = notify(trPkg, "Gastaste 12,34 € en MERCADONA.",
                key = "t2", postTime = dayMs + 300_000)
            assertTrue(r2 is PaymentCapture.CaptureResult.Inserted)
            assertEquals(2, db.expenseDao().getAll().size)
            assertEquals(1, db.reconDao().allLinks().size)
            val link = db.reconDao().allLinks().single()
            assertEquals(trPkg, link.sourcesAdded)
        }

    @Test
    fun `two legitimate twin purchases keep their multiplicity`() =
        runBlocking {
            csvExpense("tx-1")
            // tx-1 absorbed one TR purchase; the second identical
            // purchase keeps its own movement — 2 expenses total.
            notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "t1")
            notify(trPkg, "Gastaste 12,34 € en MERCADONA.",
                key = "t2", postTime = dayMs + 300_000)
            assertEquals(2, db.expenseDao().getAll().size)
            assertEquals(1, db.reconDao().allLinks().size)
            // The unlinked movement keeps its own identity.
            val own = db.expenseDao().getAll().single { it.externalId == null }
            assertEquals(trPkg, own.sourcePackage)
        }

    @Test
    fun `replayed identical event does not duplicate`() = runBlocking {
        csvExpense("tx-1")
        notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "same",
            postTime = dayMs + 60_000)
        val r2 = notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "same",
            postTime = dayMs + 60_000)
        assertEquals(PaymentCapture.CaptureResult.Replayed, r2)
        assertEquals(1, db.expenseDao().getAll().size)
        assertEquals(1, db.reconDao().allLinks().size)
    }

    // ---------- 7. reimport / edit identity ----------

    @Test
    fun `reimport after capture link stays already imported`() = runBlocking {
        csvExpense("tx-1")
        notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "t1")
        // Manual edit of the canonical row: identity lives in
        // externalId + link — edits are never touched.
        val e = db.expenseDao().getAll().single()
        db.expenseDao().update(
            e.copy(merchant = "EDITADO", userEdited = true)
        )
        val c = analyze(batch(row("tx-1"))).single()
        assertEquals(TrCsvImport.Bucket.ALREADY_IMPORTED, c.bucket)
        assertEquals(
            "EDITADO", db.expenseDao().getAll().single().merchant
        )
        assertEquals(1, db.reconDao().allLinks().size)
    }

    // ---------- 8. durable veto ----------

    @Test
    fun `persisted veto keeps the notification separate`() = runBlocking {
        val csvId = csvExpense("tx-1")
        db.reconDao().insertVeto(
            ReconVetoEntity(transactionId = "tx-1", expenseId = csvId)
        )
        val r = notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "t1")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, db.expenseDao().getAll().size)
        assertEquals(0, db.reconDao().allLinks().size)
    }

    // ---------- 9. concurrency serialisation ----------

    @Test
    fun `concurrent captures absorb deterministically into one link`() =
        runBlocking {
            csvExpense("tx-1")
            // TR + Wallet of the same purchase racing: the capture
            // mutex serialises decide+write — exactly one link with
            // both provenances, one expense.
            listOf(
                async {
                    PaymentCapture.process(
                        db, trPkg, null,
                        "Gastaste 12,34 € en MERCADONA.",
                        emptySet(), "t1", dayMs + 60_000
                    )
                },
                async {
                    PaymentCapture.process(
                        db, walletPkg, "MERCADONA",
                        "12,34 € con Trade Republic Visa Card",
                        emptySet(), "w1", dayMs + 120_000
                    )
                }
            ).awaitAll()
            assertEquals(1, db.expenseDao().getAll().size)
            val link = db.reconDao().allLinks().single()
            assertEquals(TrCsvImport.LINK_KIND_CAPTURE, link.linkKind)
            assertTrue(link.sourcesAdded!!.contains(trPkg))
            assertTrue(link.sourcesAdded!!.contains(walletPkg))
        }

    // ---------- 10. backup v6 round-trip ----------

    @Test
    fun `backup v6 restore keeps capture link and identity`() = runBlocking {
        csvExpense("tx-1")
        notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "t1")
        notify(walletPkg, "12,34 € con Trade Republic Visa Card",
            title = "MERCADONA", key = "w1", postTime = dayMs + 600_000)

        val json = (BackupManager.export(db)
                as BackupManager.ExportResult.Success).json
        db.expenseDao().deleteAll()
        db.reconDao().deleteAllLinks()
        db.reconDao().deleteAllVetoes()
        val res = BackupManager.restore(db, json)
        assertTrue(res is BackupManager.RestoreResult.Success)

        val e = db.expenseDao().getAll().single()
        assertEquals("tx-1", e.externalId)
        val link = db.reconDao().linkForTx("tx-1")!!
        assertEquals(TrCsvImport.LINK_KIND_CAPTURE, link.linkKind)
        assertEquals(e.id, link.expenseId)
        assertTrue(link.captureEvents!!.contains(trPkg))
        assertTrue(link.captureEvents!!.contains(walletPkg))
        assertEquals("traderepublic", e.issuerEvidence)

        // Reimport after restore: externalId intact → ALREADY_IMPORTED.
        val c = analyze(batch(row("tx-1"))).single()
        assertEquals(TrCsvImport.Bucket.ALREADY_IMPORTED, c.bucket)
    }

    // ---------- 11. capture event association ----------

    @Test
    fun `absorbed event associates its capture record to the csv row`() =
        runBlocking {
            val csvId = csvExpense("tx-1")
            notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "t1")
            val events = db.captureEventDao().getAll()
            assertEquals(1, events.size)
            assertEquals(csvId, events.single().expenseId)
        }
}
