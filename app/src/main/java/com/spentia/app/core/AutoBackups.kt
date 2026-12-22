package com.spentia.app.core

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.gson.Gson
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.data.repository.BackupValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.WeekFields
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * BAK-02a — automatic local backups.
 *
 * A daily WorkManager job reuses [BackupManager.export] (which already
 * revalidates its output against the restore contract) and writes the
 * JSON snapshot to app-private storage — never anywhere Android Auto
 * Backup can upload it (see `backup_rules.xml` /
 * `data_extraction_rules.xml`, which exclude `auto_backups/` from
 * cloud backup while still allowing local device-to-device transfer).
 *
 * Policy (all deterministic):
 * - At most one successful backup per local day. A repeat run on the
 *   same day is skipped; a run on a later day whose data fingerprint
 *   matches the last stored backup reports "unchanged" and writes
 *   nothing. Failed attempts may retry within the same day.
 * - Files are named `daily-YYYY-MM-DD.json` (ISO date). A same-day
 *   rewrite replaces the same file, so the daily slot can never
 *   accumulate duplicates.
 * - Weekly slot: the FIRST successful backup of each ISO week
 *   (WeekFields.ISO) also writes `weekly-GGGG-Www.json`. Overlap is
 *   intentional: a snapshot can occupy a daily and a weekly slot at
 *   once (the file content is duplicated, ~same bytes, two entries).
 * - Retention: newest 7 daily + newest 4 weekly files by name order
 *   are kept; the just-written file is always protected, even if the
 *   device clock moved backwards. Pruning only runs AFTER a
 *   successful write — a failed run can never delete the last valid
 *   backup.
 * - Writes are atomic (tmp file + rename); stale `.tmp` files from a
 *   killed process are cleaned on the next run.
 */
object AutoBackups {

    const val WORK_NAME = "auto-backup"
    const val DIR_NAME = "auto_backups"
    const val DAILY_KEEP = 7
    const val WEEKLY_KEEP = 4
    private const val DAILY_PREFIX = "daily-"
    private const val WEEKLY_PREFIX = "weekly-"
    private const val EXT = ".json"

    private const val PREFS_NAME = "auto_backups"
    private const val KEY_ATTEMPT_MS = "last_attempt_ms"
    private const val KEY_RESULT = "last_result"
    private const val KEY_FILE = "last_file"
    private const val KEY_FINGERPRINT = "last_fingerprint"
    private const val KEY_ERROR = "last_error"

    private val gson = Gson()
    private val runMutex = Mutex()

    /** Injectable clock — tests drive the schedule with fixed instants. */
    internal var now: () -> Long = { System.currentTimeMillis() }

    /** Injectable export — tests simulate an incompatible snapshot. */
    internal var exporter: suspend (SpentIADatabase) -> BackupManager.ExportResult =
        { db -> BackupManager.export(db) }

    /** Injectable database — tests run against an in-memory instance. */
    internal var databaseProvider: (Context) -> SpentIADatabase =
        { SpentIADatabase.get(it) }

    /** Atomic write: tmp file + atomic move within the same directory.
     * REPLACE_EXISTING is required — same-day rewrites and repeated
     * pre-restore captures overwrite an existing slot. */
    internal val defaultFileWriter: (File, String) -> Unit = { file, json ->
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json)
        try {
            java.nio.file.Files.move(
                tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE
            )
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            java.nio.file.Files.move(
                tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    /** Injectable writer — tests simulate storage failures. */
    internal var fileWriter: (File, String) -> Unit = defaultFileWriter

    /** Terminal state of a run; persisted as the user-visible status. */
    enum class ResultCode {
        WRITTEN,
        UNCHANGED,
        SKIPPED_TODAY,
        EXPORT_INCOMPATIBLE,
        WRITE_FAILED
    }

    /** Snapshot of what the Settings screen shows. Contains no
     * financial content — only timestamps and a coarse outcome. */
    data class Status(
        val attempted: Boolean,
        val lastAttemptMs: Long,
        val lastResult: ResultCode?,
        val lastFile: String?,
        /** False when [lastFile] names a file that no longer exists —
         * the UI must not present a usable backup that isn't there. */
        val lastFileExists: Boolean,
        val error: String?,
        val dailyCount: Int,
        val weeklyCount: Int
    )

    fun schedule(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<Worker>(1, TimeUnit.DAYS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(true)
                        .build()
                )
                .build()
        )
    }

    fun status(context: Context): Status {
        val p = prefs(context)
        val dir = dir(context)
        val lastFile = p.getString(KEY_FILE, null)
        return Status(
            attempted = p.contains(KEY_ATTEMPT_MS),
            lastAttemptMs = p.getLong(KEY_ATTEMPT_MS, 0L),
            lastResult = p.getString(KEY_RESULT, null)
                ?.let { runCatching { ResultCode.valueOf(it) }.getOrNull() },
            lastFile = lastFile,
            lastFileExists = lastFile != null && File(dir, lastFile).isFile,
            error = p.getString(KEY_ERROR, null),
            dailyCount = dir.list()?.count { it.startsWith(DAILY_PREFIX) && it.endsWith(EXT) } ?: 0,
            weeklyCount = dir.list()?.count { it.startsWith(WEEKLY_PREFIX) && it.endsWith(EXT) } ?: 0
        )
    }

    suspend fun run(context: Context): ResultCode = runMutex.withLock {
        runLocked(context, Instant.ofEpochMilli(now()).atZone(ZoneId.systemDefault()).toLocalDate())
    }

    internal suspend fun runLocked(context: Context, today: LocalDate): ResultCode {
        val p = prefs(context)
        val dir = dir(context).apply { mkdirs() }
        val lastFile = p.getString(KEY_FILE, null)
        val lastFileExists = lastFile != null && File(dir, lastFile).isFile
        // At most one successful/unchanged backup per local day — and
        // only while the referenced file actually exists. Platform
        // backup can restore SharedPreferences without the excluded
        // backup files (or the file can be lost), which would leave a
        // successful status pointing at nothing: fall through and
        // regenerate a validated backup instead. Failures are allowed
        // to retry — they are recorded but do not close the day.
        if (p.getLong(KEY_ATTEMPT_MS, 0L).toLocalDate() == today && lastFileExists &&
            p.getString(KEY_RESULT, null).let {
                it == ResultCode.WRITTEN.name || it == ResultCode.UNCHANGED.name
            }
        ) {
            return ResultCode.SKIPPED_TODAY
        }

        dir.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }

        val result = try {
            when (val export = exporter(databaseProvider(context))) {
                is BackupManager.ExportResult.Incompatible -> {
                    record(context, ResultCode.EXPORT_INCOMPATIBLE, null, "incompatible")
                    ResultCode.EXPORT_INCOMPATIBLE
                }
                is BackupManager.ExportResult.Success -> {
                    val data = parseValidated(export.json) ?: run {
                        record(context, ResultCode.EXPORT_INCOMPATIBLE, null, "unparseable")
                        return@runLocked ResultCode.EXPORT_INCOMPATIBLE
                    }
                    val fp = fingerprint(data)
                    if (fp == p.getString(KEY_FINGERPRINT, null) && lastFileExists) {
                        record(context, ResultCode.UNCHANGED, lastFile, null)
                        ResultCode.UNCHANGED
                    } else {
                        val daily = File(dir, "$DAILY_PREFIX$today$EXT")
                        fileWriter(daily, export.json)
                        val written = mutableListOf(daily.name)
                        if (!weeklyFileExists(dir, today)) {
                            val weekly = File(dir, "$WEEKLY_PREFIX${isoWeek(today)}$EXT")
                            fileWriter(weekly, export.json)
                            written.add(weekly.name)
                        }
                        prune(dir, DAILY_PREFIX, DAILY_KEEP, written)
                        prune(dir, WEEKLY_PREFIX, WEEKLY_KEEP, written)
                        record(context, ResultCode.WRITTEN, daily.name, null, fp)
                        ResultCode.WRITTEN
                    }
                }
            }
        } catch (e: CancellationException) {
            // A cancelled worker must see the cancellation — recording it
            // as a write failure would be wrong and swallowing it would
            // break WorkManager's lifecycle handling.
            throw e
        } catch (e: Exception) {
            record(context, ResultCode.WRITE_FAILED, null, e.javaClass.simpleName)
            ResultCode.WRITE_FAILED
        }
        return result
    }

    /**
     * Canonical digest of a snapshot: lists are sorted by id (several
     * DAOs have no ORDER BY) and `exportedAt` is zeroed — equal data
     * always yields equal fingerprints regardless of query order or
     * export time.
     */
    internal fun fingerprint(data: BackupManager.BackupData): String {
        val canonical = data.copy(
            exportedAt = 0L,
            categories = data.categories?.sortedBy { it.id },
            rules = data.rules?.sortedBy { it.id },
            expenses = data.expenses?.sortedBy { it.id },
            trips = data.trips?.sortedBy { it.id },
            installments = data.installments?.sortedBy { it.id },
            fxRates = data.fxRates?.sortedWith(
                compareBy({ it.requestDate }, { it.base }, { it.quote })
            )
        )
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(gson.toJson(canonical).toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun dir(context: Context): File = File(context.filesDir, DIR_NAME)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun Long.toLocalDate(): LocalDate? =
        if (this <= 0) null
        else Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()).toLocalDate()

    private fun isoWeek(date: LocalDate): String {
        val week = date.get(WeekFields.ISO.weekOfWeekBasedYear())
        val year = date.get(WeekFields.ISO.weekBasedYear())
        return String.format(Locale.US, "%04d-W%02d", year, week)
    }

    private fun weeklyFileExists(dir: File, today: LocalDate): Boolean =
        File(dir, "$WEEKLY_PREFIX${isoWeek(today)}$EXT").isFile

    /**
     * Keeps the newest [keep] `prefix-*.json` files by name order —
     * ISO names sort chronologically. [protected] names are never
     * deleted (the file just written survives even a backwards clock).
     */
    private fun prune(dir: File, prefix: String, keep: Int, protected: Collection<String>) {
        val files = dir.listFiles()
            ?.filter { it.name.startsWith(prefix) && it.name.endsWith(EXT) }
            ?.sortedBy { it.name }
            .orEmpty()
        val excess = files.size - keep
        if (excess <= 0) return
        files.take(excess).forEach { if (it.name !in protected) it.delete() }
    }

    private fun record(
        context: Context,
        result: ResultCode,
        file: String?,
        error: String?,
        fingerprint: String? = null
    ) {
        prefs(context).edit()
            .putLong(KEY_ATTEMPT_MS, now())
            .putString(KEY_RESULT, result.name)
            // A failed run keeps pointing at the last good file — the
            // status line stays truthful and UNCHANGED detection still
            // finds the snapshot the fingerprint belongs to.
            .apply { if (file != null) putString(KEY_FILE, file) }
            .putString(KEY_ERROR, error)
            .apply { if (fingerprint != null) putString(KEY_FINGERPRINT, fingerprint) }
            .apply()
    }

    private fun parseValidated(json: String): BackupManager.BackupData? =
        when (val r = BackupValidator.parse(json)) {
            is BackupValidator.Result.Ok -> r.data
            else -> null
        }

    class Worker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result = when (run(applicationContext)) {
            ResultCode.WRITE_FAILED ->
                if (runAttemptCount < 3) Result.retry() else Result.success()
            else -> Result.success()
        }
    }
}
