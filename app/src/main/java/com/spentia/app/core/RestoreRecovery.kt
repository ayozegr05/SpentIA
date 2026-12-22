package com.spentia.app.core

import android.content.Context
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.money.FxDates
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
 * can slip between snapshot and replacement.
 *
 * Crash-safe staging: the staged file is named
 * `pre_restore.<targetFingerprint>.pending`, where the tag is the
 * canonical fingerprint of the incoming backup as restored. That
 * binds the pending file to its restore's COMMIT without any DB
 * schema change:
 * - A rolled-back restore leaves the DB equal to the staged snapshot
 *   (fingerprint match) — safe to discard the pending file.
 * - A committed restore leaves the DB equal to the tagged target —
 *   the pending file may be promoted to the live slot, even after a
 *   process died between commit and promotion ([reconcile]).
 * - Anything else is unverifiable: the pending is dropped and the
 *   (potentially stale) slot is removed rather than offered as an
 *   undo for a restore it may not belong to.
 *
 * Safety properties:
 * - Exactly one recovery slot. Promotion is an explicit post-success
 *   step — never driven by pending-file existence alone.
 * - The undo action never writes the slot: it is consumed only AFTER
 *   a successful undo restore, so failures and cancellations keep
 *   recovery available.
 * - Isolation: the slot lives outside `auto_backups/`, so BAK-02a
 *   retention can never prune it; `backup_rules.xml` /
 *   `data_extraction_rules.xml` exclude `recovery/` from cloud backup
 *   (device-to-device transfer allowed, like the automatic backups).
 * - Nothing is restored automatically: [reconcile] only moves files;
 *   the slot is only read through the explicit, confirmed "Deshacer
 *   restauración" action.
 * - No financial content is ever logged — the snapshot is opaque JSON
 *   handled like the manual export.
 */
object RestoreRecovery {

    const val DIR_NAME = "recovery"
    private const val FILE_NAME = "pre_restore.json"
    private const val PENDING_PREFIX = "pre_restore."
    private const val PENDING_SUFFIX = ".pending"

    /** Injectable export — tests simulate an incompatible snapshot. */
    internal var exporter: suspend (SpentIADatabase) -> BackupManager.ExportResult =
        { db -> BackupManager.export(db) }

    /** Atomic write: tmp file + rename within the same directory. */
    internal val defaultFileWriter: (File, String) -> Unit =
        AutoBackups.defaultFileWriter

    /** Injectable writer — tests simulate storage failures. */
    internal var fileWriter: (File, String) -> Unit = defaultFileWriter

    /** Injectable file move — tests simulate promotion failures. */
    internal var mover: (File, File) -> Unit = { src, dst ->
        try {
            Files.move(
                src.toPath(), dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(
                src.toPath(), dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }
    internal val defaultMover: (File, File) -> Unit = mover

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
     * Exports the current database and stages it as
     * `pre_restore.<targetFp>.pending` (atomic write), where the tag
     * is the fingerprint of the incoming backup as it will exist once
     * restored. Returns false on an incompatible export, an
     * unparseable incoming file or any storage failure — callers must
     * then ABORT the restore. Cancellation is never swallowed: it
     * propagates like any worker cancellation.
     *
     * Must be called INSIDE the restore's destructive transaction so
     * the staged snapshot matches the exact rows being replaced.
     */
    suspend fun capture(context: Context, db: SpentIADatabase, incomingJson: String): Boolean {
        val export = try {
            exporter(db)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        }
        if (export !is BackupManager.ExportResult.Success) return false
        val target = expectedFingerprint(incomingJson) ?: return false
        return try {
            dir(context).mkdirs()
            listPending(context).forEach { it.delete() }
            fileWriter(pendingFile(context, target), export.json)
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
     * on staging-file existence. If the move fails the stale slot is
     * removed rather than offered as an undo for a restore it does not
     * belong to; the pending file stays so [reconcile] can retry.
     * Returns false when promotion could not complete.
     */
    fun promote(context: Context): Boolean {
        val pending = listPending(context).singleOrNull() ?: return true
        return promoteFile(context, pending)
    }

    /** Drops staged-but-unpromoted snapshots (failed/cancelled
     * restore). No-op when nothing is staged. */
    fun discardPending(context: Context) {
        listPending(context).forEach { it.delete() }
        dir(context).listFiles()
            ?.filter { it.name.endsWith(".tmp") }
            ?.forEach { it.delete() }
    }

    /**
     * Startup/retry reconciliation: resolves any staged snapshot left
     * by a process that died between the restore commit and promotion.
     * NEVER restores data — it only moves or deletes files:
     * - DB fingerprint == pending tag && != snapshot fingerprint → the
     *   restore committed → promote (this is proof, not existence).
     * - DB fingerprint == snapshot fingerprint → the restore rolled
     *   back → discard pending, keep the previous (still correct) slot.
     * - Anything else (ambiguous state, corrupt pending) → discard the
     *   pending and drop the slot: an unverifiable undo is worse than
     *   none.
     * - DB fingerprint uncomputable → drop the stale slot but keep the
     *   pending for a later reconcile.
     */
    suspend fun reconcile(context: Context, db: SpentIADatabase) {
        val pendings = listPending(context)
        if (pendings.isEmpty()) return
        val dbFp = currentFingerprint(db)
        pendings.forEach { p ->
            val tag = p.name
                .removePrefix(PENDING_PREFIX).removeSuffix(PENDING_SUFFIX)
            val snapFp = fingerprintOfJson(
                runCatching { p.readText() }.getOrNull()
            )
            when {
                dbFp != null && snapFp != null && dbFp == tag && dbFp != snapFp ->
                    promoteFile(context, p)
                dbFp == null -> file(context).delete()
                snapFp != null && dbFp == snapFp -> p.delete()
                else -> {
                    p.delete()
                    file(context).delete()
                }
            }
        }
    }

    /**
     * Undo: reconciles any leftover staging (extra safety — a crash
     * mid-undo is impossible here but harmless to cover), then restores
     * the slot through the same validated path — the file is
     * re-validated, then all tables are replaced in one transaction
     * under the usual generation invalidation. The slot is
     * deliberately NOT recaptured: the state being undone must never
     * overwrite the recovery snapshot. The slot is consumed only after
     * the restore reports success; any failure (invalid file,
     * rolled-back transaction) or cancellation keeps it available.
     *
     * Callers MUST hold [InstallmentReminders.withRestoreLock] — the
     * generation bump requires it, exactly like a regular restore.
     */
    suspend fun undo(context: Context, db: SpentIADatabase): BackupManager.RestoreResult {
        reconcile(context, db)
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

    /** Consumes the slot and any staging leftovers. Call only AFTER a
     * successful undo restore. */
    fun clear(context: Context) {
        file(context).delete()
        discardPending(context)
        File(dir(context), "$FILE_NAME.tmp").delete()
    }

    // ---------- internals ----------

    /** Canonical fingerprint of the DB as it would exist AFTER
     * restoring [json] — same normalization restore applies (default
     * type, frozen fxDate, current format version, missing tables as
     * empty lists). */
    internal fun expectedFingerprint(json: String): String? {
        val parsed = (BackupValidator.parse(json) as? BackupValidator.Result.Ok)?.data
            ?: return null
        val normalized = parsed.copy(
            version = BackupManager.VERSION,
            categories = parsed.categories.orEmpty(),
            rules = parsed.rules.orEmpty(),
            expenses = parsed.expenses.orEmpty().map {
                it.copy(
                    type = it.type ?: ExpenseType.EXPENSE,
                    fxDate = it.fxDate ?: FxDates.fxDateOf(it.timestamp)
                )
            },
            trips = parsed.trips.orEmpty(),
            installments = parsed.installments.orEmpty(),
            fxRates = parsed.fxRates.orEmpty()
        )
        return AutoBackups.fingerprint(normalized)
    }

    private fun fingerprintOfJson(json: String?): String? {
        val data = (json?.let { BackupValidator.parse(it) }
            as? BackupValidator.Result.Ok)?.data ?: return null
        return AutoBackups.fingerprint(data)
    }

    private suspend fun currentFingerprint(db: SpentIADatabase): String? =
        when (val e = try { exporter(db) } catch (x: Exception) { null }) {
            is BackupManager.ExportResult.Success -> fingerprintOfJson(e.json)
            else -> null
        }

    /** Moves [pending] into the live slot; on move failure drops the
     * stale slot so it can never be offered as the undo for this
     * restore. */
    private fun promoteFile(context: Context, pending: File): Boolean {
        val slot = file(context)
        return try {
            mover(pending, slot)
            true
        } catch (e: Exception) {
            file(context).delete()
            false
        }
    }

    private fun dir(context: Context): File = File(context.filesDir, DIR_NAME)

    private fun file(context: Context): File = File(dir(context), FILE_NAME)

    private fun pendingFile(context: Context, tag: String): File =
        File(dir(context), "$PENDING_PREFIX$tag$PENDING_SUFFIX")

    private fun listPending(context: Context): List<File> =
        dir(context).listFiles()
            ?.filter { it.name.startsWith(PENDING_PREFIX) && it.name.endsWith(PENDING_SUFFIX) }
            .orEmpty()
}
