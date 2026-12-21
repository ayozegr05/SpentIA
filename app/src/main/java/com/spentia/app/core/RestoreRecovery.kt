package com.spentia.app.core

import android.content.Context
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.data.repository.BackupValidator
import kotlinx.coroutines.CancellationException
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * BAK-02b — pre-restore recovery snapshot and undo.
 *
 * Before a destructive restore replaces the database, the current
 * state is exported through the SAME validated contract
 * ([BackupManager.export] revalidates its own output) inside the
 * destructive transaction itself — the snapshot reads exactly the
 * rows that transaction is about to replace, so no concurrent write
 * can slip between snapshot and replacement. The export is persisted
 * atomically into a STAGING file, and only promoted to the single
 * live slot `files/recovery/pre_restore.json` after the restore
 * reports success.
 *
 * Safety properties:
 * - Exactly one recovery slot. Staging + explicit promotion mean a
 *   failed or cancelled restore can never overwrite the previous
 *   usable snapshot — a leftover `pre_restore.pending` from a killed
 *   process is never promoted (promotion runs only on an explicit
 *   success signal, never on file existence) and is overwritten or
 *   discarded by the next run.
 * - The undo action never writes the slot: it is consumed only AFTER
 *   a successful undo restore, so failures and cancellations keep
 *   recovery available.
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
    private const val PENDING_NAME = "pre_restore.pending"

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

    /**
     * Availability requires a slot that actually parses under the
     * restore contract — file existence alone is not proof (a corrupt
     * or truncated write must never surface as a usable undo).
     */
    fun status(context: Context): Status {
        val f = file(context)
        val usable = f.isFile &&
            runCatching { f.readText() }.getOrNull()
                ?.let { BackupValidator.parse(it) is BackupValidator.Result.Ok } == true
        return Status(available = usable, createdMs = if (usable) f.lastModified() else 0L)
    }

    /**
     * Exports the current database and stages it as the recovery
     * snapshot (atomic write of `pre_restore.pending`). Returns false
     * on an incompatible export or any storage failure — callers must
     * then ABORT the restore. Cancellation is never swallowed: it
     * propagates like any worker cancellation.
     *
     * Must be called INSIDE the restore's destructive transaction so
     * the staged snapshot matches the exact rows being replaced.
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
        val target = pendingFile(context)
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
     * Promotes the staged snapshot to the live slot (atomic replace).
     * Call ONLY after the restore transaction reports success — never
     * on staging-file existence. If the move fails the previous slot
     * is left untouched: still a valid, older recovery.
     */
    fun promote(context: Context) {
        val pending = pendingFile(context)
        if (!pending.isFile) return
        val slot = file(context)
        runCatching {
            Files.move(
                pending.toPath(), slot.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        }.onFailure {
            runCatching {
                Files.move(
                    pending.toPath(), slot.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        }
    }

    /** Drops a staged-but-unpromoted snapshot (failed/cancelled
     * restore). No-op when nothing is staged. */
    fun discardPending(context: Context) {
        pendingFile(context).delete()
    }

    /**
     * Undo: restores the slot through the same validated path —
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
        pendingFile(context).delete()
        File(dir(context), "$FILE_NAME.tmp").delete()
    }

    private fun dir(context: Context): File = File(context.filesDir, DIR_NAME)

    private fun file(context: Context): File = File(dir(context), FILE_NAME)

    private fun pendingFile(context: Context): File = File(dir(context), PENDING_NAME)
}
