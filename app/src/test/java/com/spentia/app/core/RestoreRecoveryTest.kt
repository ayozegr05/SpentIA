package com.spentia.app.core

import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.FxRateEntity
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.MerchantRuleEntity
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.money.FxDates
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.data.repository.BackupManager.RestoreResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.io.IOException
import java.time.LocalDate

/**
 * BAK-02b regression tests: pre-restore recovery snapshot + undo.
 * Fully synthetic fixtures, in-memory Room databases, Robolectric
 * filesDir — no device, no user data. The restore path exercised is
 * the same hook chain AjustesViewModel installs (generation bump +
 * RestoreRecovery.capture) under InstallmentReminders.withRestoreLock.
 */
@RunWith(RobolectricTestRunner::class)
class RestoreRecoveryTest {

    private val ctx get() = RuntimeEnvironment.getApplication()

    private lateinit var db: SpentIADatabase
    private lateinit var dbB: SpentIADatabase
    private lateinit var dbC: SpentIADatabase
    private lateinit var recoveryDir: File

    private val ts = 1_700_000_000_000L
    private val catA = CategoryEntity(1, "Comida", "restaurant", "#FF0000")
    private val ruleA = MerchantRuleEntity(1, "mercadona", "Mercadona", 1)
    private val tripA = TripEntity(1, "Viaje A", 1000L, 2000L)
    private val expA1 = ExpenseEntity(
        id = 10, amountCents = 1500, currency = "EUR", merchant = "Tienda A",
        categoryId = 1, sourcePackage = "test", rawText = null,
        timestamp = ts, type = "EXPENSE",
        installmentPlanId = 10, installmentNo = 1, installmentTotal = 2,
        fxDate = FxDates.fxDateOf(ts)
    )
    private val expA2 = ExpenseEntity(
        id = 2, amountCents = 240, currency = "EUR", merchant = "Café A",
        categoryId = 1, sourcePackage = "test", rawText = null,
        timestamp = ts + 1, type = "EXPENSE", fxDate = FxDates.fxDateOf(ts + 1)
    )
    private val instA = InstallmentEntity(
        id = 11, planId = 10, number = 2, total = 2, amountCents = 1500,
        currency = "EUR", merchant = "Tienda A", categoryId = 1,
        dueDate = ts + 1000, status = "PENDING"
    )
    private val fxA = FxRateEntity(
        requestDate = "2023-01-02", effectiveDate = "2023-01-02",
        base = "EUR", quote = "USD", rateMicros = 910_000,
        source = FxRateEntity.SOURCE_ECB, pinned = false, fetchedAt = ts
    )

    private val catB = CategoryEntity(3, "Ocio", "game", "#00FF00")
    private val expB = ExpenseEntity(
        id = 30, amountCents = 999, currency = "EUR", merchant = "Tienda B",
        categoryId = 3, sourcePackage = "test", rawText = null,
        timestamp = ts, type = "EXPENSE", fxDate = FxDates.fxDateOf(ts)
    )
    private val expC = ExpenseEntity(
        id = 40, amountCents = 777, currency = "EUR", merchant = "Tienda C",
        categoryId = 3, sourcePackage = "test", rawText = null,
        timestamp = ts, type = "EXPENSE", fxDate = FxDates.fxDateOf(ts)
    )

    @Before
    fun setUp() {
        db = inMemory()
        dbB = inMemory()
        dbC = inMemory()
        recoveryDir = File(ctx.filesDir, RestoreRecovery.DIR_NAME)
        recoveryDir.deleteRecursively()
        RestoreRecovery.exporter = { BackupManager.export(it) }
        RestoreRecovery.fileWriter = RestoreRecovery.defaultFileWriter
    }

    @After
    fun tearDown() {
        db.close(); dbB.close(); dbC.close()
        recoveryDir.deleteRecursively()
        RestoreRecovery.exporter = { BackupManager.export(it) }
        RestoreRecovery.fileWriter = RestoreRecovery.defaultFileWriter
        AutoBackups.databaseProvider = { SpentIADatabase.get(it) }
        AutoBackups.exporter = { BackupManager.export(it) }
        AutoBackups.fileWriter = AutoBackups.defaultFileWriter
        AutoBackups.now = { System.currentTimeMillis() }
    }

    private fun inMemory() = Room.inMemoryDatabaseBuilder(ctx, SpentIADatabase::class.java)
        .allowMainThreadQueries().build()

    private suspend fun seedA(d: SpentIADatabase = db) {
        d.tripDao().insertAll(listOf(tripA))
        d.categoryDao().insertAll(listOf(catA))
        d.merchantRuleDao().insertAll(listOf(ruleA))
        d.expenseDao().insertAll(listOf(expA1, expA2))
        d.installmentDao().insertAll(listOf(instA))
        d.fxRateDao().insertIfAbsent(listOf(fxA))
    }

    private suspend fun seedB() {
        dbB.categoryDao().insertAll(listOf(catB))
        dbB.expenseDao().insertAll(listOf(expB))
    }

    private suspend fun seedC() {
        dbC.categoryDao().insertAll(listOf(catB))
        dbC.expenseDao().insertAll(listOf(expC))
    }

    // getAll() has no ORDER BY on several DAOs: compare id-sorted rows.
    private suspend fun snapshot(d: SpentIADatabase = db) = listOf(
        d.categoryDao().getAll().sortedBy { it.id },
        d.merchantRuleDao().getAll().sortedBy { it.id },
        d.expenseDao().getAll().sortedBy { it.id },
        d.tripDao().getAll().sortedBy { it.id },
        d.installmentDao().getAll().sortedBy { it.id },
        d.fxRateDao().getAll().sortedWith(
            compareBy({ it.requestDate }, { it.base }, { it.quote })
        )
    )

    private suspend fun exportJson(d: SpentIADatabase = db) =
        (BackupManager.export(d) as BackupManager.ExportResult.Success).json

    /** The exact hook chain AjustesViewModel.restoreBackup installs. */
    private suspend fun restoreWithCapture(
        json: String,
        confirmLegacy: Boolean = false
    ) = InstallmentReminders.withRestoreLock {
        BackupManager.restore(db, json, confirmLegacy) {
            InstallmentReminders.bumpGeneration(ctx) &&
                RestoreRecovery.capture(ctx, db)
        }
    }

    /** The exact undo call AjustesViewModel.undoRestore performs. */
    private suspend fun undo() = InstallmentReminders.withRestoreLock {
        RestoreRecovery.undo(ctx, db)
    }

    private fun recoveryFile() = File(recoveryDir, "pre_restore.json")

    // ---------- capture + undo ----------

    @Test
    fun `successful restore captures snapshot and undo returns original data`() = runBlocking {
        seedA(); seedB()
        val before = snapshot()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        assertEquals(snapshot(dbB), snapshot())
        assertTrue(RestoreRecovery.status(ctx).available)

        // Changes made after the restore are replaced by the undo.
        db.expenseDao().insert(
            expB.copy(id = 99, merchant = "Post-restore")
        )
        assertEquals(RestoreResult.Success, undo())
        assertEquals(before, snapshot())
        assertTrue(!RestoreRecovery.status(ctx).available)
    }

    @Test
    fun `invalid incoming backup never touches the slot`() = runBlocking {
        seedA(); seedB()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        val slotJson = RestoreRecovery.read(ctx)
        val mid = snapshot()
        // An invalid file is rejected before the pre-write hook: the
        // existing recovery slot must survive untouched.
        assertTrue(restoreWithCapture("""{"version":2}""") is RestoreResult.Invalid)
        assertEquals(slotJson, RestoreRecovery.read(ctx))
        assertEquals(mid, snapshot())
    }

    @Test
    fun `legacy v1 backup captures only after explicit confirmation`() = runBlocking {
        seedA()
        val v1 = """{"version":1,"exportedAt":1,"categories":[],"rules":[],"expenses":[],"trips":[]}"""
        assertEquals(
            RestoreResult.LegacyConfirmationRequired,
            restoreWithCapture(v1)
        )
        assertTrue(!RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Success, restoreWithCapture(v1, confirmLegacy = true))
        assertTrue(RestoreRecovery.status(ctx).available)
    }

    @Test
    fun `export failure aborts the restore before any write`() = runBlocking {
        seedA(); seedB()
        val before = snapshot()
        RestoreRecovery.exporter = { BackupManager.ExportResult.Incompatible("forced") }
        assertEquals(RestoreResult.Failed, restoreWithCapture(exportJson(dbB)))
        assertEquals(before, snapshot())
        assertTrue(!RestoreRecovery.status(ctx).available)
    }

    @Test
    fun `write failure aborts the restore before any write`() = runBlocking {
        seedA(); seedB()
        val before = snapshot()
        RestoreRecovery.fileWriter = { _, _ -> throw IOException("disk full") }
        assertEquals(RestoreResult.Failed, restoreWithCapture(exportJson(dbB)))
        assertEquals(before, snapshot())
        assertTrue(!RestoreRecovery.status(ctx).available)
    }

    @Test
    fun `restore failure after capture preserves data and keeps the slot`() = runBlocking {
        seedA(); seedB()
        val before = snapshot()
        // Deterministic mid-transaction failure AFTER the snapshot was
        // captured: the destructive write rolls back and recovery stays.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_restore BEFORE INSERT ON expenses " +
                "BEGIN SELECT RAISE(ABORT, 'forced'); END"
        )
        assertEquals(RestoreResult.Failed, restoreWithCapture(exportJson(dbB)))
        assertEquals(before, snapshot())
        assertTrue(RestoreRecovery.status(ctx).available)
    }

    @Test
    fun `undo failure keeps the recovery snapshot and the data`() = runBlocking {
        seedA()
        restoreWithCapture(exportJson())
        // Corrupt the slot: the validated restore path rejects it and
        // the slot must remain for inspection/retry.
        recoveryFile().writeText("""{"version":2}""")
        val mid = snapshot()
        assertTrue(undo() is RestoreResult.Invalid)
        assertEquals("""{"version":2}""", RestoreRecovery.read(ctx))
        assertEquals(mid, snapshot())
    }

    @Test
    fun `mid-transaction undo failure keeps the slot`() = runBlocking {
        seedA(); seedB()
        restoreWithCapture(exportJson(dbB))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_undo BEFORE INSERT ON expenses " +
                "BEGIN SELECT RAISE(ABORT, 'forced'); END"
        )
        val mid = snapshot()
        assertEquals(RestoreResult.Failed, undo())
        assertEquals(mid, snapshot())
        assertTrue(RestoreRecovery.status(ctx).available)
    }

    @Test
    fun `repeated restores keep the last pre-restore state and undo once`() = runBlocking {
        seedA(); seedB(); seedC()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbC)))
        assertEquals(snapshot(dbC), snapshot())
        // Undo restores the state before the SECOND restore (dataset B).
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapshot(dbB), snapshot())
        // The single slot was consumed: no second undo.
        assertEquals(RestoreResult.Failed, undo())
        assertEquals(snapshot(dbB), snapshot())
    }

    @Test
    fun `undo bumps the notification generation`() = runBlocking {
        seedA(); seedB()
        restoreWithCapture(exportJson(dbB))
        val gen = InstallmentReminders.generation(ctx)
        assertEquals(RestoreResult.Success, undo())
        assertTrue(InstallmentReminders.generation(ctx) > gen)
    }

    @Test
    fun `concurrent restores serialize and the slot holds the replaced state`() = runBlocking {
        seedA(); seedB(); seedC()
        val snapB = snapshot(dbB)
        val snapC = snapshot(dbC)
        val r1 = async { restoreWithCapture(exportJson(dbB)) }
        val r2 = async { restoreWithCapture(exportJson(dbC)) }
        assertEquals(RestoreResult.Success, r1.await())
        assertEquals(RestoreResult.Success, r2.await())
        val afterBoth = snapshot()
        assertEquals(RestoreResult.Success, undo())
        // The slot captured the state the second restore replaced —
        // whichever dataset landed first.
        val undone = snapshot()
        assertTrue(undone == snapB || undone == snapC)
        assertTrue(undone != afterBoth)
    }

    @Test
    fun `automatic backup pruning never deletes the recovery slot`() = runBlocking {
        seedA()
        restoreWithCapture(exportJson())
        assertTrue(recoveryFile().isFile)
        // Nine daily + six weekly fixture files around the slot, then a
        // real AutoBackups write: retention prunes auto_backups only.
        val autoDir = File(ctx.filesDir, AutoBackups.DIR_NAME).apply { mkdirs() }
        for (d in 1..9) File(autoDir, "daily-2026-01-0$d.json").writeText("{}")
        for (w in 40..45) File(autoDir, "weekly-2026-W$w.json").writeText("{}")
        AutoBackups.now = { LocalDate.now().atTime(12, 0)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() }
        AutoBackups.databaseProvider = { db }
        AutoBackups.exporter = { BackupManager.export(it) }
        AutoBackups.fileWriter = AutoBackups.defaultFileWriter
        assertEquals(
            AutoBackups.ResultCode.WRITTEN,
            AutoBackups.runLocked(ctx, LocalDate.now())
        )
        assertTrue(recoveryFile().isFile)
        assertTrue(RestoreRecovery.read(ctx)!!.contains("\"expenses\""))
        autoDir.deleteRecursively()
        Unit
    }

    @Test
    fun `cancelled capture propagates and writes nothing`() = runBlocking {
        seedA(); seedB()
        val before = snapshot()
        RestoreRecovery.exporter = { throw CancellationException("stop") }
        try {
            restoreWithCapture(exportJson(dbB))
            fail("expected CancellationException")
        } catch (e: CancellationException) {
            // expected — a cancelled hook is not a write failure
        }
        assertEquals(before, snapshot())
        assertTrue(!RestoreRecovery.status(ctx).available)
    }

    @Test
    fun `undo without a slot fails cleanly`() = runBlocking {
        seedA()
        val before = snapshot()
        assertEquals(RestoreResult.Failed, undo())
        assertEquals(before, snapshot())
    }
}
