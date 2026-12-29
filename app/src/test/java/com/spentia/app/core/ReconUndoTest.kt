package com.spentia.app.core

import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.ReconLinkEntity
import com.spentia.app.data.local.entity.ReconVetoEntity
import com.spentia.app.data.parser.TrCsvParser
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.data.repository.ExpenseRepository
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
import java.time.LocalDate
import java.time.ZoneId

/**
 * RECON-01c regression suite: undo of CSV↔notification links in both
 * canonical directions. 'import' links free the txid on separate and
 * materialise the CSV row from csvSnapshot; 'capture' links keep the
 * CSV canonical row intact, revert only the link's contributions and
 * materialise the absorbed notifications as ONE expense. Every
 * separation writes a durable veto; snapshots insufficient to
 * materialise refuse without fabricating data. Synthetic fixtures
 * only — links are produced through the real commit/capture paths.
 */
@RunWith(RobolectricTestRunner::class)
class ReconUndoTest {

    private lateinit var db: SpentIADatabase

    private val trPkg = "de.traderepublic.app"
    private val walletPkg = "com.google.android.apps.walletnfcrel"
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

    private fun csvExpense(
        txId: String = "tx-1",
        cents: Long = 1234
    ): Long = runBlocking {
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = cents, currency = "EUR",
                merchant = "MERCADONA", categoryId = null,
                sourcePackage = TrCsvImport.SOURCE_PACKAGE,
                rawText = "MERCADONA", timestamp = dayMs,
                type = ExpenseType.EXPENSE,
                seenSources = TrCsvImport.SOURCE_PACKAGE,
                fxDate = day, externalId = txId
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

    private fun row(
        txId: String = "tx-1",
        origCents: Long? = null,
        origCur: String? = null
    ) = TrCsvParser.Row(
        lineNo = 1, timestampMs = dayMs, date = day,
        type = "CARD_TRANSACTION", name = "MERCADONA",
        amountCents = -1234, currency = "EUR",
        originalAmountCents = origCents, originalCurrency = origCur,
        feeCents = null, taxCents = null,
        description = "MERCADONA", transactionId = txId
    )

    private fun batch(r: TrCsvParser.Row) = TrCsvParser.Batch(
        rows = listOf(r), rejected = emptyList(), unknownColumns = emptyList(),
        minDate = r.date, maxDate = r.date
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

    /** Notification expense, then a real import commit that links the
     *  CSV row to it — returns (expenseId, linkId). */
    private fun importLink(
        txId: String = "tx-1",
        r: TrCsvParser.Row = row(txId)
    ): Pair<Long, Long> {
        notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "n-$txId")
        val c = analyze(batch(r)).single()
        assertTrue("candidate should propose the link", c.link)
        runBlocking {
            TrCsvImport.commit(
                db,
                listOf(
                    TrCsvImport.Selection(
                        c.row, ExpenseType.EXPENSE, null, c.matched!!.id
                    )
                ),
                batchContext = listOf(c.row)
            )
        }
        val link = runBlocking { db.reconDao().linkForTx(txId) }!!
        assertEquals(TrCsvImport.LINK_KIND_IMPORT, link.linkKind)
        return link.expenseId to link.id
    }

    private fun captureLink(txId: String = "tx-1"): Pair<Long, Long> {
        val csvId = csvExpense(txId)
        notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "t-$txId")
        val link = runBlocking { db.reconDao().linkForTx(txId) }!!
        assertEquals(TrCsvImport.LINK_KIND_CAPTURE, link.linkKind)
        return csvId to link.id
    }

    private fun vetoPairs() = runBlocking {
        db.reconDao().vetoedPairs()
            .map { it.transactionId to it.expenseId }.toSet()
    }

    // ---------- Case A: undo 'import' ----------

    @Test
    fun `undo import separate frees txid vetoes pair and reverts fields`() =
        runBlocking {
            val (eId, linkId) = importLink(r = row(origCents = -299, origCur = "USD"))
            // The link filled what the notification lacked.
            val linked = db.expenseDao().getById(eId)!!
            assertEquals(-299L, linked.originalAmountCents)
            assertEquals("USD", linked.originalCurrency)
            assertTrue(linked.seenSources!!.contains(TrCsvImport.SOURCE_PACKAGE))

            val res = ReconUndo.separate(db, linkId)
            assertTrue(res is ReconUndo.Result.Separated)
            assertEquals(emptyList<String>(), (res as ReconUndo.Result.Separated).conflicts)

            val e = db.expenseDao().getById(eId)!!
            assertNull(e.originalAmountCents)
            assertNull(e.originalCurrency)
            assertFalse(e.seenSources!!.contains(TrCsvImport.SOURCE_PACKAGE))
            assertNull(db.reconDao().linkForTx("tx-1"))
            assertTrue(("tx-1" to eId) in vetoPairs())

            // The freed txid is offered again — importable, NEVER
            // auto-linked to the vetoed expense (it may still be
            // shown as a plain same-day dup candidate).
            val c = analyze(batch(row())).single()
            assertTrue(c.bucket != TrCsvImport.Bucket.ALREADY_IMPORTED)
            assertFalse(c.link)
        }

    @Test
    fun `undo import materialize creates csv expense and keeps veto`() =
        runBlocking {
            val (eId, linkId) = importLink()

            val res = ReconUndo.materialize(db, linkId)
            assertTrue(res is ReconUndo.Result.Materialized)
            val mat = (res as ReconUndo.Result.Materialized).newExpenseId

            assertEquals(2, db.expenseDao().getAll().size)
            val csv = db.expenseDao().getById(mat)!!
            assertEquals("tx-1", csv.externalId)
            assertEquals(TrCsvImport.SOURCE_PACKAGE, csv.sourcePackage)
            assertEquals(1234L, csv.amountCents)
            assertEquals(day, csv.fxDate)
            // The notification expense stays canonical and untouched.
            assertNull(db.expenseDao().getById(eId)!!.externalId)
            assertNull(db.reconDao().linkForTx("tx-1"))
            assertTrue(("tx-1" to eId) in vetoPairs())

            // Reimport reports ALREADY_IMPORTED through externalId.
            val c = analyze(batch(row())).single()
            assertEquals(TrCsvImport.Bucket.ALREADY_IMPORTED, c.bucket)
        }

    @Test
    fun `undo import separate then reimport never re-links the vetoed pair`() =
        runBlocking {
            val (eId, linkId) = importLink()
            ReconUndo.separate(db, linkId)
            // Even with the txid free, a full reimport cannot auto-link
            // the pair again — the CSV imports as its own movement.
            val c = analyze(batch(row())).single()
            assertTrue(c.bucket != TrCsvImport.Bucket.ALREADY_IMPORTED)
            assertFalse(c.link)
            runBlocking {
                TrCsvImport.commit(
                    db,
                    listOf(TrCsvImport.Selection(c.row, ExpenseType.EXPENSE, null)),
                    batchContext = listOf(c.row)
                )
            }
            assertEquals(2, db.expenseDao().getAll().size)
            assertNull(db.reconDao().linkForTx("tx-1"))
            assertTrue(("tx-1" to eId) in vetoPairs())
        }

    // ---------- Case B: undo 'capture' ----------

    @Test
    fun `undo capture separate reverts provenance keeps txid`() = runBlocking {
        val (csvId, linkId) = captureLink()
        notify(
            walletPkg, "12,34 € con Trade Republic Visa Card",
            title = "MERCADONA", key = "w1", postTime = dayMs + 600_000
        )
        assertEquals(
            "traderepublic", db.expenseDao().getById(csvId)!!.issuerEvidence
        )

        val res = ReconUndo.separate(db, linkId)
        assertTrue(res is ReconUndo.Result.Separated)

        val e = db.expenseDao().getById(csvId)!!
        assertEquals("tx-1", e.externalId) // txid NEVER freed
        assertEquals(
            TrCsvImport.SOURCE_PACKAGE, e.seenSources
        ) // tr + wallet removed surgically
        assertNull(e.issuerEvidence)
        assertNull(db.reconDao().linkForTx("tx-1"))
        assertTrue(("tx-1" to csvId) in vetoPairs())

        // The veto also blocks a NEW event absorbing into the row.
        val r = notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "t2",
            postTime = dayMs + 900_000)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)

        // Reimport is still ALREADY_IMPORTED — externalId intact.
        val c = analyze(batch(row())).single()
        assertEquals(TrCsvImport.Bucket.ALREADY_IMPORTED, c.bucket)
    }

    @Test
    fun `undo capture materialize groups tr plus wallet as one expense`() =
        runBlocking {
            val (csvId, linkId) = captureLink()
            notify(
                walletPkg, "12,34 € con Trade Republic Visa Card",
                title = "MERCADONA", key = "w1", postTime = dayMs + 600_000
            )

            val res = ReconUndo.materialize(db, linkId)
            assertTrue(res is ReconUndo.Result.Materialized)
            val mat = (res as ReconUndo.Result.Materialized).newExpenseId

            // Exactly 2 movements — never one expense per notification.
            assertEquals(2, db.expenseDao().getAll().size)
            val e = db.expenseDao().getById(mat)!!
            assertEquals(trPkg, e.sourcePackage)
            assertNull(e.externalId)
            assertEquals(1234L, e.amountCents)
            assertEquals("MERCADONA", e.merchant)
            assertEquals(dayMs + 60_000, e.timestamp) // oldest postTime
            assertTrue(e.seenSources!!.contains(trPkg))
            assertTrue(e.seenSources!!.contains(walletPkg))
            assertFalse(e.seenSources!!.contains(TrCsvImport.SOURCE_PACKAGE))
            // The Wallet event's validated card-issuer evidence moves
            // to the materialised movement — never lost, never invented.
            assertEquals("traderepublic", e.issuerEvidence)

            val canon = db.expenseDao().getById(csvId)!!
            assertEquals("tx-1", canon.externalId)
            assertEquals(TrCsvImport.SOURCE_PACKAGE, canon.seenSources)
            assertNull(canon.issuerEvidence)

            assertNull(db.reconDao().linkForTx("tx-1"))
            // The veto follows the materialised movement.
            assertTrue(("tx-1" to mat) in vetoPairs())
            assertFalse(("tx-1" to csvId) in vetoPairs())

            val c = analyze(batch(row())).single()
            assertEquals(TrCsvImport.Bucket.ALREADY_IMPORTED, c.bucket)
        }

    @Test
    fun `undo capture materialize only notification side splits`() =
        runBlocking {
            val (csvId, linkId) = captureLink()
            val res = ReconUndo.materialize(db, linkId)
            assertTrue(res is ReconUndo.Result.Materialized)
            assertEquals(2, db.expenseDao().getAll().size)
            val e = db.expenseDao().getById(
                (res as ReconUndo.Result.Materialized).newExpenseId
            )!!
            assertEquals(trPkg, e.seenSources)
            assertTrue(("tx-1" to e.id) in vetoPairs())
            assertFalse(("tx-1" to csvId) in vetoPairs())
        }

    @Test
    fun `wallet tr single source materialize keeps issuer evidence`() =
        runBlocking {
            csvExpense("tx-1")
            notify(
                walletPkg, "12,34 € con Trade Republic Visa Card",
                title = "MERCADONA", key = "w1"
            )
            val link = db.reconDao().linkForTx("tx-1")!!
            // The canonical row gained the evidence through the link.
            assertEquals(
                "traderepublic",
                db.expenseDao().getById(link.expenseId)!!.issuerEvidence
            )

            val res = ReconUndo.materialize(db, link.id)
            assertTrue(res is ReconUndo.Result.Materialized)
            val e = db.expenseDao().getById(
                (res as ReconUndo.Result.Materialized).newExpenseId
            )!!
            assertEquals(walletPkg, e.sourcePackage)
            assertEquals(walletPkg, e.seenSources)
            // The validated card evidence follows the movement.
            assertEquals("traderepublic", e.issuerEvidence)
            // …and the canonical CSV row reverts it honestly.
            assertNull(
                db.expenseDao().getById(link.expenseId)!!.issuerEvidence
            )
        }

    @Test
    fun `timezone change between link and undo keeps original fxDate`() =
        runBlocking {
            csvExpense("tx-1")
            // Absorbed at 23:59 of the CSV day in the capture zone.
            val latePost = LocalDate.parse(day).atTime(23, 59)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            notify(trPkg, "Gastaste 12,34 € en MERCADONA.",
                key = "t1", postTime = latePost)
            val link = db.reconDao().linkForTx("tx-1")!!
            // The event record persisted the frozen FX day.
            assertTrue(link.captureEvents!!.contains(day))

            val original = java.util.TimeZone.getDefault()
            try {
                // Auckland (UTC+13): the same instant is the NEXT day —
                // a naive recompute would silently re-date the row.
                java.util.TimeZone.setDefault(
                    java.util.TimeZone.getTimeZone("Pacific/Auckland")
                )
                val res = ReconUndo.materialize(db, link.id)
                assertTrue(res is ReconUndo.Result.Materialized)
                val e = db.expenseDao().getById(
                    (res as ReconUndo.Result.Materialized).newExpenseId
                )!!
                assertEquals(day, e.fxDate) // original day, not +1
                assertEquals(latePost, e.timestamp)
            } finally {
                java.util.TimeZone.setDefault(original)
            }
        }

    // ---------- Edit protection ----------

    @Test
    fun `user edit after the link beats the field reversal`() = runBlocking {
        val (eId, linkId) = importLink(r = row(origCents = -299, origCur = "USD"))
        // The user edits the original amount AFTER the link wrote it.
        db.expenseDao().update(
            db.expenseDao().getById(eId)!!.copy(
                originalAmountCents = -450, userEdited = true
            )
        )

        val res = ReconUndo.separate(db, linkId)
        assertTrue(res is ReconUndo.Result.Separated)
        assertEquals(
            listOf("originalAmount"),
            (res as ReconUndo.Result.Separated).conflicts
        )
        val e = db.expenseDao().getById(eId)!!
        // The PAIR is preserved — reverting half of it would corrupt
        // the FX record.
        assertEquals(-450L, e.originalAmountCents)
        assertEquals("USD", e.originalCurrency)
    }

    @Test
    fun `diverged issuer evidence is kept and reported as conflict`() =
        runBlocking {
            val (csvId, linkId) = captureLink()
            notify(
                walletPkg, "12,34 € con Trade Republic Visa Card",
                title = "MERCADONA", key = "w1", postTime = dayMs + 600_000
            )
            // Later evidence displaced the link-introduced value.
            db.expenseDao().update(
                db.expenseDao().getById(csvId)!!.copy(issuerEvidence = "bbva")
            )

            val res = ReconUndo.separate(db, linkId)
            assertTrue(res is ReconUndo.Result.Separated)
            assertTrue(
                "issuerEvidence" in
                    (res as ReconUndo.Result.Separated).conflicts
            )
            assertEquals(
                "bbva", db.expenseDao().getById(csvId)!!.issuerEvidence
            )
        }

    @Test
    fun `separate removes only the link source keeping later provenance`() =
        runBlocking {
            // TR + Wallet merge FIRST (dedup), then the CSV link adds
            // the csv source on top.
            notify(trPkg, "Gastaste 12,34 € en MERCADONA.", key = "n1")
            notify(
                walletPkg, "12,34 € con Trade Republic Visa Card",
                title = "MERCADONA", key = "w1", postTime = dayMs + 300_000
            )
            val c = analyze(batch(row())).single()
            assertTrue(c.link)
            runBlocking {
                TrCsvImport.commit(
                    db,
                    listOf(
                        TrCsvImport.Selection(
                            c.row, ExpenseType.EXPENSE, null, c.matched!!.id
                        )
                    ),
                    batchContext = listOf(c.row)
                )
            }
            val link = db.reconDao().linkForTx("tx-1")!!
            val e = db.expenseDao().getById(link.expenseId)!!
            assertTrue(e.seenSources!!.contains(TrCsvImport.SOURCE_PACKAGE))
            assertTrue(e.seenSources!!.contains(trPkg))
            assertTrue(e.seenSources!!.contains(walletPkg))

            ReconUndo.separate(db, link.id)
            val reverted = db.expenseDao().getById(link.expenseId)!!
            // Only the CSV source is removed — tr + wallet stay.
            assertFalse(
                reverted.seenSources!!.contains(TrCsvImport.SOURCE_PACKAGE)
            )
            assertTrue(reverted.seenSources!!.contains(trPkg))
            assertTrue(reverted.seenSources!!.contains(walletPkg))
        }

    // ---------- Durability ----------

    @Test
    fun `veto survives backup restore and still blocks the pair`() =
        runBlocking {
            val (_, linkId) = importLink()
            ReconUndo.separate(db, linkId)

            val json = (BackupManager.export(db)
                    as BackupManager.ExportResult.Success).json
            db.expenseDao().deleteAll()
            db.reconDao().deleteAllLinks()
            db.reconDao().deleteAllVetoes()
            assertTrue(
                BackupManager.restore(db, json)
                    is BackupManager.RestoreResult.Success
            )

            assertEquals(1, db.reconDao().allVetoes().size)
            val e = db.expenseDao().getAll().single()
            assertTrue(("tx-1" to e.id) in vetoPairs())
            val c = analyze(batch(row())).single()
            assertTrue(c.bucket != TrCsvImport.Bucket.ALREADY_IMPORTED)
            assertFalse(c.link)
        }

    @Test
    fun `revoking the veto makes the pair evaluable again`() = runBlocking {
        val (_, linkId) = importLink()
        ReconUndo.separate(db, linkId)
        val veto = db.reconDao().allVetoes().single()

        ReconUndo.revokeVeto(db, veto.id)
        assertEquals(0, db.reconDao().allVetoes().size)

        val c = analyze(batch(row())).single()
        assertTrue(c.link)
        assertNotNull(c.matched)
    }

    @Test
    fun `deleting the expense cascades its link and veto`() = runBlocking {
        val (eId, linkId) = importLink()
        ReconUndo.separate(db, linkId)
        assertEquals(1, db.reconDao().allVetoes().size)

        ExpenseRepository(db.expenseDao(), db).deleteById(eId)
        assertEquals(0, db.reconDao().allLinks().size)
        assertEquals(0, db.reconDao().allVetoes().size)
    }

    // ---------- Refusals and atomicity ----------

    @Test
    fun `insufficient snapshot refuses materialization without writes`() =
        runBlocking {
            val csvId = csvExpense()
            // Link row written by hand with no usable captureEvents —
            // materialisation must refuse, never fabricate.
            db.reconDao().insertLink(
                ReconLinkEntity(
                    transactionId = "tx-1", expenseId = csvId,
                    linkKind = TrCsvImport.LINK_KIND_CAPTURE,
                    matchTier = "STRONG", captureEvents = "[]"
                )
            )
            val link = db.reconDao().linkForTx("tx-1")!!
            val res = ReconUndo.materialize(db, link.id)
            assertTrue(res is ReconUndo.Result.InsufficientSnapshot)
            assertEquals(1, db.expenseDao().getAll().size)
            assertNotNull(db.reconDao().linkForTx("tx-1"))
            assertEquals(0, db.reconDao().allVetoes().size)
            // Separate is still available — nothing is fabricated.
            assertTrue(
                ReconUndo.separate(db, link.id)
                    is ReconUndo.Result.Separated
            )
        }

    @Test
    fun `legacy link without fxDate refuses after a manual date edit`() =
        runBlocking {
            val csvId = csvExpense()
            // A link written before fxDate was persisted on the event
            // record — captureEvents carries no historical day.
            db.reconDao().insertLink(
                ReconLinkEntity(
                    transactionId = "tx-1", expenseId = csvId,
                    linkKind = TrCsvImport.LINK_KIND_CAPTURE,
                    matchTier = "STRONG",
                    captureEvents = """[{"pkg":"$trPkg",""" +
                        """"postTime":${dayMs + 60_000},""" +
                        """"amountCents":1234,"currency":"EUR",""" +
                        """"merchant":"MERCADONA","rawText":"x"}]"""
                )
            )
            // The user edits the canonical row's date AFTER the link —
            // canon.fxDate is no longer the historical capture day.
            db.expenseDao().update(
                db.expenseDao().getById(csvId)!!.copy(
                    fxDate = "2026-01-12", userEdited = true
                )
            )

            val link = db.reconDao().linkForTx("tx-1")!!
            val res = ReconUndo.materialize(db, link.id)
            // No reliable capture day → refuse rather than fabricate.
            assertTrue(res is ReconUndo.Result.InsufficientSnapshot)
            assertEquals(1, db.expenseDao().getAll().size)
            assertNotNull(db.reconDao().linkForTx("tx-1"))
            assertEquals(0, db.reconDao().allVetoes().size)
            // The user's edit is preserved exactly.
            val canon = db.expenseDao().getById(csvId)!!
            assertEquals("2026-01-12", canon.fxDate)
            assertTrue(canon.userEdited)
        }

    @Test
    fun `import link without csv snapshot refuses materialization`() =
        runBlocking {
            val eId = runBlocking {
                db.expenseDao().insert(
                    ExpenseEntity(
                        amountCents = 1234, currency = "EUR",
                        merchant = "MERCADONA", categoryId = null,
                        sourcePackage = trPkg, rawText = "x",
                        timestamp = dayMs, type = ExpenseType.EXPENSE,
                        seenSources = trPkg
                    )
                )
            }
            db.reconDao().insertLink(
                ReconLinkEntity(
                    transactionId = "tx-1", expenseId = eId,
                    linkKind = TrCsvImport.LINK_KIND_IMPORT,
                    matchTier = "STRONG", csvSnapshot = null
                )
            )
            val link = db.reconDao().linkForTx("tx-1")!!
            val res = ReconUndo.materialize(db, link.id)
            assertTrue(res is ReconUndo.Result.InsufficientSnapshot)
            assertEquals(1, db.expenseDao().getAll().size)
            assertNotNull(db.reconDao().linkForTx("tx-1"))
        }

    @Test
    fun `a mid transaction failure rolls back every write`() = runBlocking {
        val (eId, linkId) = importLink(r = row(origCents = -299, origCur = "USD"))
        // A veto for the same pair already exists → the veto insert
        // fails on UNIQUE(transactionId, expenseId) mid-transaction.
        db.reconDao().insertVeto(
            ReconVetoEntity(transactionId = "tx-1", expenseId = eId)
        )

        val res = ReconUndo.separate(db, linkId)
        assertTrue(res is ReconUndo.Result.Failed)

        // NOTHING was written: link intact, introduced fields kept,
        // veto count unchanged.
        assertNotNull(db.reconDao().linkForTx("tx-1"))
        assertEquals(1, db.reconDao().allVetoes().size)
        val e = db.expenseDao().getById(eId)!!
        assertEquals(-299L, e.originalAmountCents)
        assertTrue(e.seenSources!!.contains(TrCsvImport.SOURCE_PACKAGE))
    }

    @Test
    fun `undo on a missing link reports not found`() = runBlocking {
        assertEquals(
            ReconUndo.Result.NotFound, ReconUndo.separate(db, 999)
        )
        assertEquals(
            ReconUndo.Result.NotFound, ReconUndo.materialize(db, 999)
        )
    }
}
