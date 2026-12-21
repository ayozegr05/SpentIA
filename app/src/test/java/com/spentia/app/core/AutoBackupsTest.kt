package com.spentia.app.core

import androidx.room.Room
import com.spentia.app.core.AutoBackups.ResultCode
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.data.repository.BackupValidator
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

/**
 * BAK-02a regression tests. Fully synthetic fixtures, in-memory Room
 * database, fake clock — no WorkManager, no device storage beyond the
 * Robolectric sandbox filesDir.
 */
@RunWith(RobolectricTestRunner::class)
class AutoBackupsTest {

    private lateinit var db: SpentIADatabase
    private lateinit var backupDir: File
    private val zone: ZoneId = ZoneId.systemDefault()

    private var fakeMs: Long = 0L

    private fun setDay(date: LocalDate) {
        fakeMs = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    }

    private suspend fun addExpense(amountCents: Long, ts: Long, merchant: String = "Test") {
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = amountCents,
                currency = "EUR",
                merchant = merchant,
                categoryId = null,
                sourcePackage = "test",
                rawText = null,
                timestamp = ts,
                type = ExpenseType.EXPENSE
            )
        )
    }

    private fun files(prefix: String): List<File> =
        backupDir.listFiles()
            ?.filter { it.name.startsWith(prefix) && it.name.endsWith(".json") }
            ?.sortedBy { it.name }
            .orEmpty()

    @Before
    fun setUp() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, SpentIADatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.categoryDao().insertAll(
            listOf(CategoryEntity(name = "Test", icon = "test", colorHex = "#000000"))
        )
        backupDir = File(context.filesDir, AutoBackups.DIR_NAME)
        backupDir.deleteRecursively()
        backupDir.mkdirs()
        context.getSharedPreferences("auto_backups", 0).edit().clear().commit()

        AutoBackups.now = { fakeMs }
        AutoBackups.databaseProvider = { db }
        AutoBackups.exporter = { BackupManager.export(it) }
        AutoBackups.fileWriter = AutoBackups.defaultFileWriter
        Unit
    }

    @After
    fun tearDown() {
        db.close()
        backupDir.deleteRecursively()
        AutoBackups.now = { System.currentTimeMillis() }
        AutoBackups.databaseProvider = { SpentIADatabase.get(it) }
        AutoBackups.exporter = { BackupManager.export(it) }
        AutoBackups.fileWriter = AutoBackups.defaultFileWriter
    }

    // --- changed vs unchanged ------------------------------------------------

    @Test
    fun `first run writes a valid daily backup`() = runBlocking {
        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(RuntimeEnvironment.getApplication()))
        val daily = files("daily-")
        assertEquals(1, daily.size)
        assertEquals("daily-2026-12-14.json", daily[0].name)
        // The written file must satisfy the same contract restore enforces.
        assertTrue(
            BackupValidator.parse(daily[0].readText())
                is BackupValidator.Result.Ok
        )
    }

    @Test
    fun `same day second run is skipped`() = runBlocking {
        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs)
        val ctx = RuntimeEnvironment.getApplication()
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        addExpense(2_000, fakeMs)
        assertEquals(ResultCode.SKIPPED_TODAY, AutoBackups.run(ctx))
        assertEquals(1, files("daily-").size)
    }

    @Test
    fun `stale success status with missing file regenerates same day`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        // Simulate SharedPreferences restored without the excluded
        // backup files (platform restore) or a lost file.
        files("daily-").single().delete()

        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        val regenerated = files("daily-").single()
        assertTrue(regenerated.isFile)
        assertTrue(
            BackupValidator.parse(regenerated.readText())
                is BackupValidator.Result.Ok
        )
    }

    @Test
    fun `status never claims a usable backup when the file is missing`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))

        files("daily-").single().delete()
        val st = AutoBackups.status(ctx)
        assertEquals(ResultCode.WRITTEN, st.lastResult)
        assertEquals("daily-2026-12-14.json", st.lastFile)
        assertTrue(!st.lastFileExists)
        assertEquals(0, st.dailyCount)
    }

    @Test
    fun `unchanged data with missing file still regenerates`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        files("daily-").single().delete()

        // Next day, data unchanged but the snapshot is gone — the
        // fingerprint match must not suppress regeneration.
        setDay(LocalDate.of(2026, 12, 15))
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        assertEquals(listOf("daily-2026-12-15.json"), files("daily-").map { it.name })
    }

    @Test
    fun `cancellation propagates and records no failure`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs)
        AutoBackups.exporter = {
            throw kotlinx.coroutines.CancellationException("worker cancelled")
        }
        var thrown: Throwable? = null
        try {
            AutoBackups.run(ctx)
        } catch (e: kotlinx.coroutines.CancellationException) {
            thrown = e
        }
        assertTrue(thrown is kotlinx.coroutines.CancellationException)
        // A cancellation is not a backup failure — nothing is recorded.
        assertTrue(!AutoBackups.status(ctx).attempted)
    }

    @Test
    fun `next day with unchanged data writes nothing`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        setDay(LocalDate.of(2026, 12, 15))
        assertEquals(ResultCode.UNCHANGED, AutoBackups.run(ctx))
        assertEquals(1, files("daily-").size)
        val st = AutoBackups.status(ctx)
        assertEquals(ResultCode.UNCHANGED, st.lastResult)
    }

    @Test
    fun `next day with changed data writes a new backup`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        setDay(LocalDate.of(2026, 12, 15))
        addExpense(5_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        assertEquals(listOf("daily-2026-12-14.json", "daily-2026-12-15.json"),
            files("daily-").map { it.name })
    }

    // --- retention -------------------------------------------------------------

    @Test
    fun `daily retention keeps newest seven`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        var day = LocalDate.of(2026, 12, 1)
        repeat(10) { i ->
            setDay(day)
            addExpense(1_000L + i, fakeMs)
            assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
            day = day.plusDays(1)
        }
        val names = files("daily-").map { it.name }
        assertEquals(AutoBackups.DAILY_KEEP, names.size)
        assertEquals("daily-2026-12-04.json", names.first())
        assertEquals("daily-2026-12-10.json", names.last())
    }

    @Test
    fun `weekly slot takes first backup of each ISO week only`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        // Monday + Tuesday of the same ISO week, data changed both days.
        setDay(LocalDate.of(2026, 11, 2)) // Mon ISO W45
        addExpense(1_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        val weekly = files("weekly-").single()
        assertEquals("weekly-2026-W45.json", weekly.name)
        val content = weekly.readText()

        setDay(LocalDate.of(2026, 11, 3)) // Tue, same ISO week
        addExpense(2_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        assertEquals(1, files("weekly-").size)
        assertEquals(content, files("weekly-").single().readText())

        setDay(LocalDate.of(2026, 11, 9)) // Mon ISO W46
        addExpense(3_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        assertEquals(
            listOf("weekly-2026-W45.json", "weekly-2026-W46.json"),
            files("weekly-").map { it.name }
        )
    }

    @Test
    fun `weekly retention keeps newest four across week boundaries`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        // Six consecutive ISO weeks starting Mon 2026-11-02.
        var day = LocalDate.of(2026, 11, 2)
        repeat(6) { i ->
            setDay(day)
            addExpense(1_000L + i, fakeMs)
            assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
            day = day.plusWeeks(1)
        }
        val names = files("weekly-").map { it.name }
        assertEquals(AutoBackups.WEEKLY_KEEP, names.size)
        assertEquals(
            listOf(
                "weekly-2026-W47.json", "weekly-2026-W48.json",
                "weekly-2026-W49.json", "weekly-2026-W50.json"
            ),
            names
        )
    }

    @Test
    fun `year boundary uses ISO week-year`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        // 2026-12-28 is Monday of ISO week 53 of week-year 2026.
        setDay(LocalDate.of(2026, 12, 28))
        addExpense(1_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        assertEquals(listOf("weekly-2026-W53.json"), files("weekly-").map { it.name })
        // 2027-01-01 (Friday) belongs to the same ISO week — no second weekly.
        setDay(LocalDate.of(2027, 1, 1))
        addExpense(2_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        assertEquals(1, files("weekly-").size)
        // The first day of ISO week 2027-W01 (Mon 2027-01-04) opens a slot.
        setDay(LocalDate.of(2027, 1, 4))
        addExpense(3_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        assertEquals(
            listOf("weekly-2026-W53.json", "weekly-2027-W01.json"),
            files("weekly-").map { it.name }
        )
    }

    // --- failures ---------------------------------------------------------------

    @Test
    fun `write failure preserves the last valid backup`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        val good = files("daily-").single()

        AutoBackups.fileWriter = { _, _ -> throw IOException("disk full") }
        setDay(LocalDate.of(2026, 12, 15))
        addExpense(2_000, fakeMs)
        assertEquals(ResultCode.WRITE_FAILED, AutoBackups.run(ctx))

        assertTrue(good.isFile)
        assertTrue(
            BackupValidator.parse(good.readText()) is BackupValidator.Result.Ok
        )
        assertEquals(ResultCode.WRITE_FAILED, AutoBackups.status(ctx).lastResult)

        // Recovery: next day the writer is healthy again.
        AutoBackups.fileWriter = AutoBackups.defaultFileWriter
        setDay(LocalDate.of(2026, 12, 16))
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        assertTrue(files("daily-").size >= 2)
    }

    @Test
    fun `incompatible export never marks success nor touches files`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs)
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))
        val before = files("daily-").map { it.name to it.readText() }

        AutoBackups.exporter = { BackupManager.ExportResult.Incompatible("bad row") }
        setDay(LocalDate.of(2026, 12, 15))
        assertEquals(ResultCode.EXPORT_INCOMPATIBLE, AutoBackups.run(ctx))
        assertEquals(before, files("daily-").map { it.name to it.readText() })
        assertEquals(ResultCode.EXPORT_INCOMPATIBLE, AutoBackups.status(ctx).lastResult)

        // Next day with a healthy exporter: the data did not change since
        // the last good snapshot, so it is reported unchanged, not written.
        AutoBackups.exporter = { BackupManager.export(it) }
        setDay(LocalDate.of(2026, 12, 16))
        assertEquals(ResultCode.UNCHANGED, AutoBackups.run(ctx))
    }

    // --- concurrency -------------------------------------------------------------

    @Test
    fun `concurrent runs serialize to a single write`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs)
        val a = async { AutoBackups.run(ctx) }
        val b = async { AutoBackups.run(ctx) }
        val results = setOf(a.await(), b.await())
        assertEquals(setOf(ResultCode.WRITTEN, ResultCode.SKIPPED_TODAY), results)
        assertEquals(1, files("daily-").size)
    }

    // --- restore compatibility ----------------------------------------------------

    @Test
    fun `written backup restores into a fresh database`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val tripId = db.tripDao().insert(
            TripEntity(name = "Testviaje", startDate = fakeMs, endDate = fakeMs)
        )
        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs, "Hotel")
        db.expenseDao().getAll().lastOrNull()?.let {
            db.expenseDao().update(it.copy(tripId = tripId))
        }
        assertEquals(ResultCode.WRITTEN, AutoBackups.run(ctx))

        val json = files("daily-").single().readText()
        val fresh = Room.inMemoryDatabaseBuilder(ctx, SpentIADatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val r = BackupManager.restore(fresh, json)
            assertEquals(BackupManager.RestoreResult.Success, r)
            assertEquals(1, fresh.expenseDao().getAll().size)
            assertEquals(tripId, fresh.expenseDao().getAll()[0].tripId)
            assertEquals(1, fresh.tripDao().getAll().size)
        } finally {
            fresh.close()
        }
    }

    // --- status surface ------------------------------------------------------------

    @Test
    fun `status reflects attempts and retained file counts`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val empty = AutoBackups.status(ctx)
        assertTrue(!empty.attempted)

        setDay(LocalDate.of(2026, 12, 14))
        addExpense(1_000, fakeMs)
        AutoBackups.run(ctx)
        val st = AutoBackups.status(ctx)
        assertTrue(st.attempted)
        assertEquals(ResultCode.WRITTEN, st.lastResult)
        assertEquals("daily-2026-12-14.json", st.lastFile)
        assertEquals(1, st.dailyCount)
        assertEquals(1, st.weeklyCount)
    }
}
