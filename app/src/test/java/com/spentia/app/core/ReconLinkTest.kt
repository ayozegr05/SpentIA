package com.spentia.app.core

import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.ReconVetoEntity
import com.spentia.app.data.parser.TrCsvParser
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
import java.time.LocalDate
import java.time.ZoneId

/**
 * RECON-01a regression suite: CSV↔notification linking on the import
 * path (matrix cases TR→CSV, TR+Wallet→CSV, other-bank veto, Wallet
 * without issuer evidence, twins, vetoes, reimport, backup round-trip)
 * against a real in-memory Room database. All fixtures are synthetic.
 */
@RunWith(RobolectricTestRunner::class)
class ReconLinkTest {

    private lateinit var db: SpentIADatabase

    private val trPkg = "de.traderepublic.app"
    private val walletPkg = "com.google.android.apps.walletnfcrel"
    private val otherBankPkg = "com.bbva.bbvacontigo"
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

    private fun notifExpense(
        pkg: String = trPkg,
        cents: Long = 1234,
        merchant: String? = "MERCADONA",
        rawText: String? = "Gastaste 12,34 € en MERCADONA",
        seen: String? = pkg,
        issuer: String? = null,
        note: String? = null,
        timestamp: Long = dayMs,
        fxDate: String? = day,
        chargeState: String? = null,
        type: String? = ExpenseType.EXPENSE
    ): Long = runBlocking {
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = cents, currency = "EUR", merchant = merchant,
                categoryId = null, sourcePackage = pkg, rawText = rawText,
                timestamp = timestamp, note = note, type = type,
                seenSources = seen, fxDate = fxDate,
                chargeState = chargeState, issuerEvidence = issuer
            )
        )
    }

    private fun row(
        txId: String,
        date: String = day,
        name: String? = "MERCADONA",
        cents: Long = -1234,
        desc: String? = "MERCADONA",
        lineNo: Int = txId.removePrefix("tx-").toIntOrNull() ?: 1
    ): TrCsvParser.Row = TrCsvParser.Row(
        lineNo = lineNo,
        timestampMs = LocalDate.parse(date).atTime(12, 0)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
        date = date, type = "CARD_TRANSACTION", name = name,
        amountCents = cents, currency = "EUR",
        originalAmountCents = null, originalCurrency = null,
        feeCents = null, taxCents = null,
        description = desc, transactionId = txId
    )

    private fun batch(vararg rows: TrCsvParser.Row) = TrCsvParser.Batch(
        rows = rows.toList(), rejected = emptyList(),
        unknownColumns = emptyList(),
        minDate = rows.minOf { it.date }, maxDate = rows.maxOf { it.date }
    )

    private fun reconState() = runBlocking {
        db.reconDao().deleteOrphanLinks(); db.reconDao().deleteOrphanVetoes()
        TrCsvImport.ReconState(
            linkedTxIds = db.reconDao().linkedTxIds().toSet(),
            linkedExpenseIds = db.reconDao().linkedExpenseIds().toSet(),
            vetoes = db.reconDao().vetoedPairs()
                .map { it.transactionId to it.expenseId }.toSet()
        )
    }

    private fun analyze(b: TrCsvParser.Batch) = runBlocking {
        TrCsvImport.analyze(
            b, db.expenseDao().getAll(), emptyList(), emptySet(), reconState()
        )
    }

    // ---------- 1. notification → CSV: the basic link ----------

    @Test
    fun `tr notification expense links with identical csv row`() = runBlocking {
        val expId = notifExpense()
        val r = row("tx-1")
        val c = analyze(batch(r)).single()
        assertEquals(TrCsvImport.Bucket.DUP_EXACT, c.bucket)
        assertTrue(c.link)
        assertTrue(c.selected)
        assertEquals(expId, c.matched!!.id)

        val res = TrCsvImport.commit(
            db, listOf(TrCsvImport.Selection(r, ExpenseType.EXPENSE, null, expId))
        )
        assertEquals(0, res.inserted.size)
        assertEquals(1, res.linked)

        val e = db.expenseDao().getById(expId)!!
        assertEquals(trPkg, e.sourcePackage) // never rewritten
        assertNull(e.externalId) // txid lives in recon_links, not the row
        assertTrue(e.seenSources!!.contains(TrCsvImport.SOURCE_PACKAGE))
        val link = db.reconDao().linkForTx("tx-1")!!
        assertEquals(expId, link.expenseId)
        assertEquals(TrCsvImport.LINK_KIND_IMPORT, link.linkKind)
        assertEquals("[]", link.captureEvents)
        // One movement total — the link created no row.
        assertEquals(1, db.expenseDao().getAll().size)
    }

    @Test
    fun `tr+wallet merged expense links and keeps both provenances`() = runBlocking {
        val expId = notifExpense(
            pkg = walletPkg, merchant = "MERCADONA",
            rawText = "MERCADONA 12,34 € con Trade Republic Visa Card",
            seen = "$trPkg,$walletPkg", issuer = "traderepublic"
        )
        val r = row("tx-1")
        assertTrue(analyze(batch(r)).single().link)
        TrCsvImport.commit(
            db, listOf(TrCsvImport.Selection(r, ExpenseType.EXPENSE, null, expId))
        )
        val e = db.expenseDao().getById(expId)!!
        listOf(trPkg, walletPkg, TrCsvImport.SOURCE_PACKAGE).forEach {
            assertTrue(e.seenSources!!.contains(it))
        }
    }

    // ---------- 2. provenance vetoes ----------

    @Test
    fun `other bank with same merchant date and amount is never linkable`() {
        notifExpense(pkg = otherBankPkg)
        val c = analyze(batch(row("tx-1"))).single()
        assertFalse(c.link)
        assertEquals(TrCsvImport.Bucket.DUP_EXACT, c.bucket)
    }

    @Test
    fun `wallet without issuer evidence is never linkable — manual note does not authorise`() {
        notifExpense(
            pkg = walletPkg, issuer = null,
            note = "pagado con Trade Republic" // manual text never proves issuer
        )
        val c = analyze(batch(row("tx-1"))).single()
        assertFalse(c.link)
        assertEquals(TrCsvImport.Bucket.DUP_EXACT, c.bucket)
    }

    @Test
    fun `wallet with observed tr issuer evidence is linkable`() {
        notifExpense(
            pkg = walletPkg,
            rawText = "MERCADONA 12,34 € con Trade Republic Visa Card",
            issuer = "traderepublic"
        )
        assertTrue(analyze(batch(row("tx-1"))).single().link)
    }

    @Test
    fun `bbva expense mentioning trade republic in text never links`() {
        // The bank package decides the institution — notification
        // text and issuerEvidence can NEVER lift another bank's veto.
        notifExpense(
            pkg = otherBankPkg,
            rawText = "Compra 12,34 € MERCADONA con Trade Republic Visa Card",
            issuer = "traderepublic"
        )
        val c = analyze(batch(row("tx-1"))).single()
        assertFalse(c.link)
        assertEquals(TrCsvImport.Bucket.DUP_EXACT, c.bucket)
    }

    @Test
    fun `contradictory bank provenances in seenSources never link`() {
        notifExpense(
            pkg = trPkg,
            seen = "$otherBankPkg,$trPkg" // two banks: contradictory
        )
        assertFalse(analyze(batch(row("tx-1"))).single().link)
    }

    @Test
    fun `unknown bank package with tr issuerEvidence never links`() {
        // An unrecognised package is a bank-like source: issuerEvidence
        // can only authorise Wallet intermediaries, never an unknown
        // institution.
        notifExpense(
            pkg = "com.fintech.unknown", issuer = "traderepublic"
        )
        assertFalse(analyze(batch(row("tx-1"))).single().link)
    }

    @Test
    fun `tr plus unknown package in seenSources is vetoed`() {
        // Every source must be accountable: a TR package accompanied
        // by an unrecognised (bank-like) source stays vetoed.
        notifExpense(pkg = trPkg, seen = "$trPkg,com.fintech.unknown")
        assertFalse(analyze(batch(row("tx-1"))).single().link)
    }

    @Test
    fun `unknown sourcePackage vetoes even when seenSources names tr`() {
        // The row's own sourcePackage counts: an unknown origin
        // cannot be laundered through a TR sources list.
        notifExpense(pkg = "com.fintech.unknown", seen = trPkg)
        assertFalse(analyze(batch(row("tx-1"))).single().link)
    }

    @Test
    fun `tr plus wallet in seenSources remains linkable`() {
        // Legitimate combination: TR bank + Wallet intermediary.
        notifExpense(
            pkg = walletPkg, seen = "$trPkg,$walletPkg",
            issuer = "traderepublic"
        )
        assertTrue(analyze(batch(row("tx-1"))).single().link)
    }

    @Test
    fun `pending and released holds are never linked`() {
        notifExpense(chargeState = "PENDING")
        notifExpense(chargeState = "RELEASED", timestamp = dayMs + 60_000)
        val c = analyze(batch(row("tx-1"))).single()
        assertFalse(c.link)
    }

    // ---------- 3. batch ambiguity ----------

    @Test
    fun `balanced twins pair deterministically one to one`() = runBlocking {
        val e1 = notifExpense(timestamp = dayMs)
        val e2 = notifExpense(timestamp = dayMs + 10_000)
        val r1 = row("tx-1")
        val r2 = row("tx-2")
        val cs = analyze(batch(r1, r2))
        assertTrue(cs.all { it.link })
        // Deterministic pairing by lineNo order ↔ (timestamp, id) order.
        val res = TrCsvImport.commit(
            db,
            cs.map {
                TrCsvImport.Selection(it.row, ExpenseType.EXPENSE, null, it.matched!!.id)
            }
        )
        assertEquals(2, res.linked)
        assertEquals(2, db.reconDao().allLinks().size)
        val byTx = db.reconDao().allLinks().associate { it.transactionId to it.expenseId }
        assertEquals(e1, byTx["tx-1"])
        assertEquals(e2, byTx["tx-2"])
    }

    @Test
    fun `one notification claimed by two identical csv rows links neither`() {
        notifExpense()
        val cs = analyze(batch(row("tx-1"), row("tx-2")))
        assertTrue(cs.none { it.link })
        assertTrue(cs.all { it.bucket == TrCsvImport.Bucket.DUP_EXACT })
    }

    @Test
    fun `empty merchant evidence on the expense side never satisfies strong`() {
        // merchant=null + rawText with no usable tokens: an empty
        // token set would pass the subset check vacuously — STRONG
        // requires merchant signal on BOTH sides.
        notifExpense(merchant = null, rawText = null)
        notifExpense(
            merchant = null, rawText = "123 456", timestamp = dayMs + 10_000
        )
        val cs = analyze(batch(row("tx-1")))
        assertTrue(cs.single().let { !it.link })
        assertEquals(TrCsvImport.Bucket.DUP_POSSIBLE, cs.single().bucket)
    }

    @Test
    fun `contradictory merchants never link`() {
        notifExpense(merchant = "MERCADONA NORTE", rawText = "en MERCADONA NORTE")
        val c = analyze(batch(row("tx-1", name = "MERCADONA SUR", desc = "MERCADONA SUR"))).single()
        assertFalse(c.link)
    }

    @Test
    fun `adjacent day is never a strong link`() {
        notifExpense()
        val c = analyze(batch(row("tx-1", date = "2026-01-11"))).single()
        assertFalse(c.link)
    }

    // ---------- 4. enrichment preserves user data ----------

    @Test
    fun `link only fills null fields and records fieldsAdded`() = runBlocking {
        val expId = notifExpense(
            merchant = null, rawText = "Gastaste 12,34 € en MERCADONA",
            note = "mi nota"
        )
        val r = row("tx-1")
        TrCsvImport.commit(
            db, listOf(TrCsvImport.Selection(r, ExpenseType.EXPENSE, null, expId))
        )
        val e = db.expenseDao().getById(expId)!!
        assertEquals("MERCADONA", e.merchant) // filled from CSV name
        assertEquals("mi nota", e.note) // user data untouched
        val link = db.reconDao().linkForTx("tx-1")!!
        assertNotNull(link.fieldsAdded)
        assertTrue(link.fieldsAdded!!.contains("merchant"))
        assertNotNull(link.csvSnapshot)
    }

    @Test
    fun `link never overwrites merchant category or user edits`() = runBlocking {
        val expId = notifExpense(merchant = "MERCADONA CENTRO")
        db.expenseDao().update(
            db.expenseDao().getById(expId)!!.copy(categoryId = 42, note = "nota")
        )
        val r = row("tx-1") // "MERCADONA" ⊆ expense identity → links
        TrCsvImport.commit(
            db, listOf(TrCsvImport.Selection(r, ExpenseType.EXPENSE, null, expId))
        )
        val e = db.expenseDao().getById(expId)!!
        assertNotNull(db.reconDao().linkForTx("tx-1"))
        assertEquals("MERCADONA CENTRO", e.merchant)
        assertEquals(42L, e.categoryId)
        assertEquals("nota", e.note)
    }

    // ---------- 5. idempotent reimport ----------

    @Test
    fun `reimport after link reports already imported`() = runBlocking {
        val expId = notifExpense()
        val r = row("tx-1")
        TrCsvImport.commit(
            db, listOf(TrCsvImport.Selection(r, ExpenseType.EXPENSE, null, expId))
        )
        // Same txid in a new file → ALREADY_IMPORTED via the link table
        // even though the expense row carries no externalId.
        val c2 = analyze(batch(row("tx-1", lineNo = 1))).single()
        assertEquals(TrCsvImport.Bucket.ALREADY_IMPORTED, c2.bucket)
        // And commit re-check: a stale selection cannot double-link.
        val res2 = TrCsvImport.commit(
            db, listOf(TrCsvImport.Selection(r, ExpenseType.EXPENSE, null, expId))
        )
        assertEquals(listOf("tx-1"), res2.skippedExternalIds)
        assertEquals(1, db.expenseDao().getAll().size)
        assertEquals(1, db.reconDao().allLinks().size)
    }

    @Test
    fun `expense edited after link keeps identity — reimport still skipped`() = runBlocking {
        val expId = notifExpense()
        TrCsvImport.commit(
            db, listOf(
                TrCsvImport.Selection(
                    row("tx-1"), ExpenseType.EXPENSE, null, expId
                )
            )
        )
        db.expenseDao().update(
            db.expenseDao().getById(expId)!!.copy(
                merchant = "EDITADO", timestamp = dayMs + 5 * 86_400_000,
                fxDate = "2026-01-20"
            )
        )
        val c = analyze(batch(row("tx-1"))).single()
        assertEquals(TrCsvImport.Bucket.ALREADY_IMPORTED, c.bucket)
    }

    // ---------- 6. vetoes ----------

    @Test
    fun `persisted veto blocks the suggested link`() = runBlocking {
        val expId = notifExpense()
        db.reconDao().insertVeto(
            ReconVetoEntity(transactionId = "tx-1", expenseId = expId)
        )
        val c = analyze(batch(row("tx-1"))).single()
        assertFalse(c.link)
    }

    // ---------- 7. transactional safety ----------

    @Test
    fun `stale link suggestion is skipped and reported, not imported`() = runBlocking {
        val expId = notifExpense()
        val r = row("tx-1")
        // Someone else links the expense first: the in-tx re-check must
        // refuse and REPORT — never silently import a duplicate.
        db.reconDao().insertLink(
            com.spentia.app.data.local.entity.ReconLinkEntity(
                transactionId = "other", expenseId = expId,
                linkKind = "import", matchTier = "STRONG"
            )
        )
        val res = TrCsvImport.commit(
            db, listOf(TrCsvImport.Selection(r, ExpenseType.EXPENSE, null, expId))
        )
        assertEquals(listOf("tx-1"), res.linkSkipped)
        assertEquals(0, res.linked)
        assertEquals(0, res.inserted.size)
        assertEquals(1, db.expenseDao().getAll().size)
    }

    @Test
    fun `second candidate appearing after the preview returns the row to review`() =
        runBlocking {
            val expId = notifExpense()
            val r = row("tx-1")
            val c = analyze(batch(r)).single()
            assertTrue(c.link)
            // A second STRONG candidate lands between preview and
            // commit: the authorisation is now ambiguous — the link
            // must be revoked, reported, and nothing imported.
            notifExpense(timestamp = dayMs + 30_000)
            val res = TrCsvImport.commit(
                db, listOf(
                    TrCsvImport.Selection(r, ExpenseType.EXPENSE, null, expId)
                )
            )
            assertEquals(0, res.linked)
            assertEquals(listOf("tx-1"), res.linkSkipped)
            assertEquals(0, res.inserted.size)
            assertTrue(db.reconDao().allLinks().isEmpty())
            assertEquals(2, db.expenseDao().getAll().size)
        }

    @Test
    fun `balanced twins at commit still link one to one`() = runBlocking {
        val e1 = notifExpense()
        val e2 = notifExpense(timestamp = dayMs + 10_000)
        val cs = analyze(batch(row("tx-1"), row("tx-2")))
        assertTrue(cs.all { it.link })
        val res = TrCsvImport.commit(
            db, cs.map {
                TrCsvImport.Selection(it.row, ExpenseType.EXPENSE, null, it.matched!!.id)
            }
        )
        assertEquals(2, res.linked)
        assertTrue(res.linkSkipped.isEmpty())
    }

    @Test
    fun `deselected twin still claims - deterministic pairing keeps the accepted link`() =
        runBlocking {
            val e1 = notifExpense()
            notifExpense(timestamp = dayMs + 10_000)
            val cs = analyze(batch(row("tx-1"), row("tx-2")))
            assertTrue(cs.all { it.link })
            // tx-2 is deselected BUT still part of the batch context:
            // the twin group stays balanced (2 rows ↔ 2 expenses) and
            // the deterministic pairing keeps tx-1 → e1 — the same
            // target the user accepted.
            val res = TrCsvImport.commit(
                db,
                listOf(
                    TrCsvImport.Selection(
                        cs[0].row, ExpenseType.EXPENSE, null, e1
                    )
                ),
                batchContext = listOf(cs[0].row, cs[1].row)
            )
            assertEquals(1, res.linked)
            assertEquals(e1, db.reconDao().linkForTx("tx-1")!!.expenseId)
        }

    @Test
    fun `deselected twin plus deleted expense stays ambiguous at commit`() =
        runBlocking {
            val e1 = notifExpense()
            val e2 = notifExpense(timestamp = dayMs + 10_000)
            val cs = analyze(batch(row("tx-1"), row("tx-2")))
            assertTrue(cs.all { it.link })
            // tx-2 deselected AND e2 deleted before confirm: both
            // rows now chase e1 — the deselected twin still claims
            // it, so the pair is NOT unique → revoked, reported.
            db.expenseDao().deleteById(e2)
            val res = TrCsvImport.commit(
                db,
                listOf(
                    TrCsvImport.Selection(
                        cs[0].row, ExpenseType.EXPENSE, null, e1
                    )
                ),
                batchContext = listOf(cs[0].row, cs[1].row)
            )
            assertEquals(0, res.linked)
            assertEquals(listOf("tx-1"), res.linkSkipped)
            assertTrue(db.reconDao().allLinks().isEmpty())
            assertEquals(1, db.expenseDao().getAll().size)
        }

    @Test
    fun `unrelated batch rows do not block a unique link at commit`() =
        runBlocking {
            val e1 = notifExpense()
            val r1 = row("tx-1")
            val other = row("tx-9", name = "CARREFOUR", desc = "CARREFOUR")
            val cs = analyze(batch(r1, other))
            assertTrue(cs[0].link)
            // The full batch claims nothing else: tx-1 → e1 stays
            // unique and links.
            val res = TrCsvImport.commit(
                db,
                listOf(TrCsvImport.Selection(r1, ExpenseType.EXPENSE, null, e1)),
                batchContext = listOf(r1, other)
            )
            assertEquals(1, res.linked)
            assertNotNull(db.reconDao().linkForTx("tx-1"))
        }

    @Test
    fun `deleted requested target is not re-linked arbitrarily`() =
        runBlocking {
            val e1 = notifExpense()
            val e2 = notifExpense(timestamp = dayMs + 10_000)
            val cs = analyze(batch(row("tx-1")))
            assertFalse(cs.single().link) // ambiguous at preview too
            // The user accepted tx-1 → e1, but e1 is deleted before
            // confirm: resolving to e2 is a DIFFERENT authorisation —
            // reported for review, never re-pointed silently.
            db.expenseDao().deleteById(e1)
            val res = TrCsvImport.commit(
                db, listOf(
                    TrCsvImport.Selection(
                        cs[0].row, ExpenseType.EXPENSE, null, e1
                    )
                )
            )
            assertEquals(0, res.linked)
            assertEquals(listOf("tx-1"), res.linkSkipped)
            assertTrue(db.reconDao().allLinks().isEmpty())
            assertNotNull(db.expenseDao().getById(e2))
        }

    @Test
    fun `twin group becoming unbalanced at commit revokes both links`() =
        runBlocking {
            val e1 = notifExpense()
            val e2 = notifExpense(timestamp = dayMs + 10_000)
            val cs = analyze(batch(row("tx-1"), row("tx-2")))
            assertTrue(cs.all { it.link })
            // A third identical expense lands before the commit:
            // 2 rows ↔ 3 candidates is a disequilibrium — neither
            // row links and both are reported for review.
            notifExpense(timestamp = dayMs + 20_000)
            val res = TrCsvImport.commit(
                db, cs.map {
                    TrCsvImport.Selection(
                        it.row, ExpenseType.EXPENSE, null, it.matched!!.id
                    )
                }
            )
            assertEquals(0, res.linked)
            assertEquals(setOf("tx-1", "tx-2"), res.linkSkipped.toSet())
            assertEquals(0, res.inserted.size)
            assertTrue(db.reconDao().allLinks().isEmpty())
        }

    @Test
    fun `vetoed link selection is skipped while a valid one links`() = runBlocking {
        val expId = notifExpense()
        val exp2 = notifExpense(
            merchant = "CARREFOUR", rawText = "Gastaste en CARREFOUR",
            timestamp = dayMs + 20_000
        )
        val good = row("tx-1")
        val bad = row("tx-2", name = "CARREFOUR", desc = "CARREFOUR")
        db.reconDao().insertVeto(
            ReconVetoEntity(transactionId = "tx-2", expenseId = exp2)
        )
        val res = TrCsvImport.commit(
            db,
            listOf(
                TrCsvImport.Selection(good, ExpenseType.EXPENSE, null, expId),
                TrCsvImport.Selection(bad, ExpenseType.EXPENSE, null, exp2)
            )
        )
        // tx-1 linked; tx-2 vetoed at commit → linkSkipped, not inserted.
        assertEquals(1, res.linked)
        assertEquals(listOf("tx-2"), res.linkSkipped)
        assertEquals(0, res.inserted.size)
        assertEquals(2, db.expenseDao().getAll().size)
        assertEquals(1, db.reconDao().allLinks().size)
    }

    // ---------- 8. capture persists issuerEvidence ----------

    @Test
    fun `capture persists issuer token from the real notification`() = runBlocking {
        val r = PaymentCapture.process(
            db, walletPkg, "MERCADONA",
            "12,34 € con Trade Republic Visa Card",
            postTime = dayMs
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val e = (r as PaymentCapture.CaptureResult.Inserted).expense
        assertEquals("traderepublic", e.issuerEvidence)
        // And a plain bank notification names no issuer in text.
        val r2 = PaymentCapture.process(
            db, trPkg, null, "Gastaste 5,00 € en OTRA COSA",
            postTime = dayMs + 10_000
        )
        assertTrue(r2 is PaymentCapture.CaptureResult.Inserted)
        assertNull((r2 as PaymentCapture.CaptureResult.Inserted).expense.issuerEvidence)
    }

    @Test
    fun `merchant named trade republic without card clause stores no issuer`() =
        runBlocking {
            // A mere textual mention — even a merchant literally
            // called "Trade Republic" — is NOT issuer evidence; only
            // the Wallet card clause accredits the card.
            val r = PaymentCapture.process(
                db, walletPkg, "Trade Republic", "12,34 €",
                postTime = dayMs
            )
            assertTrue(r is PaymentCapture.CaptureResult.Inserted)
            assertNull(
                (r as PaymentCapture.CaptureResult.Inserted).expense.issuerEvidence
            )
        }

    @Test
    fun `fake card clause mid-text never accredits tr`() = runBlocking {
        // Mandatory counterexample: a merchant embedding a card-like
        // phrase must not be read as the card issuer — only the REAL
        // trailing clause counts ("con BBVA Visa Card"), so the
        // evidence is BBVA, never TR.
        val r = PaymentCapture.process(
            db, walletPkg, "Compra",
            "Compra en Café 12,34 € con Trade Republic Visa Store " +
                "con BBVA Visa Card",
            postTime = dayMs
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val e = (r as PaymentCapture.CaptureResult.Inserted).expense
        assertEquals("bbva", e.issuerEvidence)
    }

    @Test
    fun `wallet card clause without issuer or brand stores no issuer`() =
        runBlocking {
            // "con Visa Card" names no issuer; "con Trade Republic
            // Card" lacks a recognised brand — both unrecognised
            // formats → null.
            val r = PaymentCapture.process(
                db, walletPkg, "Café", "12,34 € con Visa Card",
                postTime = dayMs
            )
            assertTrue(r is PaymentCapture.CaptureResult.Inserted)
            assertNull(
                (r as PaymentCapture.CaptureResult.Inserted).expense.issuerEvidence
            )
            val r2 = PaymentCapture.process(
                db, walletPkg, "Café", "9,99 € con Trade Republic Card",
                postTime = dayMs + 10_000
            )
            assertTrue(r2 is PaymentCapture.CaptureResult.Inserted)
            assertNull(
                (r2 as PaymentCapture.CaptureResult.Inserted).expense.issuerEvidence
            )
        }

    @Test
    fun `wallet card clause accredits other issuers honestly`() =
        runBlocking {
            val r = PaymentCapture.process(
                db, walletPkg, "Café", "5,00 € con BBVA Visa Card",
                postTime = dayMs
            )
            assertTrue(r is PaymentCapture.CaptureResult.Inserted)
            assertEquals(
                "bbva",
                (r as PaymentCapture.CaptureResult.Inserted).expense.issuerEvidence
            )
        }

    @Test
    fun `wallet card clause naming two issuers accredits nothing`() =
        runBlocking {
            // Two incompatible issuers in one clause → ambiguous →
            // null, whichever order they appear.
            val r = PaymentCapture.process(
                db, walletPkg, "Compra",
                "Compra en Café 12,34 € con BBVA / Trade Republic Visa Card",
                postTime = dayMs
            )
            assertTrue(r is PaymentCapture.CaptureResult.Inserted)
            assertNull(
                (r as PaymentCapture.CaptureResult.Inserted).expense.issuerEvidence
            )
            val r2 = PaymentCapture.process(
                db, walletPkg, "Compra",
                "Compra en Café 9,99 € con Trade Republic / BBVA Visa Card",
                postTime = dayMs + 10_000
            )
            assertTrue(r2 is PaymentCapture.CaptureResult.Inserted)
            assertNull(
                (r2 as PaymentCapture.CaptureResult.Inserted).expense.issuerEvidence
            )
        }

    @Test
    fun `wallet card clause naming an unknown bank accredits nothing`() =
        runBlocking {
            // One recognised issuer + one unrecognised name: the
            // clause is not a complete single designation → null,
            // in either order.
            val r = PaymentCapture.process(
                db, walletPkg, "Compra",
                "Compra en Café 12,34 € con Trade Republic / " +
                    "Banco Desconocido Visa Card",
                postTime = dayMs
            )
            assertTrue(r is PaymentCapture.CaptureResult.Inserted)
            assertNull(
                (r as PaymentCapture.CaptureResult.Inserted).expense.issuerEvidence
            )
            val r2 = PaymentCapture.process(
                db, walletPkg, "Compra",
                "Compra en Café 9,99 € con Banco Desconocido / " +
                    "Trade Republic Visa Card",
                postTime = dayMs + 10_000
            )
            assertTrue(r2 is PaymentCapture.CaptureResult.Inserted)
            assertNull(
                (r2 as PaymentCapture.CaptureResult.Inserted).expense.issuerEvidence
            )
        }

    // ---------- 9. backup v6 round-trip ----------

    @Test
    fun `backup v7 exports and restores links vetoes and issuerEvidence`() = runBlocking {
        val expId = notifExpense(issuer = "traderepublic")
        TrCsvImport.commit(
            db, listOf(
                TrCsvImport.Selection(
                    row("tx-1"), ExpenseType.EXPENSE, null, expId
                )
            )
        )
        val other = notifExpense(timestamp = dayMs + 30_000)
        db.reconDao().insertVeto(
            ReconVetoEntity(transactionId = "tx-9", expenseId = other)
        )

        val json = (BackupManager.export(db) as BackupManager.ExportResult.Success).json
        assertTrue(json.contains("\"version\":7"))
        assertTrue(json.contains("reconLinks"))
        assertTrue(json.contains("reconVetoes"))

        // Wipe and restore.
        db.expenseDao().deleteAll()
        db.reconDao().deleteAllLinks()
        db.reconDao().deleteAllVetoes()
        val r = BackupManager.restore(db, json)
        assertTrue(r is BackupManager.RestoreResult.Success)

        val link = db.reconDao().linkForTx("tx-1")!!
        assertEquals(expId, link.expenseId)
        assertNotNull(link.csvSnapshot)
        assertEquals(1, db.reconDao().allVetoes().size)
        val e = db.expenseDao().getById(expId)!!
        assertEquals("traderepublic", e.issuerEvidence)
        // Reimport of the same CSV stays idempotent after restore.
        val c = analyze(batch(row("tx-1"))).single()
        assertEquals(TrCsvImport.Bucket.ALREADY_IMPORTED, c.bucket)
    }

    @Test
    fun `restore drops links whose expense is absent from the file`() = runBlocking {
        val expId = notifExpense()
        db.reconDao().insertLink(
            com.spentia.app.data.local.entity.ReconLinkEntity(
                transactionId = "tx-1", expenseId = expId,
                linkKind = "import", matchTier = "STRONG"
            )
        )
        val json = (BackupManager.export(db) as BackupManager.ExportResult.Success).json
        // Remove the expense and rebuild a v6 file without it.
        db.expenseDao().deleteById(expId)
        val orphanJson = json.replace(
            """"expenseId":$expId""", """"expenseId":9999"""
        )
        val r = BackupManager.restore(db, orphanJson)
        assertTrue(r is BackupManager.RestoreResult.Success)
        assertTrue(db.reconDao().allLinks().isEmpty())
    }
}
