package com.spentia.app.core

import android.content.Context
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.repository.BackupManager
import kotlinx.coroutines.CancellationException
import java.io.File

/**
 * BAK-02b — pre-restore recovery snapshot and undo.
 *
 * Before a destructive restore replaces the database, the current
 * state is exported through the SAME validated contract
 * ([BackupManager.export] revalidates its own output) and persisted
 * atomically into a single dedicated slot: `files/recovery/pre_restore.json`.
 *
 * Safety properties:
 * - Exactly one recovery slot. A new restore overwrites it atomically
 *   (tmp + rename); the undo action never writes it — the slot is only
 *   consumed AFTER a successful undo restore, so failures and
 *   cancellations keep recovery available.
 * - Isolation: the slot lives outside `auto_backups/`, so BAK-02a
 *   retention can never prune it; `backup_rules.xml` /
 *   `data_extraction_rules.xml` exclude `recovery/` from cloud backup
 *   (device-to-device transfer allowed, like the automatic backups).
 * - Nothing is restored automatically: the file is only read through
 *   the explicit, confirmed "Deshacer restauración" action.
 * - No financial content is ever logged — the snapshot is opaque JSON
 *   handled like the manual export.
 */
object RestoreRecovery {

    const val DIR_NAME = "recovery"
    private const val FILE_NAME = "pre_restore.json"

    /** Injectable export — tests simulate an incompatible snapshot. */
    internal var exporter: suspend (SpentIADatabase) -> BackupManager.ExportResult =
        { db -> BackupManager.export(db) }

    /** Atomic write: tmp file + rename within the same directory. */
    internal val defaultFileWriter: (File, String) -> Unit =
        AutoBackups.defaultFileWriter

    /** Injectable writer — tests simulate storage failures. */
    internal var fileWriter: (File, String) -> Unit = defaultFileWriter

    /** Snapshot of what the Settings screen shows. */
    data class Status(val available: Boolean, val createdMs: Long)

    fun status(context: Context): Status {
        val f = file(context)
        val exists = f.isFile
        return Status(available = exists, createdMs = if (exists) f.lastModified() else 0L)
    }

    /**
     * Exports and persists the current database as the recovery
     * snapshot. Returns false on an incompatible export or any storage
     * failure — callers must then ABORT the restore. Cancellation is
     * never swallowed: it propagates like any worker cancellation.
     */
    suspend fun capture(context: Context, db: SpentIADatabase): Boolean {
        val export = try {
            exporter(db)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        }
        if (export !is BackupManager.ExportResult.Success) return false
        val target = file(context)
        return try {
            target.parentFile?.mkdirs()
            fileWriter(target, export.json)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Undo: restores the snapshot through the same validated path —
     * the file is re-validated, then all tables are replaced in one
     * transaction under the usual generation invalidation. The slot is
     * deliberately NOT recaptured here: the state being undone must
     * never overwrite the recovery snapshot. The slot is consumed only
     * after the restore reports success; any failure (invalid file,
     * rolled-back transaction) or cancellation keeps it available.
     *
     * Callers MUST hold [InstallmentReminders.withRestoreLock] — the
     * generation bump requires it, exactly like a regular restore.
     */
    suspend fun undo(context: Context, db: SpentIADatabase): BackupManager.RestoreResult {
        val json = read(context) ?: return BackupManager.RestoreResult.Failed
        val result = BackupManager.restore(db, json) {
            InstallmentReminders.bumpGeneration(context)
        }
        if (result is BackupManager.RestoreResult.Success) {
            clear(context)
        }
        return result
    }

    /** Raw snapshot JSON, or null if absent/unreadable. The validated
     * restore path re-validates it before writing anything. */
    fun read(context: Context): String? =
        file(context).takeIf { it.isFile }
            ?.let { runCatching { it.readText() }.getOrNull() }

    /** Consumes the slot. Call only AFTER a successful undo restore. */
    fun clear(context: Context) {
        file(context).delete()
        File(dir(context), "$FILE_NAME.tmp").delete()
    }

    private fun dir(context: Context): File = File(context.filesDir, DIR_NAME)

    private fun file(context: Context): File = File(dir(context), FILE_NAME)
}
