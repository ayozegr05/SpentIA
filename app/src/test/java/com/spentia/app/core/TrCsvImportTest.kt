package com.spentia.app.core

import androidx.room.Room
import androidx.room.withTransaction
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.parser.TrCsvParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.LocalDate
import java.time.ZoneId

/**
 * CSV-01: classification, review-dedup and transacted commit against a
 * real in-memory Room database. All fixtures are synthetic.
 */
@RunWith(RobolectricTestRunner::class)
class TrCsvImportTest {

    private lateinit var db: SpentIADatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    private fun row(
        lineNo: Int = 1,
        date: String = "2026-01-10",
        type: String = "CARD_TRANSACTION",
        name: String? = "MERCADONA",
        amountCents: Long = -1234,
        currency: String = "EUR",
        origAmt: Long? = null,
        origCcy: String? = null,
        desc: String? = "MERCADONA",
        txId: String = "tx-$lineNo"
    ): TrCsvParser.Row = TrCsvParser.Row(
        lineNo = lineNo,
        timestampMs = LocalDate.parse(date).atTime(12, 0)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
        date = date, type = type, name = name,
        amountCents = amountCents, currency = currency,
        originalAmountCents = origAmt, originalCurrency = origCcy,
        feeCents = null, taxCents = null,
        description = desc, transactionId = txId
    )

    private fun batch(vararg rows: TrCsvParser.Row): TrCsvParser.Batch {
        val dates = rows.map { it.date }
        return TrCsvParser.Batch(
            rows = rows.toList(), rejected = emptyList(),
            unknownColumns = emptyList(),
            minDate = dates.minOrNull(), maxDate = dates.maxOrNull()
        )
    }

    private fun analyze(
        b: TrCsvParser.Batch,
        existing: List<ExpenseEntity> = emptyList(),
        importedIds: Set<String>? = null
    ) = TrCsvImport.analyze(
        b, existing, emptyList(),
        importedIds ?: existing
            .filter { it.sourcePackage == TrCsvImport.SOURCE_PACKAGE }
            .mapNotNull { it.externalId }.toSet()
    )

    // ---------- classification ----------

    @Test
    fun `negative card row suggests expense, positive needs explicit type`() {
        val c = analyze(batch(
            row(amountCents = -1234, txId = "a"),
            row(amountCents = 335, txId = "b"),
            row(amountCents = -259, type = "CARD_TRANSACTION_INTERNATIONAL",
                origAmt = -299, origCcy = "USD", txId = "c")
        ))
        assertEquals(TrCsvImport.Bucket.NEW, c[0].bucket)
        assertEquals(ExpenseType.EXPENSE, c[0].type)
        assertTrue(c[0].selected)
        assertEquals(TrCsvImport.Bucket.NEEDS_TYPE, c[1].bucket)
        assertFalse(c[1].selected) // never auto-imported
        assertEquals(TrCsvImport.Bucket.NEW, c[2].bucket)
    }

    @Test
    fun `interest payment suggests income on posted amount only`() {
        // tax column is informational — amount is used as posted, never
        // adjusted by fee/tax.
        val c = analyze(batch(
            row(type = "INTEREST_PAYMENT", amountCents = 43, txId = "a")
        ))
        assertEquals(TrCsvImport.Bucket.NEW, c[0].bucket)
        assertEquals(ExpenseType.INCOME, c[0].type)
        val negative = analyze(batch(
            row(type = "INTEREST_PAYMENT", amountCents = -43, txId = "b")
        ))
        assertEquals(TrCsvImport.Bucket.EXCLUDED, negative[0].bucket)
    }

    @Test
    fun `transfers investments benefits and unknown types are never auto-imported`() {
        val c = analyze(batch(
            row(type = "TRANSFER_INSTANT_INBOUND", amountCents = 10000, txId = "a"),
            row(type = "TRANSFER_INSTANT_OUTBOUND", amountCents = -100000, txId = "b"),
            row(type = "TRANSFER_INBOUND", amountCents = 152760, txId = "c"),
            row(type = "BUY", amountCents = -200, txId = "d"),
            row(type = "BENEFITS_SAVEBACK", amountCents = 291, txId = "e"),
            row(type = "STOCKPERK", amountCents = 1045, txId = "f"),
            row(type = "FUTURE_TYPE_X", amountCents = -50, txId = "g"),
            row(type = "CARD_TRANSACTION", amountCents = 0, txId = "h")
        ))
        assertEquals(TrCsvImport.Bucket.EXCLUDED, c[0].bucket)
        assertEquals(TrCsvImport.Bucket.EXCLUDED, c[1].bucket)
        assertEquals(TrCsvImport.Bucket.EXCLUDED, c[2].bucket)
        assertEquals(TrCsvImport.Bucket.EXCLUDED, c[3].bucket)
        assertEquals(TrCsvImport.Bucket.EXCLUDED, c[4].bucket)
        assertEquals(TrCsvImport.Bucket.EXCLUDED, c[5].bucket)
        assertEquals(TrCsvImport.Bucket.UNPARSED, c[6].bucket)
        assertEquals("tipo no interpretado: FUTURE_TYPE_X", c[6].reason)
        assertEquals(TrCsvImport.Bucket.UNPARSED, c[7].bucket)
        assertTrue(c.none { it.selected })
        assertTrue(c.all { !it.reason.isNullOrBlank() || it.bucket == TrCsvImport.Bucket.NEW })
    }

    // ---------- dedup vs stored movements ----------

    private suspend fun seedNotificationExpense(
        date: String, cents: Long, merchant: String
    ) {
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = cents, currency = "EUR", merchant = merchant,
                categoryId = null, sourcePackage = "de.traderepublic.app",
                rawText = "Gastaste en $merchant",
                timestamp = LocalDate.parse(date).atTime(12, 0)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                type = ExpenseType.EXPENSE
            )
        )
    }

    @Test
    fun `same-day amount and merchant match is ya registrado`() = runBlocking {
        seedNotificationExpense("2026-01-10", 1234, "MERCADONA")
        val c = analyze(batch(row(amountCents = -1234)), db.expenseDao().getAll())
        assertEquals(TrCsvImport.Bucket.DUP_EXACT, c[0].bucket)
        // RECON-01a: the match is STRONG (TR source, same day, merchant
        // identity) → the link is suggested and pre-marked; the row is
        // NOT imported — it reconciles to the existing movement.
        assertTrue(c[0].selected)
        assertTrue(c[0].link)
        assertEquals("MERCADONA", c[0].matched?.merchant)
    }

    @Test
    fun `wider date gap or weak merchant is posible duplicado`() = runBlocking {
        seedNotificationExpense("2026-01-12", 1234, "OTRO COMERCIO")
        val c = analyze(batch(row(date = "2026-01-10", amountCents = -1234)),
            db.expenseDao().getAll())
        assertEquals(TrCsvImport.Bucket.DUP_POSSIBLE, c[0].bucket)

        seedNotificationExpense("2026-01-25", 1234, "MERCADONA") // out of window
        val c2 = analyze(batch(row(date = "2026-01-10", amountCents = -1234)),
            db.expenseDao().getAll())
        assertEquals(TrCsvImport.Bucket.DUP_POSSIBLE, c2[0].bucket)
    }

    @Test
    fun `different amount or currency never matches`() = runBlocking {
        seedNotificationExpense("2026-01-10", 1235, "MERCADONA")
        seedNotificationExpense("2026-01-10", 1234, "MERCADONA")
        // update the second to USD
        db.expenseDao().getAll().first { it.amountCents == 1234L }.let {
            db.expenseDao().update(it.copy(currency = "USD"))
        }
        val c = analyze(batch(row(amountCents = -1234)), db.expenseDao().getAll())
        assertEquals(TrCsvImport.Bucket.NEW, c[0].bucket)
    }

    // ---------- commit & idempotency ----------

    private fun sel(r: TrCsvParser.Row, type: String = ExpenseType.EXPENSE) =
        TrCsvImport.Selection(r, type, null)

    @Test
    fun `commit stores provenance fields exactly`() = runBlocking {
        val rows = listOf(
            row(amountCents = -259,
                type = "CARD_TRANSACTION_INTERNATIONAL",
                origAmt = -299, origCcy = "USD", txId = "int-1"),
            row(type = "INTEREST_PAYMENT", amountCents = 43, txId = "int-2")
        )
        val result = TrCsvImport.commit(db, listOf(
            sel(rows[0]),
            sel(rows[1], ExpenseType.INCOME)
        ))
        assertEquals(2, result.inserted.size)
        assertTrue(result.skippedExternalIds.isEmpty())
        val card = db.expenseDao().findByExternalId(TrCsvImport.SOURCE_PACKAGE, "int-1")!!
        assertEquals(259L, card.amountCents)
        assertEquals(-299L, card.originalAmountCents)
        assertEquals("USD", card.originalCurrency)
        assertEquals("int-1", card.externalId)
        assertEquals("2026-01-10", card.fxDate)
        assertEquals(PayMethods.TARJETA, card.payMethod)
        assertEquals(TrCsvImport.SOURCE_PACKAGE, card.sourcePackage)
        assertEquals(TrCsvImport.SOURCE_PACKAGE, card.seenSources)
        // Original amount is context, never part of totals.
        assertTrue(card.countsInTotals())
        val interest = db.expenseDao().findByExternalId(
            TrCsvImport.SOURCE_PACKAGE, "int-2")!!
        assertEquals(ExpenseType.INCOME, interest.type)
        assertNull(interest.payMethod)
    }

    @Test
    fun `reimport is idempotent including identical legitimate rows`() = runBlocking {
        // Two legitimate purchases sharing merchant, amount and date —
        // distinct transaction_ids make them both importable once.
        val rows = listOf(
            row(amountCents = -683, name = "Scalapay", txId = "s1"),
            row(amountCents = -683, name = "Scalapay", txId = "s2")
        )
        assertEquals(2, TrCsvImport.commit(db, rows.map { sel(it) }).inserted.size)
        assertEquals(2, db.expenseDao().getAll().size)

        // Re-analyze the same file: both rows already imported, even
        // though amount+merchant+date are identical.
        val c = analyze(batch(*rows.toTypedArray()), db.expenseDao().getAll())
        assertTrue(c.all { it.bucket == TrCsvImport.Bucket.ALREADY_IMPORTED })
        // And the in-transaction recheck blocks a stale commit —
        // reporting each skip, not dropping it silently.
        val stale = TrCsvImport.commit(db, rows.map { sel(it) })
        assertEquals(0, stale.inserted.size)
        assertEquals(listOf("s1", "s2"), stale.skippedExternalIds)
        assertEquals(2, db.expenseDao().getAll().size)
    }

    @Test
    fun `externalId collision outside the csv window is already imported`() = runBlocking {
        // Codex r3 P2: a stored CSV row whose timestamp was later
        // edited far outside the file's window. The windowed
        // `existing` list misses it; the GLOBAL id set still marks
        // the row ALREADY_IMPORTED — never offered as selectable NEW.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1234, currency = "EUR", merchant = "MERCADONA",
                categoryId = null,
                sourcePackage = TrCsvImport.SOURCE_PACKAGE,
                rawText = "desc",
                timestamp = LocalDate.parse("2020-06-01").atTime(12, 0)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                type = ExpenseType.EXPENSE,
                seenSources = TrCsvImport.SOURCE_PACKAGE,
                externalId = "x1"
            )
        )
        // Simulate the caller's windowed query: nothing in range.
        val windowedExisting = emptyList<ExpenseEntity>()
        val globalIds = db.expenseDao()
            .externalIdsFor(TrCsvImport.SOURCE_PACKAGE).toSet()
        val c = analyze(
            batch(row(amountCents = -1234, txId = "x1")),
            windowedExisting, globalIds
        )
        assertEquals(TrCsvImport.Bucket.ALREADY_IMPORTED, c[0].bucket)
        assertFalse(c[0].selected)

        // Even if a stale review forced it through, commit reports
        // the collision rather than silently dropping the row.
        val res = TrCsvImport.commit(db, listOf(sel(row(txId = "x1"))))
        assertEquals(0, res.inserted.size)
        assertEquals(listOf("x1"), res.skippedExternalIds)
        assertEquals(1, db.expenseDao().getAll().size)
    }

    @Test
    fun `mid-batch failure rolls back the whole import`() = runBlocking {
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_import BEFORE INSERT ON expenses " +
                "WHEN NEW.externalId = 'boom' " +
                "BEGIN SELECT RAISE(ABORT, 'forced'); END"
        )
        val rows = listOf(
            row(txId = "ok-1"), row(txId = "boom"), row(txId = "ok-2")
        )
        try {
            db.withTransaction {
                TrCsvImport.commit(db, rows.map { sel(it) })
            }
            fail("expected the forced failure to propagate")
        } catch (e: Exception) {
            // expected: transaction aborted
        }
        assertEquals(0, db.expenseDao().getAll().size)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_import")
    }

    @Test
    fun `row without transaction id is reported, never offered as selectable`() {
        // Parser level: a blank transaction_id is rejected with a
        // reason and never reaches analyze as a NEW candidate.
        val csv = listOf(
            "\"date\",\"type\",\"amount\",\"currency\",\"transaction_id\"",
            "\"2026-01-10\",\"CARD_TRANSACTION\",\"-12.340000\",\"EUR\",\"t1\"",
            "\"2026-01-11\",\"CARD_TRANSACTION\",\"-5.000000\",\"EUR\",\"\""
        ).joinToString("\n")
        val batch = (TrCsvParser.parse(csv) as TrCsvParser.Outcome.Ok).batch
        assertEquals(1, batch.rows.size)
        assertEquals(1, batch.rejected.size)
        assertTrue(batch.rejected[0].reason.contains("transaction_id"))
        val c = analyze(batch)
        assertEquals(1, c.size)
        assertEquals(TrCsvImport.Bucket.NEW, c[0].bucket)
        assertTrue(c[0].selected)
    }

    @Test
    fun `commit links an active trip like the capture path`() = runBlocking {
        val day = LocalDate.parse("2026-01-10")
        val trip = com.spentia.app.data.local.entity.TripEntity(
            id = 1, name = "ViajeTest",
            startDate = day.minusDays(1).atStartOfDay(ZoneId.systemDefault())
                .toInstant().toEpochMilli(),
            endDate = day.plusDays(2).atStartOfDay(ZoneId.systemDefault())
                .toInstant().toEpochMilli()
        )
        db.tripDao().insertAll(listOf(trip))
        val result = TrCsvImport.commit(db, listOf(sel(row(txId = "t1"))))
        assertEquals(1L, result.inserted[0].tripId)
    }
}
