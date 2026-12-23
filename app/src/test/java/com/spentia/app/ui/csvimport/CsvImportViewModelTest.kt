package com.spentia.app.ui.csvimport

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.ui.csvimport.CsvImportViewModel.Stage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

/**
 * CSV-01 r2: import-flow error handling regressions. Every failure
 * mode must leave a recoverable stage, a released `busy` flag and an
 * honest message — never a stuck READING/IMPORTING screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CsvImportViewModelTest {

    private lateinit var db: SpentIADatabase
    private lateinit var vm: CsvImportViewModel
    private lateinit var context: Context

    private val header =
        "\"datetime\",\"date\",\"account_type\",\"category\",\"type\"," +
            "\"asset_class\",\"name\",\"symbol\",\"shares\",\"price\"," +
            "\"amount\",\"fee\",\"tax\",\"currency\",\"original_amount\"," +
            "\"original_currency\",\"fx_rate\",\"description\"," +
            "\"transaction_id\",\"counterparty_name\",\"counterparty_iban\"," +
            "\"payment_reference\",\"mcc_code\""

    private fun csvRow(
        txId: String,
        amount: String = "-12.340000",
        type: String = "CARD_TRANSACTION",
        date: String = "2026-01-10"
    ): String = listOf(
        "\"${date}T12:00:00Z\"", "\"$date\"", "\"DEFAULT\"", "\"CASH\"",
        "\"$type\"", "\"\"", "\"MERCADONA\"", "\"\"", "\"\"", "\"\"",
        "\"$amount\"", "\"\"", "\"\"", "\"EUR\"", "\"\"",
        "\"\"", "\"\"", "\"MERCADONA\"", "\"$txId\"",
        "\"\"", "\"\"", "\"\"", "\"\""
    ).joinToString(",")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(
            context, SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
        vm = CsvImportViewModel(
            db, context, SettingsRepository(context),
            FxRateRepository(db.fxRateDao())
        )
    }

    @After
    fun tearDown() = db.close()

    private fun writeCsv(vararg rows: String): Uri {
        val f = File.createTempFile("trcsv", ".csv")
        f.deleteOnExit()
        f.writeText(listOf(header, *rows).joinToString("\n"))
        return Uri.fromFile(f)
    }

    /** Pump the main looper and poll until stage leaves [stuck]. */
    private fun awaitPast(vararg stuck: Stage) {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val looper = Shadows.shadowOf(Looper.getMainLooper())
            looper.idle()
            looper.runToEndOfTasks()
            if (vm.stage !in stuck) return
            Thread.sleep(20)
        }
        fail("stage stuck at ${vm.stage}")
    }

    private fun pickValidCsv(vararg rows: String) {
        vm.onPicked(writeCsv(*rows))
        awaitPast(Stage.READING)
        assertEquals(Stage.REVIEW, vm.stage)
        assertTrue(vm.selectedCount > 0)
    }

    // ---------- picker launch ----------

    @Test
    fun `picker launch failure resets to IDLE and reports`() {
        // The SAF launch() call itself threw — onPicked() never
        // arrives, so the ViewModel must not stay in READING.
        vm.launchPicker()
        assertEquals(Stage.READING, vm.stage)
        assertTrue(vm.pickerOpen)
        vm.onPickerFailed()
        assertEquals(Stage.IDLE, vm.stage)
        assertFalse(vm.pickerOpen)
        assertNotNull(vm.message)
    }

    // ---------- read failures ----------

    @Test
    fun `unreadable SAF uri returns to IDLE with a message`() {
        vm.onPicked(Uri.parse("content://nonexistent.invalid.provider/doc/1"))
        awaitPast(Stage.READING)
        assertEquals(Stage.IDLE, vm.stage)
        assertNotNull(vm.message)
        assertFalse(vm.busy)
    }

    @Test
    fun `malformed content returns to IDLE with the parser reason`() {
        val f = File.createTempFile("bad", ".csv")
        f.deleteOnExit()
        f.writeText("\"unterminated")
        vm.onPicked(Uri.fromFile(f))
        awaitPast(Stage.READING)
        assertEquals(Stage.IDLE, vm.stage)
        assertNotNull(vm.message)
    }

    // ---------- commit failures ----------

    @Test
    fun `commit failure rolls back, releases busy and returns to REVIEW`() = runBlocking {
        pickValidCsv(csvRow("t1"), csvRow("t2"))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_import BEFORE INSERT ON expenses " +
                "BEGIN SELECT RAISE(ABORT, 'forced'); END"
        )
        vm.confirm()
        awaitPast(Stage.IMPORTING)
        assertEquals(Stage.REVIEW, vm.stage)
        assertFalse(vm.busy)
        assertNotNull(vm.message)
        // No partial import survived the rolled-back transaction.
        assertEquals(0, db.expenseDao().getAll().size)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_import")
    }

    @Test
    fun `post-commit failure reports the real state, not an import failure`() = runBlocking {
        pickValidCsv(csvRow("t1"))
        vm.postCommitFn = { throw IllegalStateException("budget boom") }
        vm.confirm()
        awaitPast(Stage.IMPORTING)
        assertEquals(Stage.DONE, vm.stage)
        assertFalse(vm.busy)
        assertEquals(1, vm.summary!!.imported)
        assertEquals(1, db.expenseDao().getAll().size)
        // Honest reporting: a warning exists and it is NOT phrased as
        // an import failure.
        assertNotNull(vm.message)
        assertFalse(vm.message!!.contains("falló"))
    }

    // ---------- cancellation ----------

    @Test
    fun `cancellation before commit cleans state and stays recoverable`() = runBlocking {
        pickValidCsv(csvRow("t1"))
        vm.commitFn = { throw CancellationException("cancelled") }
        vm.confirm()
        awaitPast(Stage.IMPORTING)
        assertEquals(Stage.REVIEW, vm.stage)
        assertFalse(vm.busy)
        assertNull(vm.summary)
        assertEquals(0, db.expenseDao().getAll().size)
    }

    @Test
    fun `cancellation after commit reports the committed batch`() = runBlocking {
        pickValidCsv(csvRow("t1"))
        vm.postCommitFn = { throw CancellationException("cancelled") }
        vm.confirm()
        awaitPast(Stage.IMPORTING)
        // The commit already persisted: the honest state is DONE with
        // the real imported count, not a failure and not REVIEW.
        assertEquals(Stage.DONE, vm.stage)
        assertFalse(vm.busy)
        assertEquals(1, vm.summary!!.imported)
        assertEquals(1, db.expenseDao().getAll().size)
    }
}
