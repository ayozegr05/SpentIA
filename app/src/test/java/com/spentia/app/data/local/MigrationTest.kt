package com.spentia.app.data.local

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.spentia.app.data.local.entity.ExpenseType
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
import java.io.File

/**
 * Non-destructive migration 20 → 21: a v20-shaped database file is
 * created by hand (same CREATE TABLE statements Room generates, minus
 * the new tripManual column), then opened through Room so the real
 * migration path runs. Fixtures are fully synthetic.
 */
@RunWith(RobolectricTestRunner::class)
class MigrationTest {

    private val dbName = "migration-test.db"
    private lateinit var dbFile: File
    private var db: SpentIADatabase? = null

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        dbFile = context.getDatabasePath(dbName)
        dbFile.delete()
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sql ->
            sql.execSQL(
                "CREATE TABLE expenses (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`amountCents` INTEGER NOT NULL, `currency` TEXT NOT NULL, " +
                    "`merchant` TEXT, `categoryId` INTEGER, " +
                    "`sourcePackage` TEXT NOT NULL, `rawText` TEXT, " +
                    "`timestamp` INTEGER NOT NULL, `note` TEXT, `type` TEXT, " +
                    "`payMethod` TEXT, `installmentPlanId` INTEGER, " +
                    "`installmentNo` INTEGER, `installmentTotal` INTEGER, " +
                    "`tripId` INTEGER)"
            )
            sql.execSQL("CREATE INDEX index_expenses_timestamp ON expenses (timestamp)")
            sql.execSQL("CREATE INDEX index_expenses_categoryId ON expenses (categoryId)")
            sql.execSQL(
                "CREATE TABLE merchant_rules (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`keyword` TEXT NOT NULL, `merchantName` TEXT NOT NULL, " +
                    "`categoryId` INTEGER NOT NULL, `enabled` INTEGER NOT NULL)"
            )
            sql.execSQL(
                "CREATE INDEX index_merchant_rules_keyword " +
                    "ON merchant_rules (keyword)"
            )
            sql.execSQL(
                "CREATE TABLE categories (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT NOT NULL, `icon` TEXT NOT NULL, " +
                    "`colorHex` TEXT NOT NULL, `budgetCents` INTEGER)"
            )
            sql.execSQL(
                "CREATE TABLE installments (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`planId` INTEGER NOT NULL, `number` INTEGER NOT NULL, " +
                    "`total` INTEGER NOT NULL, `amountCents` INTEGER NOT NULL, " +
                    "`currency` TEXT NOT NULL, `merchant` TEXT, `categoryId` INTEGER, " +
                    "`dueDate` INTEGER NOT NULL, `status` TEXT NOT NULL, " +
                    "`expenseId` INTEGER, `remindAfter` INTEGER)"
            )
            sql.execSQL(
                "CREATE TABLE trips (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT NOT NULL, `startDate` INTEGER NOT NULL, " +
                    "`endDate` INTEGER NOT NULL)"
            )
            // Synthetic v20 rows: a trip and two expenses — one linked
            // to it (legacy link), one plain.
            sql.execSQL(
                "INSERT INTO trips (id, name, startDate, endDate) " +
                    "VALUES (1, 'Viaje Test', 1733011200000, 1733788800000)"
            )
            sql.execSQL(
                "INSERT INTO expenses (id, amountCents, currency, merchant, " +
                    "categoryId, sourcePackage, rawText, timestamp, note, type, " +
                    "payMethod, installmentPlanId, installmentNo, " +
                    "installmentTotal, tripId) VALUES " +
                    "(1, 12000, 'EUR', 'Hotel Test', NULL, 'test', NULL, " +
                    "1733356800000, NULL, 'EXPENSE', NULL, NULL, NULL, NULL, 1)"
            )
            sql.execSQL(
                "INSERT INTO expenses (id, amountCents, currency, merchant, " +
                    "categoryId, sourcePackage, rawText, timestamp, note, type, " +
                    "payMethod, installmentPlanId, installmentNo, " +
                    "installmentTotal, tripId) VALUES " +
                    "(2, 3000, 'EUR', 'Café Test', NULL, 'test', NULL, " +
                    "1733356800000, NULL, NULL, NULL, NULL, NULL, NULL, NULL)"
            )
            sql.version = 20
        }
    }

    @After
    fun tearDown() {
        db?.close()
        dbFile.delete()
    }

    private fun openMigrated(): SpentIADatabase =
        Room.databaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java,
            dbName
        ).addMigrations(*SpentIADatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
            .also { db = it }

    @Test
    fun `migracion 20 a 21 es no destructiva y conserva tripId`() = runBlocking {
        val migrated = openMigrated()

        val expenses = migrated.expenseDao().getAll()
        assertEquals(2, expenses.size)

        val linked = expenses.first { it.id == 1L }
        // Existing tripId preserved; legacy links stay tripManual = false.
        assertEquals(1L, linked.tripId)
        assertFalse(linked.tripManual)
        assertEquals("Hotel Test", linked.merchant)
        assertEquals(12_000L, linked.amountCents)

        val trips = migrated.tripDao().getAll()
        assertEquals(1, trips.size)
        assertEquals("Viaje Test", trips.first().name)

        // The migration really ran: user_version is now 28 and new rows
        // can carry the manual-override flag. The 21→22 step adds the
        // capture_events identity table; 22→23 adds the expenses
        // seenSources column; 23→24 adds chargeState/userEdited;
        // 24→25 (FX-01) adds fx_rates + expenses.fxDate and normalizes
        // type NULL → EXPENSE; 25→26 (CSV-01) adds the original
        // amount/currency context and the externalId provenance;
        // 26→27 (RECON-01a) adds expenses.issuerEvidence and the
        // recon_links/recon_vetoes tables; 27→28 (DEDUP-04a) adds
        // dedup_links/dedup_vetoes/merchant_aliases — none of them
        // loses existing data.
        assertEquals(29, migrated.openHelper.readableDatabase.version)
        // FX-01 (24→25): type NULL legado se normaliza a EXPENSE y
        // fxDate se rellena desde el timestamp en la zona local —
        // la fila 2 del fixture v20 lleva ambos a NULL.
        val legacy = expenses.first { it.id == 2L }
        assertEquals(ExpenseType.EXPENSE, legacy.type)
        assertEquals(
            com.spentia.app.data.money.FxDates.fxDateOf(legacy.timestamp),
            legacy.fxDate
        )
        // La tabla fx_rates existe tras la migración (vacía).
        assertEquals(0, migrated.fxRateDao().pendingRequestDates().size)
        assertNull(migrated.expenseDao().getAll().first().seenSources)
        assertNull(migrated.expenseDao().getAll().first().chargeState)
        assertFalse(migrated.expenseDao().getAll().first().userEdited)
        // CSV-01 (25→26): the new provenance/context columns land NULL
        // on every existing row and accept values on new inserts.
        val migratedRow = migrated.expenseDao().getAll().first()
        assertNull(migratedRow.originalAmountCents)
        assertNull(migratedRow.originalCurrency)
        assertNull(migratedRow.externalId)
        val csvId = migrated.expenseDao().insert(
            migratedRow.copy(
                id = 0, originalAmountCents = -299,
                originalCurrency = "USD", externalId = "tx-test"
            )
        )
        migrated.expenseDao().getById(csvId)!!.let {
            assertEquals(-299L, it.originalAmountCents)
            assertEquals("USD", it.originalCurrency)
            assertEquals("tx-test", it.externalId)
        }
        // RECON-01a (26→27): issuerEvidence lands NULL on every
        // existing row — no issuer is ever fabricated for legacy data —
        // and the recon tables exist, empty.
        assertNull(migratedRow.issuerEvidence)
        assertTrue(migrated.reconDao().allLinks().isEmpty())
        assertTrue(migrated.reconDao().allVetoes().isEmpty())
        assertTrue(migrated.captureEventDao().getAll().isEmpty())
        // GMAIL-01c (28→29): the two mail tables exist, empty, purely
        // additive — every pre-existing row above is preserved.
        assertTrue(migrated.mailDao().allIdentities().isEmpty())
        assertTrue(migrated.mailDao().allProposals().isEmpty())
        val newId = migrated.expenseDao().insert(
            expenses.first().copy(
                id = 0,
                type = ExpenseType.EXPENSE,
                tripId = 1,
                tripManual = true
            )
        )
        assertTrue(migrated.expenseDao().getById(newId)!!.tripManual)
    }
}
