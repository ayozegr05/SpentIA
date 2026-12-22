package com.spentia.app.core

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.data.repository.BackupValidator
import kotlinx.coroutines.CancellationException
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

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
 * Crash-safe staging — durable commit evidence: the staged file is
 * named `pre_restore.<opId>.pending` and [capture] inserts `opId`
 * into the support table `spentia_restore_ops` inside the SAME
 * destructive transaction that replaces the data. Marker presence is
 * therefore exact commit evidence, independent of later writes:
 * - Marker present -> the restore committed -> the pending may be
 *   promoted to the live slot, even after a process died between
 *   commit and promotion ([reconcile]).
 * - Marker absent -> the transaction rolled back -> the pending is
 *   discarded and the previous (still correct) slot is kept.
 * - The marker cannot be invalidated by ordinary post-commit writes
 *   (startup jobs, user edits): it is a separate row that outlives
 *   them. It is also invisible to exports — `spentia_restore_ops` is
 *   not a Room entity, so backups never contain it and restores never
 *   wipe it.
 * - An undecidable state (failed marker read, corrupt DB access) is
 *   transient: NOTHING is deleted — the pending and the slot survive
 *   for the next reconcile.
 *
 * Concurrency: every recovery-file mutation runs under
 * [InstallmentReminders.withRestoreLock]. Callers that already hold
 * the lock (undo, the restore path before staging) use
 * [reconcileLocked]; [reconcile] acquires it — the mutex is not
 * reentrant, so the two entry points never nest.
 *
 * Safety properties:
 * - Exactly one recovery slot. Promotion is an explicit post-success
 *   step verified against the marker — never driven by pending-file
 *   existence alone.
 * - The undo action never writes the slot: it is consumed only AFTER
 *   a successful undo restore, so failures and cancellations keep
 *   recovery available.
 * - Isolation: the slot lives outside `auto_backups/`, so BAK-02a
 *   retention can never prune it; `backup_rules.xml` /
 *   `data_extraction_rules.xml` exclude `recovery/` from cloud backup
 *   (device-to-device transfer allowed, like the automatic backups).
 * - Nothing is restored automatically: [reconcile] only moves or
 *   deletes files; the slot is only read through the explicit,
 *   confirmed "Deshacer restauración" action.
 * - No financial content is ever logged — the snapshot is opaque JSON
 *   handled like the manual export.
 */
object RestoreRecovery {

    const val DIR_NAME = "recovery"
    private const val FILE_NAME = "pre_restore.json"
    private const val PENDING_PREFIX = "pre_restore."
    private const val PENDING_SUFFIX = ".pending"
    private const val OPS_TABLE = "spentia_restore_ops"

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

    /** Injectable commit-evidence check — tests simulate transient
     * read failures. True means the op's marker row exists, i.e. the
     * transaction that staged it COMMITTED. */
    internal var markerPresent: (SpentIADatabase, String) -> Boolean = { db, opId ->
        db.openHelper.writableDatabase.compileStatement(
            "SELECT COUNT(*) FROM $OPS_TABLE WHERE op_id = ?"
        ).use { it.bindString(1, opId); it.simpleQueryForLong() > 0 }
    }
    internal val defaultMarkerPresent: (SpentIADatabase, String) -> Boolean =
        markerPresent

    /** Injectable pending-file read — tests simulate I/O failures.
     * A read exception is NEVER treated as invalid content: callers
     * must catch it separately and keep the pending unresolved. */
    internal var pendingReader: (File) -> String = { it.readText() }
    internal val defaultPendingReader: (File) -> String = pendingReader

    /** Injectable staging list — tests simulate directory-listing
     * failures. Null means the listing FAILED (I/O or security), not
     * that staging is empty: callers must not confuse the two — an
     * invisible pending is an unresolved one. A missing recovery dir
     * yields an empty list (nothing was ever staged). */
    internal var pendingLister: (File) -> List<File>? = { d ->
        if (!d.isDirectory) {
            emptyList()
        } else {
            d.listFiles()?.filter {
                it.name.startsWith(PENDING_PREFIX) &&
                    it.name.endsWith(PENDING_SUFFIX)
            }
        }
    }
    internal val defaultPendingLister: (File) -> List<File>? = pendingLister

    /** Outcome of a reconciliation pass. [Unresolved] means at least
     * one staged snapshot could not be proven (transient marker/DB
     * failure) or could not be promoted — callers MUST NOT proceed
     * with an undo or a new destructive restore while unresolved
     * staging exists: the live slot may be the stale undo. */
    enum class ReconcileOutcome { Clean, Unresolved }

    /** Snapshot of what the Settings screen shows. */
    data class Status(val available: Boolean, val createdMs: Long)

    /**
     * Availability requires a slot that actually parses under the
     * restore contract — file existence alone is not proof — AND no
     * staged snapshot left undecided: while a pending file exists (or
     * the staging directory cannot even be listed) the live slot may
     * be an older state than the restore it claims to undo, so it
     * must never surface as usable.
     */
    fun status(context: Context): Status {
        val pendings = pendingLister(dir(context))
            ?: return Status(available = false, createdMs = 0L)
        val f = file(context)
        val usable = f.isFile && pendings.isEmpty() &&
            runCatching { f.readText() }.getOrNull()
                ?.let { BackupValidator.parse(it) is BackupValidator.Result.Ok } == true
        return Status(available = usable, createdMs = if (usable) f.lastModified() else 0L)
    }

    /**
     * Exports the current database and stages it as
     * `pre_restore.<opId>.pending` (atomic write). `opId` is inserted
     * into `spentia_restore_ops` — which MUST run inside the restore's
     * destructive transaction so the marker commits or rolls back
     * together with the data replacement. Returns false on an
     * incompatible export or any storage/DB failure — callers must
     * then ABORT the restore. Cancellation is never swallowed: it
     * propagates like any worker cancellation.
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
        val opId = UUID.randomUUID().toString()
        return try {
            val acc = db.openHelper.writableDatabase
            ensureOpsTable(acc)
            acc.execSQL("INSERT INTO $OPS_TABLE(op_id) VALUES(?)", arrayOf(opId))
            dir(context).mkdirs()
            listPending(context).forEach { it.delete() }
            fileWriter(pendingFile(context, opId), export.json)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Promotes the staged snapshot to the live slot (atomic replace).
     * Call ONLY after the restore transaction reports success — and
     * even then the pending is promoted only when its marker proves
     * the commit; existence alone is never enough. On move failure the
     * stale slot is dropped (never offered as the undo for a restore
     * it does not belong to) and the pending is kept so [reconcile]
     * can retry. A pending whose marker is absent (rolled-back
     * restore) is discarded. Returns false when a committed pending
     * could not be promoted yet.
     */
    suspend fun promote(context: Context, db: SpentIADatabase): Boolean {
        val pendings = pendingLister(dir(context)) ?: return false
        if (pendings.isEmpty()) return true
        val acc = db.openHelper.writableDatabase
        var ok = true
        for (p in pendings) {
            if (!resolveStaged(context, db, acc, p)) ok = false
        }
        return ok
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
     * Startup reconciliation under [InstallmentReminders.withRestoreLock]:
     * resolves staged snapshots left by a process that died between
     * the restore commit and promotion. NEVER restores data — it only
     * moves or deletes files. Transient failures (DB unreadable,
     * marker query failing) abort the pass preserving EVERYTHING and
     * report [ReconcileOutcome.Unresolved]; cancellation propagates.
     */
    suspend fun reconcile(context: Context, db: SpentIADatabase): ReconcileOutcome =
        InstallmentReminders.withRestoreLock { reconcileLocked(context, db) }

    /**
     * [reconcile] without the lock — callers MUST already hold
     * [InstallmentReminders.withRestoreLock] (the mutex is not
     * reentrant). Per pending:
     * - marker present -> restore committed -> validate the snapshot
     *   and promote it (a corrupt staged file drops pending AND slot:
     *   no undo may be offered for a restore it cannot prove).
     * - marker absent -> restore rolled back -> discard pending, keep
     *   the previous still-valid slot.
     * - marker check fails -> transient: stop the pass, keep pending
     *   and slot untouched, report [ReconcileOutcome.Unresolved].
     * - promotion move fails -> the pending stays for retry and the
     *   pass reports [ReconcileOutcome.Unresolved] — a new restore
     *   must not run capture() over it.
     * Orphan markers (committed op whose pending is gone) are pruned
     * best-effort so the table stays bounded.
     */
    suspend fun reconcileLocked(context: Context, db: SpentIADatabase): ReconcileOutcome {
        val pendings = pendingLister(dir(context))
            // Listing failure == invisible pendings == undecidable:
            // resolve nothing, delete nothing.
            ?: return ReconcileOutcome.Unresolved
        if (pendings.isEmpty()) return ReconcileOutcome.Clean
        val acc = db.openHelper.writableDatabase
        var unresolved = false
        // A rolled-back first restore can leave pendings while the
        // table itself was rolled away — create it idempotently so the
        // marker query is always decidable.
        try {
            ensureOpsTable(acc)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ReconcileOutcome.Unresolved // keep pending and slot
        }
        val pendingIds = pendings.mapNotNull(::tagOf).toSet()
        for (p in pendings) {
            if (!resolveStaged(context, db, acc, p)) unresolved = true
        }
        // Orphan markers: committed ops whose pending is gone.
        try {
            val c = acc.query("SELECT op_id FROM $OPS_TABLE")
            val ids = mutableListOf<String>()
            c.use { while (it.moveToNext()) ids.add(it.getString(0)) }
            ids.filter { it !in pendingIds }.forEach { deleteMarker(acc, it) }
        } catch (e: Exception) {
            // best-effort housekeeping only
        }
        return if (unresolved) ReconcileOutcome.Unresolved else ReconcileOutcome.Clean
    }

    /**
     * Undo: reconciles any leftover staging (a crash between commit
     * and promotion is resolved here too), then restores the slot
     * through the same validated path — the file is re-validated, then
     * all tables are replaced in one transaction under the usual
     * generation invalidation. The slot is deliberately NOT
     * recaptured: the state being undone must never overwrite the
     * recovery snapshot. The slot is consumed only after the restore
     * reports success; any failure (invalid file, rolled-back
     * transaction) or cancellation keeps it available.
     *
     * If reconciliation is [ReconcileOutcome.Unresolved] the undo is
     * BLOCKED and returns Failed without touching the database: a
     * newer committed snapshot may still be pending, which would make
     * the live slot the stale undo.
     *
     * Callers MUST hold [InstallmentReminders.withRestoreLock] — the
     * generation bump requires it, exactly like a regular restore.
     */
    suspend fun undo(context: Context, db: SpentIADatabase): BackupManager.RestoreResult {
        if (reconcileLocked(context, db) == ReconcileOutcome.Unresolved) {
            return BackupManager.RestoreResult.Failed
        }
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

    private fun ensureOpsTable(acc: SupportSQLiteDatabase) =
        acc.execSQL(
            "CREATE TABLE IF NOT EXISTS $OPS_TABLE(op_id TEXT PRIMARY KEY)"
        )

    private fun deleteMarker(db: SpentIADatabase, opId: String) =
        deleteMarker(db.openHelper.writableDatabase, opId)

    private fun deleteMarker(acc: SupportSQLiteDatabase, opId: String) {
        try {
            acc.execSQL("DELETE FROM $OPS_TABLE WHERE op_id = ?", arrayOf(opId))
        } catch (e: Exception) {
            // orphan markers are pruned by the next reconcile pass
        }
    }

    /** Resolves one staged pending against its durable marker.
     * Returns false when the pending must stay UNRESOLVED — everything
     * is preserved for a later pass:
     * - marker read fails -> transient: do not infer rollback from a
     *   failed read, keep pending + slot + markers.
     * - pending read fails -> an IOException is NOT invalid content:
     *   keep pending + slot + markers.
     * - promotion move fails -> the pending survives for retry.
     * Returns true only when the pending was decisively handled:
     * promoted (marker present + content valid), discarded (marker
     * absent -> rollback), or dropped together with the stale slot
     * (marker present + successfully-read-but-invalid content — an
     * unverifiable undo is never offered). */
    private fun resolveStaged(
        context: Context,
        db: SpentIADatabase,
        acc: SupportSQLiteDatabase,
        pending: File
    ): Boolean {
        val opId = tagOf(pending)
        if (opId == null) {
            pending.delete()
            return true
        }
        val committed = try {
            markerPresent(db, opId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false // transient — keep pending and slot untouched
        }
        if (!committed) {
            // Rolled back: the previous slot is still the correct undo.
            pending.delete()
            return true
        }
        val content = try {
            pendingReader(pending)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false // unreadable != invalid — preserve for retry
        }
        if (BackupValidator.parse(content) !is BackupValidator.Result.Ok) {
            // Committed restore but genuinely unusable snapshot: drop
            // both — a stale slot must not masquerade as this undo.
            pending.delete()
            file(context).delete()
            deleteMarker(acc, opId)
            return true
        }
        if (promoteFile(context, pending)) {
            deleteMarker(acc, opId)
            return true
        }
        return false // move failed — pending survives for reconcile
    }

    /** Moves [pending] into the live slot; on move failure drops the
     * stale slot so it can never be offered as the undo for this
     * restore. Cancellation is NOT a move failure: it propagates
     * without touching either file — the committed pending and the
     * live slot both survive for a later reconciliation. */
    private fun promoteFile(context: Context, pending: File): Boolean {
        val slot = file(context)
        return try {
            mover(pending, slot)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            slot.delete()
            false
        }
    }

    private fun tagOf(pending: File): String? =
        pending.name
            .takeIf { it.startsWith(PENDING_PREFIX) && it.endsWith(PENDING_SUFFIX) }
            ?.removePrefix(PENDING_PREFIX)?.removeSuffix(PENDING_SUFFIX)
            ?.takeIf { it.isNotBlank() }

    private fun dir(context: Context): File = File(context.filesDir, DIR_NAME)

    private fun file(context: Context): File = File(dir(context), FILE_NAME)

    private fun pendingFile(context: Context, tag: String): File =
        File(dir(context), "$PENDING_PREFIX$tag$PENDING_SUFFIX")

    /** Best-effort staging list for deletion-only paths (capture's
     * cleanup, discardPending): a failed listing just skips cleanup —
     * real pendings stay put and reconciliation resolves them. */
    private fun listPending(context: Context): List<File> =
        pendingLister(dir(context)).orEmpty()
}
