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
        RestoreRecovery.mover = RestoreRecovery.defaultMover
        RestoreRecovery.markerPresent = RestoreRecovery.defaultMarkerPresent
        RestoreRecovery.pendingReader = RestoreRecovery.defaultPendingReader
        RestoreRecovery.pendingLister = RestoreRecovery.defaultPendingLister
    }

    @After
    fun tearDown() {
        db.close(); dbB.close(); dbC.close()
        recoveryDir.deleteRecursively()
        RestoreRecovery.exporter = { BackupManager.export(it) }
        RestoreRecovery.fileWriter = RestoreRecovery.defaultFileWriter
        RestoreRecovery.mover = RestoreRecovery.defaultMover
        RestoreRecovery.markerPresent = RestoreRecovery.defaultMarkerPresent
        RestoreRecovery.pendingReader = RestoreRecovery.defaultPendingReader
        RestoreRecovery.pendingLister = RestoreRecovery.defaultPendingLister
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

    /** The exact hook chain AjustesViewModel.restoreBackup installs:
     * block on unresolved staging BEFORE the try, then stage inside
     * the transaction, promote only on success (a failed promote
     * keeps the pending for reconcile), discard on failure or
     * cancellation. */
    private suspend fun restoreWithCapture(
        json: String,
        confirmLegacy: Boolean = false
    ) = InstallmentReminders.withRestoreLock {
        if (RestoreRecovery.reconcileLocked(ctx, db) ==
            RestoreRecovery.ReconcileOutcome.Unresolved
        ) {
            return@withRestoreLock RestoreResult.Failed
        }
        try {
            val result = BackupManager.restore(db, json, confirmLegacy) {
                InstallmentReminders.bumpGeneration(ctx) &&
                    RestoreRecovery.capture(ctx, db)
            }
            if (result is RestoreResult.Success) {
                RestoreRecovery.promote(ctx, db)
            } else {
                RestoreRecovery.discardPending(ctx)
            }
            result
        } catch (e: CancellationException) {
            // Same as the ViewModel: cancellation rethrows
            // immediately — no promotion retry, no cleanup.
            throw e
        } catch (e: Exception) {
            // Same as the ViewModel: an exception NEVER discards
            // staging blindly — resolve by marker evidence and keep
            // whatever cannot be decided for the next reconcile.
            try {
                RestoreRecovery.promote(ctx, db)
            } catch (ignored: Exception) {
            }
            throw e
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
    fun `write failure aborts the restore and keeps the previous slot`() = runBlocking {
        seedA(); seedB(); seedC()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        val slotA = RestoreRecovery.read(ctx)
        // The staged write fails: the restore aborts AND the snapshot
        // captured by the earlier successful restore survives intact.
        RestoreRecovery.fileWriter = { _, _ -> throw IOException("disk full") }
        assertEquals(RestoreResult.Failed, restoreWithCapture(exportJson(dbC)))
        assertEquals(snapshot(dbB), snapshot())
        assertEquals(slotA, RestoreRecovery.read(ctx))
    }

    @Test
    fun `failed restore preserves data and the previous slot stays undoable`() = runBlocking {
        seedA(); seedB(); seedC()
        val snapA = snapshot()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        // Deterministic mid-transaction failure AFTER the new snapshot
        // was staged: the destructive write rolls back, the staged file
        // is discarded and the previous usable slot is untouched.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_restore BEFORE INSERT ON expenses " +
                "BEGIN SELECT RAISE(ABORT, 'forced'); END"
        )
        assertEquals(RestoreResult.Failed, restoreWithCapture(exportJson(dbC)))
        assertEquals(snapshot(dbB), snapshot())
        assertTrue(RestoreRecovery.status(ctx).available)
        // The slot still holds the pre-B state: undo returns to A.
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_restore")
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapA, snapshot())
    }

    @Test
    fun `cancelled restore keeps the previous recovery slot`() = runBlocking {
        seedA(); seedB(); seedC()
        val snapA = snapshot()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        // Cancellation inside the destructive transaction propagates —
        // it is not folded into Failed — and the previous slot survives.
        RestoreRecovery.exporter = { throw CancellationException("stop") }
        try {
            restoreWithCapture(exportJson(dbC))
            fail("expected CancellationException")
        } catch (e: CancellationException) {
            // expected
        }
        assertEquals(snapshot(dbB), snapshot())
        assertTrue(RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapA, snapshot())
    }

    @Test
    fun `write inside the destructive transaction lands in the snapshot`() = runBlocking {
        seedA(); seedB()
        // A financial write that reaches the destructive transaction
        // before the replace is part of the state being replaced — the
        // staged snapshot must contain it so undo can bring it back.
        val late = expA2.copy(id = 77, merchant = "Late write")
        RestoreRecovery.exporter = { d ->
            d.expenseDao().insert(late)
            BackupManager.export(d)
        }
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        // The late row was replaced like everything else...
        assertEquals(snapshot(dbB), snapshot())
        // ...but undo restores it: the snapshot covered it.
        assertEquals(RestoreResult.Success, undo())
        assertTrue(db.expenseDao().getAll().any { it.id == 77L && it.merchant == "Late write" })
    }

    @Test
    fun `a committed concurrent write is never lost from both sides`() = runBlocking {
        seedA(); seedB()
        // Racing writer: whatever lands before the snapshot's read goes
        // into the slot; whatever lands after the commit survives in
        // the restored DB. Nothing may disappear from BOTH.
        val inserted = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val writer = async {
            (100L..140L).forEach { id ->
                runCatching {
                    db.expenseDao().insert(
                        expA2.copy(id = id, merchant = "racing $id")
                    )
                    inserted.add(id)
                }
                kotlinx.coroutines.yield()
            }
        }
        val result = restoreWithCapture(exportJson(dbB))
        writer.await()
        val finalIds = db.expenseDao().getAll().map { it.id }.toSet()
        val slotIds = RestoreRecovery.read(ctx)
            ?.let { com.google.gson.JsonParser.parseString(it).asJsonObject }
            ?.getAsJsonArray("expenses")
            ?.map { it.asJsonObject.get("id").asLong }?.toSet()
            .orEmpty()
        inserted.forEach { id ->
            assertTrue(
                "expense $id lost from restored DB and recovery slot",
                id in finalIds || id in slotIds
            )
        }
        // The restore itself still reported coherently.
        assertTrue(result == RestoreResult.Success || result == RestoreResult.Failed)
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

    // ---------- crash-safety: marker staging, promotion, reconcile ----------

    private fun pendingFiles() = recoveryDir.listFiles()
        ?.filter { it.name.startsWith("pre_restore.") && it.name.endsWith(".pending") }
        .orEmpty()

    /** Runs the restore chain WITHOUT post-commit promotion — the
     * commit marker lands durably, the staged file stays unpromoted:
     * the exact state a process death between commit and promote()
     * leaves behind. */
    private suspend fun restoreWithoutPromotion(json: String) =
        InstallmentReminders.withRestoreLock {
            BackupManager.restore(db, json) {
                InstallmentReminders.bumpGeneration(ctx) &&
                    RestoreRecovery.capture(ctx, db)
            }
        }

    @Test
    fun `commit death then ordinary writes still recover via marker`() = runBlocking {
        seedA(); seedB()
        val snapA = snapshot()
        assertEquals(RestoreResult.Success, restoreWithoutPromotion(exportJson(dbB)))
        assertTrue(!RestoreRecovery.status(ctx).available)
        assertEquals(1, pendingFiles().size)
        // Ordinary post-commit writes (startup jobs, user edits) must
        // NOT invalidate the commit evidence: the op marker is a row
        // committed with the restore, not a whole-DB fingerprint.
        db.expenseDao().insert(expA2.copy(id = 90, merchant = "after crash"))
        RestoreRecovery.reconcile(ctx, db)
        assertTrue(RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapA, snapshot())
    }

    @Test
    fun `promotion failure after commit drops stale slot and reconcile retries`() = runBlocking {
        seedA(); seedB(); seedC()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        // Restore C commits but the promotion move fails: the stale
        // slot (state A) must NOT be offered as the undo for C —
        // it is dropped; the tagged pending survives for reconcile.
        RestoreRecovery.mover = { _, _ -> throw IOException("fs busy") }
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbC)))
        assertTrue(!RestoreRecovery.status(ctx).available)
        assertEquals(1, pendingFiles().size)
        // Retry on a later run with the move working again: the marker
        // proves the commit and the correct slot is installed.
        RestoreRecovery.mover = RestoreRecovery.defaultMover
        RestoreRecovery.reconcile(ctx, db)
        assertTrue(RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapshot(dbB), snapshot())
    }

    @Test
    fun `rolled-back restore never gets its pending promoted`() = runBlocking {
        seedA(); seedB(); seedC()
        val snapA = snapshot()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        // Stage a pending inside a restore that rolls back, skipping
        // the discard to simulate a killed process mid-failure.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_restore BEFORE INSERT ON expenses " +
                "BEGIN SELECT RAISE(ABORT, 'forced'); END"
        )
        val result = restoreWithoutPromotion(exportJson(dbC))
        assertEquals(RestoreResult.Failed, result)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_restore")
        assertEquals(1, pendingFiles().size)
        // Reconcile: the op's marker rolled back with the transaction,
        // so the pending is discarded and slot A survives untouched.
        RestoreRecovery.reconcile(ctx, db)
        assertEquals(0, pendingFiles().size)
        assertTrue(RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapA, snapshot())
    }

    @Test
    fun `reconcile serializes with restore under the same lock`() = runBlocking {
        seedA(); seedB()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        // A crash-left pending (its marker committed directly).
        assertTrue(RestoreRecovery.capture(ctx, db))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val checked = kotlinx.coroutines.CompletableDeferred<Unit>()
        RestoreRecovery.markerPresent = { d, id ->
            checked.complete(Unit)
            RestoreRecovery.defaultMarkerPresent(d, id)
        }
        // Hold the restore lock; reconcile must not touch recovery
        // state until it is released — no stale-observe/delete race.
        val holder = async {
            InstallmentReminders.withRestoreLock { gate.await() }
        }
        val rec = async { RestoreRecovery.reconcile(ctx, db) }
        repeat(5) { kotlinx.coroutines.yield() }
        assertTrue(!checked.isCompleted)
        gate.complete(Unit)
        holder.await(); rec.await()
        assertTrue(checked.isCompleted)
    }

    @Test
    fun `transient marker failure preserves pending and slot`() = runBlocking {
        seedA(); seedB(); seedC()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        val slotJson = RestoreRecovery.read(ctx)
        // Stage a committed pending (marker autocommits outside the
        // restore transaction in this direct call).
        assertTrue(RestoreRecovery.capture(ctx, db))
        assertEquals(1, pendingFiles().size)
        // A failing marker read is transient: nothing may be deleted —
        // neither the pending nor the previously usable slot — and the
        // pass reports the pending as UNRESOLVED, never as absent.
        RestoreRecovery.markerPresent = { _, _ -> throw IOException("db busy") }
        assertEquals(
            RestoreRecovery.ReconcileOutcome.Unresolved,
            RestoreRecovery.reconcile(ctx, db)
        )
        assertEquals(1, pendingFiles().size)
        assertEquals(slotJson, RestoreRecovery.read(ctx))
        // The slot must not be offered as usable while the pending is
        // undecided — it may be the stale undo.
        assertTrue(!RestoreRecovery.status(ctx).available)
        // Once the read recovers, the commit is proven and promotion
        // installs the snapshot for the committed op.
        RestoreRecovery.markerPresent = RestoreRecovery.defaultMarkerPresent
        assertEquals(
            RestoreRecovery.ReconcileOutcome.Clean,
            RestoreRecovery.reconcile(ctx, db)
        )
        assertEquals(0, pendingFiles().size)
        assertTrue(RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapshot(dbB), snapshot())
    }

    @Test
    fun `unresolved pending blocks undo without touching the database`() = runBlocking {
        seedA(); seedB(); seedC()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        // Restore C commits but dies before promotion: the slot still
        // holds the pre-B snapshot — the STALE undo — while the
        // pre-C snapshot sits unresolved in staging.
        assertEquals(RestoreResult.Success, restoreWithoutPromotion(exportJson(dbC)))
        val mid = snapshot()
        assertEquals(1, pendingFiles().size)
        RestoreRecovery.markerPresent = { _, _ -> throw IOException("db busy") }
        // Undo must refuse and leave the database untouched.
        assertEquals(RestoreResult.Failed, undo())
        assertEquals(mid, snapshot())
        assertEquals(1, pendingFiles().size)
    }

    @Test
    fun `unresolved pending blocks a new restore before staging`() = runBlocking {
        seedA(); seedB(); seedC()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        assertEquals(RestoreResult.Success, restoreWithoutPromotion(exportJson(dbC)))
        val mid = snapshot()
        assertEquals(1, pendingFiles().size)
        RestoreRecovery.markerPresent = { _, _ -> throw IOException("db busy") }
        // A new restore must not reach capture(): it would delete the
        // unresolved committed pending.
        assertEquals(RestoreResult.Failed, restoreWithCapture(exportJson(dbB)))
        assertEquals(mid, snapshot())
        assertEquals(1, pendingFiles().size)
        // Retry once the transient failure clears: reconcile promotes
        // the committed pending, the restore proceeds, and undo then
        // recovers the state the new restore replaced.
        RestoreRecovery.markerPresent = RestoreRecovery.defaultMarkerPresent
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        assertEquals(snapshot(dbB), snapshot())
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapshot(dbC), snapshot())
    }

    @Test
    fun `committed restore with corrupt staged snapshot drops both`() = runBlocking {
        seedA(); seedB(); seedC()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        assertTrue(RestoreRecovery.capture(ctx, db))
        val opId = pendingFiles().single().name
            .removePrefix("pre_restore.").removeSuffix(".pending")
        // Successfully-read-but-invalid JSON is DECISIVE (not a
        // transient read failure): pending AND stale slot drop and the
        // pass resolves — the marker is consumed too.
        pendingFiles().single().writeText("""{"version":2}""")
        assertEquals(
            RestoreRecovery.ReconcileOutcome.Clean,
            RestoreRecovery.reconcile(ctx, db)
        )
        assertEquals(0, pendingFiles().size)
        assertTrue(!RestoreRecovery.status(ctx).available)
        assertEquals(null, RestoreRecovery.read(ctx))
        assertTrue(!RestoreRecovery.defaultMarkerPresent(db, opId))
    }

    @Test
    fun `committed pending read failure is unresolved and blocks consumers`() = runBlocking {
        seedA(); seedB(); seedC()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        val slotJson = RestoreRecovery.read(ctx)
        // Restore C committed; its snapshot sits unresolved in staging.
        assertEquals(RestoreResult.Success, restoreWithoutPromotion(exportJson(dbC)))
        val mid = snapshot()
        assertEquals(1, pendingFiles().size)
        // An IOException reading the pending is NOT invalid content:
        // the pass reports Unresolved and deletes NOTHING — pending,
        // slot and marker all survive.
        RestoreRecovery.pendingReader = { throw IOException("io fail") }
        assertEquals(
            RestoreRecovery.ReconcileOutcome.Unresolved,
            RestoreRecovery.reconcile(ctx, db)
        )
        assertEquals(1, pendingFiles().size)
        assertEquals(slotJson, RestoreRecovery.read(ctx))
        assertTrue(!RestoreRecovery.status(ctx).available)
        // Undo is blocked — the live slot may be the stale undo.
        assertEquals(RestoreResult.Failed, undo())
        assertEquals(mid, snapshot())
        // A new restore is blocked before capture() can delete the
        // undecidable pending.
        assertEquals(RestoreResult.Failed, restoreWithCapture(exportJson(dbB)))
        assertEquals(mid, snapshot())
        assertEquals(1, pendingFiles().size)
        // Retry once reads work again: promotion + undo recover the
        // state the committed restore replaced.
        RestoreRecovery.pendingReader = RestoreRecovery.defaultPendingReader
        assertEquals(
            RestoreRecovery.ReconcileOutcome.Clean,
            RestoreRecovery.reconcile(ctx, db)
        )
        assertTrue(RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapshot(dbB), snapshot())
    }

    @Test
    fun `recovery dir listing failure is unresolved and preserves state`() = runBlocking {
        seedA(); seedB(); seedC()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        val slotJson = RestoreRecovery.read(ctx)
        // Stage a committed pending, then make the staging directory
        // unlistable: invisible pendings are UNRESOLVED, never empty.
        assertTrue(RestoreRecovery.capture(ctx, db))
        RestoreRecovery.pendingLister = { null }
        assertEquals(
            RestoreRecovery.ReconcileOutcome.Unresolved,
            RestoreRecovery.reconcile(ctx, db)
        )
        assertEquals(slotJson, RestoreRecovery.read(ctx))
        assertTrue(!RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Failed, undo())
        assertEquals(RestoreResult.Failed, restoreWithCapture(exportJson(dbC)))
        // With the listing restored, the pass promotes the committed
        // pending and undo recovers the correct snapshot.
        RestoreRecovery.pendingLister = RestoreRecovery.defaultPendingLister
        assertEquals(
            RestoreRecovery.ReconcileOutcome.Clean,
            RestoreRecovery.reconcile(ctx, db)
        )
        assertTrue(RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapshot(dbB), snapshot())
    }

    @Test
    fun `cancellation during promotion preserves the committed pending`() = runBlocking {
        seedA(); seedB()
        val snapA = snapshot()
        // The restore COMMITS, then promote() hits a cancellation
        // mid-resolution — the caller's catch must NOT discard the
        // committed pending, and the cancellation must propagate.
        RestoreRecovery.pendingReader = { throw CancellationException("stop") }
        try {
            restoreWithCapture(exportJson(dbB))
            fail("expected CancellationException")
        } catch (e: CancellationException) {
            // expected — propagates unchanged
        }
        RestoreRecovery.pendingReader = RestoreRecovery.defaultPendingReader
        // The committed pending survived untouched; reconcile
        // promotes it and undo recovers the pre-restore state.
        assertEquals(1, pendingFiles().size)
        assertEquals(
            RestoreRecovery.ReconcileOutcome.Clean,
            RestoreRecovery.reconcile(ctx, db)
        )
        assertTrue(RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapA, snapshot())
    }

    @Test
    fun `storage exception during promotion preserves the committed pending`() = runBlocking {
        seedA(); seedB()
        val snapA = snapshot()
        // Arm AFTER capture writes the pending: only promote()'s
        // staging-list fails — the restore already committed.
        var staged = false
        RestoreRecovery.fileWriter = { f, s ->
            RestoreRecovery.defaultFileWriter(f, s)
            staged = true
        }
        RestoreRecovery.pendingLister = { d ->
            if (staged) throw IOException("dir dead")
            RestoreRecovery.defaultPendingLister(d)
        }
        try {
            restoreWithCapture(exportJson(dbB))
            fail("expected IOException")
        } catch (e: IOException) {
            // expected — propagates from promote()
        }
        RestoreRecovery.pendingLister = RestoreRecovery.defaultPendingLister
        // The committed pending survived the caller's catch —
        // reconcile promotes it and undo recovers state A.
        assertEquals(1, pendingFiles().size)
        assertEquals(
            RestoreRecovery.ReconcileOutcome.Clean,
            RestoreRecovery.reconcile(ctx, db)
        )
        assertTrue(RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapA, snapshot())
    }

    @Test
    fun `cancellation during the promotion move preserves pending and slot`() = runBlocking {
        seedA(); seedB(); seedC()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        val slotJson = RestoreRecovery.read(ctx)
        // The C restore commits, then the MOVE itself is cancelled —
        // CancellationException must propagate without deleting the
        // committed pending OR the previous live slot.
        RestoreRecovery.mover = { _, _ -> throw CancellationException("stop") }
        try {
            restoreWithCapture(exportJson(dbC))
            fail("expected CancellationException")
        } catch (e: CancellationException) {
            // expected — propagates unchanged
        }
        RestoreRecovery.mover = RestoreRecovery.defaultMover
        assertEquals(1, pendingFiles().size)
        assertEquals(slotJson, RestoreRecovery.read(ctx))
        // Retry: the committed pending promotes and undo restores the
        // state the C restore replaced.
        assertEquals(
            RestoreRecovery.ReconcileOutcome.Clean,
            RestoreRecovery.reconcile(ctx, db)
        )
        assertTrue(RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapshot(dbB), snapshot())
    }

    @Test
    fun `caller cancellation never retries the promotion move`() = runBlocking {
        seedA(); seedB(); seedC()
        assertEquals(RestoreResult.Success, restoreWithCapture(exportJson(dbB)))
        val slotJson = RestoreRecovery.read(ctx)
        // First move throws CancellationException; a SECOND move would
        // succeed — if the cancelled caller wrongly retried promote(),
        // the pending would be consumed despite cancellation.
        var moveAttempts = 0
        RestoreRecovery.mover = { src, dst ->
            moveAttempts++
            if (moveAttempts == 1) throw CancellationException("stop")
            RestoreRecovery.defaultMover(src, dst)
        }
        try {
            restoreWithCapture(exportJson(dbC))
            fail("expected CancellationException")
        } catch (e: CancellationException) {
            // expected — propagates WITHOUT a second move attempt
        }
        RestoreRecovery.mover = RestoreRecovery.defaultMover
        assertEquals(1, moveAttempts)
        assertEquals(1, pendingFiles().size)
        assertEquals(slotJson, RestoreRecovery.read(ctx))
        // Later reconciliation promotes the committed pending and
        // undo recovers the state the C restore replaced.
        assertEquals(
            RestoreRecovery.ReconcileOutcome.Clean,
            RestoreRecovery.reconcile(ctx, db)
        )
        assertTrue(RestoreRecovery.status(ctx).available)
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapshot(dbB), snapshot())
    }

    @Test
    fun `undo resolves an interrupted promotion itself`() = runBlocking {
        seedA(); seedB()
        val snapA = snapshot()
        assertEquals(RestoreResult.Success, restoreWithoutPromotion(exportJson(dbB)))
        assertTrue(!RestoreRecovery.status(ctx).available)
        // The explicit undo action reconciles first: it promotes the
        // committed snapshot, then restores it through the same path.
        assertEquals(RestoreResult.Success, undo())
        assertEquals(snapA, snapshot())
        assertTrue(!RestoreRecovery.status(ctx).available)
    }
}
