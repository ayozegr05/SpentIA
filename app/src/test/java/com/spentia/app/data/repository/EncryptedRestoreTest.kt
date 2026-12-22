package com.spentia.app.data.repository

import androidx.room.Room
import com.spentia.app.core.InstallmentReminders
import com.spentia.app.core.RestoreRecovery
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.MerchantRuleEntity
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.money.FxDates
import com.spentia.app.data.repository.BackupManager.RestoreResult
import kotlinx.coroutines.CancellationException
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

/**
 * BAK-02c-ENC — encrypted backup through the real restore pipeline:
 * decrypt -> BackupValidator -> transactional restore -> BAK-02b
 * snapshot/undo. In-memory Room databases + Robolectric filesDir;
 * fully synthetic fixtures. The restore hook chain replicates the
 * exact one AjustesViewModel installs.
 */
@RunWith(RobolectricTestRunner::class)
class EncryptedRestoreTest {

    private val ctx get() = RuntimeEnvironment.getApplication()

    private lateinit var db: SpentIADatabase
    private lateinit var dbOther: SpentIADatabase
    private lateinit var recoveryDir: File

    private val pw = "frase de prueba 123".toCharArray()

    private val ts = 1_700_000_000_000L
    private val catA = CategoryEntity(1, "Comida", "restaurant", "#FF0000")
    private val ruleA = MerchantRuleEntity(1, "privcomercio", "Comercio", 1)
    private val tripA = TripEntity(1, "Viaje A", ts, ts + 1000)
    private val expA = ExpenseEntity(
        id = 10, amountCents = 1250, currency = "EUR", merchant = "Tienda A",
        categoryId = 1, sourcePackage = "test", rawText = "raw A",
        timestamp = ts, type = "EXPENSE", fxDate = FxDates.fxDateOf(ts)
    )
    private val catB = CategoryEntity(2, "Ocio", "game", "#00FF00")
    private val expB = ExpenseEntity(
        id = 20, amountCents = 730, currency = "EUR", merchant = "Tienda B",
        categoryId = 2, sourcePackage = "test", rawText = "raw B",
        timestamp = ts, type = "EXPENSE", fxDate = FxDates.fxDateOf(ts)
    )

    @Before
    fun setUp() {
        db = inMemory()
        dbOther = inMemory()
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
        db.close(); dbOther.close()
        recoveryDir.deleteRecursively()
        RestoreRecovery.exporter = { BackupManager.export(it) }
        RestoreRecovery.fileWriter = RestoreRecovery.defaultFileWriter
        RestoreRecovery.mover = RestoreRecovery.defaultMover
        RestoreRecovery.markerPresent = RestoreRecovery.defaultMarkerPresent
        RestoreRecovery.pendingReader = RestoreRecovery.defaultPendingReader
        RestoreRecovery.pendingLister = RestoreRecovery.defaultPendingLister
    }

    private fun inMemory() = Room.inMemoryDatabaseBuilder(ctx, SpentIADatabase::class.java)
        .allowMainThreadQueries().build()

    private suspend fun seedA(d: SpentIADatabase = db) {
        d.tripDao().insertAll(listOf(tripA))
        d.categoryDao().insertAll(listOf(catA))
        d.merchantRuleDao().insertAll(listOf(ruleA))
        d.expenseDao().insertAll(listOf(expA))
    }

    private suspend fun seedB(d: SpentIADatabase = db) {
        d.categoryDao().insertAll(listOf(catB))
        d.expenseDao().insertAll(listOf(expB))
    }

    private suspend fun snapshot(d: SpentIADatabase = db) = listOf(
        d.categoryDao().getAll().sortedBy { it.id },
        d.merchantRuleDao().getAll().sortedBy { it.id },
        d.expenseDao().getAll().sortedBy { it.id },
        d.tripDao().getAll().sortedBy { it.id },
        d.installmentDao().getAll().sortedBy { it.id }
    )

    private suspend fun exportJson(d: SpentIADatabase) =
        (BackupManager.export(d) as BackupManager.ExportResult.Success).json

    private fun encryptOk(json: String) =
        (BackupCrypto.encrypt(json, pw) as BackupCrypto.EncryptResult.Ok).envelope

    /** The exact hook chain AjustesViewModel.restoreBackup installs. */
    private suspend fun restoreWithCapture(json: String) =
        InstallmentReminders.withRestoreLock {
            if (RestoreRecovery.reconcileLocked(ctx, db) ==
                RestoreRecovery.ReconcileOutcome.Unresolved
            ) {
                return@withRestoreLock RestoreResult.Failed
            }
            try {
                val result = BackupManager.restore(db, json) {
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
                throw e
            } catch (e: Exception) {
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

    private fun decryptOk(envelope: String, password: CharArray): String {
        val r = BackupCrypto.decrypt(envelope, password)
        assertTrue("decrypt failed: $r", r is BackupCrypto.DecryptResult.Ok)
        return (r as BackupCrypto.DecryptResult.Ok).plaintext
    }

    // ---------- roundtrip ----------

    @Test
    fun `encrypted export decrypts and restores into an independent database`() =
        runBlocking {
            seedA()
            val envelope = encryptOk(exportJson(db))
            // "Other phone": a fresh, empty database knows nothing
            // but the file + passphrase.
            val plaintext = decryptOk(envelope, pw)
            assertEquals(
                RestoreResult.Success,
                BackupManager.restore(dbOther, plaintext)
            )
            assertEquals(snapshot(db), snapshot(dbOther))
        }

    @Test
    fun `encrypted restore captures slot and undo returns prior data`() =
        runBlocking {
            seedA()
            val envelope = encryptOk(exportJson(db))

            // Device now holds B; restoring the encrypted A file
            // goes through the full BAK-02b chain.
            db.expenseDao().deleteAll()
            db.categoryDao().deleteAll()
            db.tripDao().deleteAll()
            db.merchantRuleDao().deleteAll()
            seedB()
            val before = snapshot()

            val plaintext = decryptOk(envelope, pw)
            assertEquals(RestoreResult.Success, restoreWithCapture(plaintext))
            assertEquals(1, db.expenseDao().getAll().size)
            assertEquals("Tienda A", db.expenseDao().getAll().single().merchant)
            assertTrue(RestoreRecovery.status(ctx).available)

            assertEquals(RestoreResult.Success, undo())
            assertEquals(before, snapshot())
            assertTrue(!RestoreRecovery.status(ctx).available)
        }

    // ---------- failure paths: zero writes ----------

    @Test
    fun `wrong password leaves database and recovery slot untouched`() =
        runBlocking {
            seedA()
            val before = snapshot()
            val envelope = encryptOk(exportJson(db))

            val r = BackupCrypto.decrypt(envelope, "wrong pass 456".toCharArray())
            assertEquals(BackupCrypto.DecryptResult.AuthFailed, r)
            // The UI never reaches restore() — verify nothing moved.
            assertEquals(before, snapshot())
            assertTrue(!RestoreRecovery.status(ctx).available)
            assertEquals(0, recoveryDir.listFiles()?.size ?: 0)
        }

    @Test
    fun `tampered envelope never reaches the restore path`() = runBlocking {
        seedA()
        val before = snapshot()
        val env = com.google.gson.JsonParser.parseString(
            encryptOk(exportJson(db))
        ).asJsonObject
        val ct = java.util.Base64.getDecoder().decode(env["ciphertext"].asString)
        ct[0] = (ct[0] + 1).toByte()
        env.addProperty(
            "ciphertext", java.util.Base64.getEncoder().encodeToString(ct)
        )

        val r = BackupCrypto.decrypt(env.toString(), pw)
        assertEquals(BackupCrypto.DecryptResult.AuthFailed, r)
        assertEquals(before, snapshot())
        assertEquals(0, recoveryDir.listFiles()?.size ?: 0)
    }

    @Test
    fun `malformed envelope leaves database untouched`() = runBlocking {
        seedA()
        val before = snapshot()
        val r = BackupCrypto.decrypt(
            """{"format":"spentia-backup-encrypted","encVersion":2}""", pw
        )
        assertTrue(r is BackupCrypto.DecryptResult.Malformed)
        assertEquals(before, snapshot())
        assertEquals(0, recoveryDir.listFiles()?.size ?: 0)
    }

    @Test
    fun `oversized envelope is rejected without touching db or slot`() =
        runBlocking {
            seedA()
            val before = snapshot()
            val saved = BackupCrypto.maxCiphertextBytes
            BackupCrypto.maxCiphertextBytes = 128L
            try {
                // A file beyond the serialized bound dies at size
                // validation — before any KDF, restore or capture.
                // 9000 chars > maxEnvelopeChars (128*4/3 + 8192 = 8362).
                val r = BackupCrypto.decrypt("x".repeat(9000), pw)
                assertTrue(r is BackupCrypto.DecryptResult.Malformed)
            } finally {
                BackupCrypto.maxCiphertextBytes = saved
            }
            assertEquals(before, snapshot())
            assertEquals(0, recoveryDir.listFiles()?.size ?: 0)
        }

    @Test
    fun `historical plaintext backups still restore without a password`() =
        runBlocking {
            seedA()
            val plainJson = exportJson(db)
            assertEquals(BackupCrypto.Kind.PLAIN, BackupCrypto.detect(plainJson))
            seedB()
            assertEquals(RestoreResult.Success, BackupManager.restore(db, plainJson))
            assertEquals("Tienda A", db.expenseDao().getAll().single().merchant)
        }
}
