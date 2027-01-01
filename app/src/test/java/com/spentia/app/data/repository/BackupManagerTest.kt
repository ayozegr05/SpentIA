package com.spentia.app.data.repository

import androidx.room.Room
import org.robolectric.RuntimeEnvironment
import com.google.gson.JsonParser
import com.spentia.app.core.InstallmentPlans
import com.spentia.app.core.InstallmentReminders
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.MerchantRuleEntity
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.repository.BackupManager.RestoreResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Backup integrity regression suite (BAK-01). Uses a real Room database
 * (in-memory; file-backed for the close/reopen test) and fully synthetic
 * fixtures — no user data is involved anywhere.
 *
 * Coherent fixture model: expense 10 is the anchor of installment plan
 * 10 (installmentPlanId = its own id); installment 20 is PAID and linked
 * to expense 11; installment 21 is PENDING.
 */
@RunWith(RobolectricTestRunner::class)
class BackupManagerTest {

    private lateinit var db: SpentIADatabase

    private val cat1 = CategoryEntity(1, "Comida", "restaurant", "#FF0000")
    private val cat2 = CategoryEntity(2, "Ocio", "game", "#00FF00", budgetCents = 50000)
    private val rule1 = MerchantRuleEntity(1, "mercadona", "Mercadona", 1)
    private val trip1 = TripEntity(1, "Viaje", 1000L, 2000L)
    private val expPlan = ExpenseEntity(
        id = 10, amountCents = 1500, currency = "EUR", merchant = "Tienda",
        categoryId = 1, sourcePackage = "com.bank", rawText = "txt",
        timestamp = 1_700_000_000_000L, type = "EXPENSE", payMethod = "PayPal",
        installmentPlanId = 10, installmentNo = 1, installmentTotal = 3
    )
    private val expPaid = ExpenseEntity(
        id = 11, amountCents = 1500, currency = "EUR", merchant = "Tienda",
        categoryId = 1, sourcePackage = "com.bank", rawText = "txt2",
        timestamp = 1_700_100_000_000L, type = "EXPENSE", payMethod = "PayPal",
        installmentPlanId = 10, installmentNo = 2, installmentTotal = 3, tripId = 1
    )
    private val expFree = ExpenseEntity(
        id = 12, amountCents = 240, currency = "EUR", merchant = "Café",
        categoryId = null, sourcePackage = "com.bank", rawText = null,
        timestamp = 1_700_200_000_000L
    )
    private val instPaid = InstallmentEntity(
        id = 20, planId = 10, number = 2, total = 3, amountCents = 1500,
        currency = "EUR", merchant = "Tienda", categoryId = 1,
        dueDate = 1_700_100_000_000L, status = "PAID", expenseId = 11
    )
    private val instPending = InstallmentEntity(
        id = 21, planId = 10, number = 3, total = 3, amountCents = 1500,
        currency = "EUR", merchant = "Tienda", categoryId = 1,
        dueDate = 1_700_200_000_000L, status = "PENDING", remindAfter = 123L
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun seed() {
        db.tripDao().insertAll(listOf(trip1))
        db.categoryDao().insertAll(listOf(cat1, cat2))
        db.merchantRuleDao().insertAll(listOf(rule1))
        db.expenseDao().insertAll(listOf(expPlan, expPaid, expFree))
        db.installmentDao().insertAll(listOf(instPaid, instPending))
    }

    // getAll() has no ORDER BY: compare id-sorted contents.
    private suspend fun snapshot() = listOf(
        db.categoryDao().getAll().sortedBy { it.id },
        db.merchantRuleDao().getAll().sortedBy { it.id },
        db.expenseDao().getAll().sortedBy { it.id },
        db.tripDao().getAll().sortedBy { it.id },
        db.installmentDao().getAll().sortedBy { it.id }
    )

    private suspend fun exportJson(d: SpentIADatabase = db) =
        (BackupManager.export(d) as BackupManager.ExportResult.Success).json

    // ---------- round-trip ----------

    /** Fixtures sin fxDate: al restaurar se congela la fecha FX derivada
     *  del timestamp en la zona del dispositivo (v4). */
    private fun ExpenseEntity.withFrozenFx() =
        copy(fxDate = com.spentia.app.data.money.FxDates.fxDateOf(timestamp))

    private fun seededExpenses() =
        listOf(expPlan, expPaid, expFree).map { it.withFrozenFx() }

    @Test
    fun `v5 round-trip preserves all six tables byte-for-byte`() = runBlocking {
        seed()
        val json = exportJson()
        val result = BackupManager.restore(db, json)
        assertEquals(RestoreResult.Success, result)
        assertEquals(
            listOf(listOf(cat1, cat2), listOf(rule1), seededExpenses(),
                listOf(trip1), listOf(instPaid, instPending)),
            snapshot()
        )
    }

    @Test
    fun `CSV-01 provenance and original-amount fields round-trip`() = runBlocking {
        seed()
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 259, currency = "EUR", merchant = "APPSMKT* X",
                categoryId = 1, sourcePackage = "traderepublic-csv",
                rawText = "desc", timestamp = 1_700_300_000_000L,
                type = "EXPENSE", seenSources = "traderepublic-csv",
                fxDate = "2023-11-20",
                originalAmountCents = -299, originalCurrency = "USD",
                externalId = "tx-abc"
            )
        )
        val json = exportJson()
        assertEquals(8, JsonParser.parseString(json).asJsonObject.get("version").asInt)
        assertTrue(json.contains("\"externalId\":\"tx-abc\""))
        assertEquals(RestoreResult.Success, BackupManager.restore(db, json))
        db.expenseDao().getAll().first { it.externalId == "tx-abc" }.let {
            assertEquals(-299L, it.originalAmountCents)
            assertEquals("USD", it.originalCurrency)
        }
    }

    @Test
    fun `export contains all arrays and format version 8`() = runBlocking {
        seed()
        val obj = JsonParser.parseString(exportJson()).asJsonObject
        assertEquals(8, obj.get("version").asInt)
        listOf(
            "categories", "rules", "expenses", "trips", "installments", "fxRates",
            "reconLinks", "reconVetoes",
            "dedupLinks", "dedupVetoes", "merchantAliases",
            "mailIdentities", "mailPlanProposals"
        ).forEach {
            assertTrue(obj.get(it).isJsonArray)
        }
    }

    @Test
    fun `double restore is idempotent`() = runBlocking {
        seed()
        val json = exportJson()
        BackupManager.restore(db, json)
        BackupManager.restore(db, json)
        assertEquals(
            listOf(listOf(cat1, cat2), listOf(rule1), seededExpenses(),
                listOf(trip1), listOf(instPaid, instPending)),
            snapshot()
        )
    }

    @Test
    fun `legitimate empty v2 backup wipes to empty, bare object is rejected`() = runBlocking {
        seed()
        val before = snapshot()
        // Legitimate empty backup: all keys present, all arrays empty.
        val empty = """{"version":2,"categories":[],"rules":[],"expenses":[],"trips":[],"installments":[]}"""
        assertEquals(RestoreResult.Success, BackupManager.restore(db, empty))
        assertEquals(listOf<List<Any>>(listOf(), listOf(), listOf(), listOf(), listOf()), snapshot())
        // Incomplete file: missing every array — must be rejected, not wipe.
        seed()
        val r = BackupManager.restore(db, """{"version":2}""")
        assertTrue(r is RestoreResult.Invalid)
        assertEquals(before, snapshot())
    }

    // ---------- v1 compatibility ----------

    private val v1ThreeTable = """{
        "version":1,"exportedAt":1700000000000,
        "categories":[{"id":1,"name":"Comida","icon":"restaurant","colorHex":"#FF0000"}],
        "rules":[{"id":1,"keyword":"mercadona","merchantName":"Mercadona","categoryId":1}],
        "expenses":[{"id":10,"amountCents":1500,"currency":"EUR","merchant":"Tienda",
            "categoryId":1,"sourcePackage":"com.bank","rawText":"txt","timestamp":1700000000000}]
    }"""

    private val v1FourTable = """{
        "version":1,"exportedAt":1700000000000,
        "categories":[{"id":1,"name":"Comida","icon":"restaurant","colorHex":"#FF0000"}],
        "rules":[{"id":1,"keyword":"mercadona","merchantName":"Mercadona","categoryId":1,"enabled":true}],
        "expenses":[{"id":10,"amountCents":1500,"currency":"EUR","merchant":"Tienda",
            "categoryId":1,"sourcePackage":"com.bank","rawText":"txt","timestamp":1700000000000,
            "type":"EXPENSE","installmentPlanId":10,"installmentNo":1,"installmentTotal":3}],
        "trips":[{"id":1,"name":"Viaje","startDate":1000,"endDate":2000}]
    }"""

    @Test
    fun `v1 three-table file requires confirmation then restores`() = runBlocking {
        seed()
        val before = snapshot()
        assertEquals(
            RestoreResult.LegacyConfirmationRequired,
            BackupManager.restore(db, v1ThreeTable)
        )
        // Nothing written until confirmed.
        assertEquals(before, snapshot())

        assertEquals(
            RestoreResult.Success,
            BackupManager.restore(db, v1ThreeTable, confirmLegacy = true)
        )
        assertEquals(listOf(cat1), db.categoryDao().getAll())
        assertEquals(listOf(rule1), db.merchantRuleDao().getAll())
        val exps = db.expenseDao().getAll()
        assertEquals(listOf(10L), exps.map { it.id })
        assertEquals(1500L, exps[0].amountCents)
        assertTrue(db.tripDao().getAll().isEmpty())
        // v1 never exported installments: schedule starts empty.
        assertTrue(db.installmentDao().getAll().isEmpty())
    }

    @Test
    fun `v1 four-table file keeps meaningful installment metadata`() = runBlocking {
        seed()
        assertEquals(
            RestoreResult.Success,
            BackupManager.restore(db, v1FourTable, confirmLegacy = true)
        )
        val e = db.expenseDao().getAll().single()
        // The plan marker the old format DID preserve is kept as-is.
        assertEquals(10L, e.installmentPlanId)
        assertEquals(1, e.installmentNo)
        assertEquals(3, e.installmentTotal)
        assertEquals(listOf(trip1), db.tripDao().getAll())
        // ...but the schedule itself was never in the file.
        assertTrue(db.installmentDao().getAll().isEmpty())
    }

    @Test
    fun `v1 restore clears unrelated local installment rows`() = runBlocking {
        seed()
        assertEquals(2, db.installmentDao().getAll().size)
        BackupManager.restore(db, v1ThreeTable, confirmLegacy = true)
        assertTrue(db.installmentDao().getAll().isEmpty())
    }

    @Test
    fun `historical missing fields get explicit migration defaults`() = runBlocking {
        // rule has no "enabled" key: Gson would default it to false;
        // the format contract restores the real default (true).
        // expense lacks every field added after v1 shipped.
        BackupManager.restore(db, v1ThreeTable, confirmLegacy = true)
        assertTrue(db.merchantRuleDao().getAll().single().enabled)
        val e = db.expenseDao().getAll().single()
        assertEquals("EXPENSE", e.type)
        assertEquals(null, e.payMethod)
        assertEquals(null, e.installmentPlanId)
        assertEquals(false, e.tripManual)
    }

    // ---------- rejection: shape ----------

    private suspend fun assertRejectedUnchanged(json: String) {
        val before = snapshot()
        val r = BackupManager.restore(db, json)
        assertTrue("expected rejection, got $r", r is RestoreResult.Invalid)
        assertEquals(before, snapshot())
    }

    @Test
    fun `malformed and truncated JSON rejected without touching data`() = runBlocking {
        seed()
        assertRejectedUnchanged("")
        assertRejectedUnchanged("[]")
        assertRejectedUnchanged("42")
        assertRejectedUnchanged("""{"version":2,"expenses":[{"id":1,"amou""")
        assertRejectedUnchanged("""{"version":2,"categories":[],"rules":[],"expenses":[""")
    }

    @Test
    fun `missing null and wrongly-typed arrays rejected`() = runBlocking {
        seed()
        assertRejectedUnchanged("""{"version":2,"categories":[],"rules":[],"expenses":[],"trips":[]}""") // no installments
        assertRejectedUnchanged("""{"version":2,"categories":null,"rules":[],"expenses":[],"trips":[],"installments":[]}""")
        assertRejectedUnchanged("""{"version":2,"categories":"x","rules":[],"expenses":[],"trips":[],"installments":[]}""")
        assertRejectedUnchanged("""{"version":2,"categories":[{}],"rules":[],"expenses":[],"trips":[],"installments":[]}""")
        assertRejectedUnchanged("""{"version":2,"categories":[1],"rules":[],"expenses":[],"trips":[],"installments":[]}""")
    }

    @Test
    fun `unsupported and malformed versions rejected`() = runBlocking {
        seed()
        val before = snapshot()
        listOf(
            """{"version":9}""" to 9, """{"version":0}""" to 0, """{"version":99}""" to 99
        ).forEach { (json, v) ->
            val r = BackupManager.restore(db, json)
            assertTrue(r is RestoreResult.UnsupportedVersion && r.version == v)
        }
        assertTrue(BackupManager.restore(db, """{"version":"2"}""") is RestoreResult.Invalid)
        assertTrue(BackupManager.restore(db, """{"categories":[]}""") is RestoreResult.Invalid)
        // v5/v6/v7 are in-range but a bare object still fails validation.
        assertTrue(BackupManager.restore(db, """{"version":5}""") is RestoreResult.Invalid)
        assertTrue(BackupManager.restore(db, """{"version":6}""") is RestoreResult.Invalid)
        assertTrue(BackupManager.restore(db, """{"version":7}""") is RestoreResult.Invalid)
        assertTrue(BackupManager.restore(db, """{"version":8}""") is RestoreResult.Invalid)
        assertEquals(before, snapshot())
    }

    // ---------- v5 versioning contract ----------

    @Test
    fun `v6-era version policy refuses v7 instead of dropping fields`() {
        // Contract test for DEDUP-04a backward compatibility: the old
        // builds' acceptance range was MIN_VERSION..6 — a v7 file is
        // REJECTED outright, never restored with dedup links, pair
        // vetoes and merchant aliases silently dropped (undoing a
        // union or honouring a keep-separate decision would be lost).
        assertEquals(8, BackupManager.VERSION)
        assertTrue(7 !in BackupManager.MIN_VERSION..6)
        assertTrue(7 in BackupManager.MIN_VERSION..BackupManager.VERSION)
    }

    @Test
    fun `restoring a v4 file keeps historical behaviour`() = runBlocking {
        seed()
        // A v4 file legitimately lacks the CSV-01 fields: they
        // restore as null and fxDate-less rows keep the documented
        // freeze-on-restore behaviour.
        val v4 = """{
            "version":4,"exportedAt":1700000000000,
            "categories":[{"id":1,"name":"Comida","icon":"i","colorHex":"#FF0000"}],
            "rules":[],
            "expenses":[{"id":10,"amountCents":1500,"currency":"EUR",
                "merchant":"Tienda","categoryId":1,
                "sourcePackage":"com.bank","rawText":"txt",
                "timestamp":1700000000000,"type":"EXPENSE"}],
            "trips":[],"installments":[],"fxRates":[]
        }"""
        assertEquals(RestoreResult.Success, BackupManager.restore(db, v4))
        val e = db.expenseDao().getAll().single()
        assertNull(e.externalId)
        assertNull(e.originalAmountCents)
        assertNull(e.originalCurrency)
        assertEquals(
            com.spentia.app.data.money.FxDates.fxDateOf(1700000000000L),
            e.fxDate
        )
    }

    // ---------- rejection: ids and values ----------

    private fun v2With(expensesJson: String, installmentsJson: String = "") = """{
        "version":2,"categories":[{"id":1,"name":"C","icon":"i","colorHex":"#FFF"}],
        "rules":[],"expenses":[$expensesJson],"trips":[],"installments":[$installmentsJson]
    }"""

    private fun baseExpense(id: Int, extra: String = "") =
        """{"id":$id,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1$extra}"""

    @Test
    fun `invalid and duplicate ids rejected`() = runBlocking {
        seed()
        assertRejectedUnchanged(v2With("""{"id":0,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1}"""))
        assertRejectedUnchanged(v2With("""{"id":-5,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1}"""))
        assertRejectedUnchanged(v2With("${baseExpense(1)},${baseExpense(1)}"))
        assertRejectedUnchanged(v2With(baseExpense(1), """{"id":20,"planId":1,"number":1,"total":3,"amountCents":100,"currency":"EUR","dueDate":1,"status":"PENDING"},{"id":21,"planId":1,"number":1,"total":3,"amountCents":100,"currency":"EUR","dueDate":2,"status":"PENDING"}"""))
    }

    @Test
    fun `wrong and null required field types rejected`() = runBlocking {
        seed()
        assertRejectedUnchanged(v2With("""{"id":1,"amountCents":"100","currency":"EUR","sourcePackage":"p","timestamp":1}"""))
        assertRejectedUnchanged(v2With("""{"id":1,"amountCents":100,"currency":null,"sourcePackage":"p","timestamp":1}"""))
        assertRejectedUnchanged(v2With("""{"id":1,"amountCents":100,"currency":"EUR","timestamp":1}""")) // no sourcePackage
        assertRejectedUnchanged(v2With("""{"id":1,"amountCents":100,"currency":"EUR","sourcePackage":"p"}""")) // no timestamp
        assertRejectedUnchanged("""{"version":2,"categories":[{}],"rules":[],"expenses":[],"trips":[],"installments":[]}""")
    }

    // ---------- rejection: references ----------

    private fun instJson(id: Int, plan: Int, no: Int, status: String = "PENDING", extra: String = "", total: Int = 3) =
        """{"id":$id,"planId":$plan,"number":$no,"total":$total,"amountCents":100,"currency":"EUR","dueDate":1,"status":"$status"$extra}"""

    @Test
    fun `dangling hard references rejected`() = runBlocking {
        seed()
        assertRejectedUnchanged("""{"version":2,"categories":[],"rules":[{"id":1,"keyword":"k","merchantName":"m","categoryId":99}],"expenses":[],"trips":[],"installments":[]}""")
        assertRejectedUnchanged(v2With(baseExpense(1, ""","categoryId":99""")))
        assertRejectedUnchanged(v2With(baseExpense(1, ""","tripId":99""")))
        // PENDING installment whose plan anchor is absent: the startup
        // deduper would delete it — rejecting instead of promising loss.
        assertRejectedUnchanged(v2With(baseExpense(1), """${instJson(20, 999, 2)}"""))
        // Linked paid expense with incoherent plan fields.
        assertRejectedUnchanged(
            v2With(
                """{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":10,"installmentNo":1,"installmentTotal":3},
                   {"id":11,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":10,"installmentNo":9,"installmentTotal":3}""",
                """${instJson(20, 10, 2, "PAID", ""","expenseId":11""")}"""
            )
        )
    }

    @Test
    fun `legitimate runtime orphan paths are tolerated`() = runBlocking {
        // PAID installment with deleted anchor expense (runtime leaves it).
        assertEquals(
            RestoreResult.Success,
            BackupManager.restore(
                db, v2With(baseExpense(1), """${instJson(20, 999, 2, "PAID")}""")
            )
        )
        // PAID installment with dangling linked-expense + category refs
        // (runtime clears neither on deletion).
        assertEquals(
            RestoreResult.Success,
            BackupManager.restore(
                db,
                v2With(
                    """{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":10,"installmentNo":1,"installmentTotal":3}""",
                    """${instJson(20, 10, 2, "PAID", ""","expenseId":555,"categoryId":777""")}"""
                )
            )
        )
        // Expense whose planId dangles (anchor deleted at runtime).
        assertEquals(
            RestoreResult.Success,
            BackupManager.restore(
                db,
                v2With("""{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":999,"installmentNo":1,"installmentTotal":3}""")
            )
        )
    }

    @Test
    fun `invalid installment metadata rejected`() = runBlocking {
        seed()
        val anchor = """{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":10,"installmentNo":1,"installmentTotal":3}"""
        assertRejectedUnchanged(v2With(anchor, """${instJson(20, 10, 2, "FOO")}"""))
        assertRejectedUnchanged(v2With(anchor, """${instJson(20, 10, 9)}"""))
        assertRejectedUnchanged(v2With(anchor, """${instJson(20, 10, 0)}"""))
        // expense claims a plan but misses its own metadata
        assertRejectedUnchanged(v2With("""{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":10}"""))
        assertRejectedUnchanged(v2With("""{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":10,"installmentNo":9,"installmentTotal":3}"""))
        // unknown expense type (REFUND/REIMBURSEMENT exist only since v4)
        assertRejectedUnchanged(v2With(baseExpense(1, ""","type":"REFUND"""")))
        assertRejectedUnchanged(v2With(baseExpense(1, ""","type":"REIMBURSEMENT"""")))
        assertRejectedUnchanged(v2With(baseExpense(1, ""","type":"FOO"""")))
    }

    // ---------- atomicity / rollback ----------

    @Test
    fun `failure after destructive writes rolls back everything`() = runBlocking {
        seed()
        val before = snapshot()
        // Deterministic mid-restore failure: a trigger raises on the
        // first INSERT into installments — after expenses were already
        // deleted and reinserted inside the same transaction.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_restore BEFORE INSERT ON installments " +
                "BEGIN SELECT RAISE(ABORT, 'forced'); END"
        )
        val json = exportJson() // full valid v2 fixture
        assertEquals(RestoreResult.Failed, BackupManager.restore(db, json))
        assertEquals(before, snapshot())
    }

    // ---------- persistence across restart ----------

    @Test
    fun `restored data survives close-reopen and startup maintenance`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val file = ctx.getDatabasePath("bak-test.db")
        file.delete()
        val fileDb = Room.databaseBuilder(ctx, SpentIADatabase::class.java, "bak-test.db")
            .build()
        try {
            fileDb.tripDao().insertAll(listOf(trip1))
            fileDb.categoryDao().insertAll(listOf(cat1, cat2))
            fileDb.merchantRuleDao().insertAll(listOf(rule1))
            fileDb.expenseDao().insertAll(listOf(expPlan, expPaid, expFree))
            fileDb.installmentDao().insertAll(listOf(instPaid, instPending))
            val json = exportJson(fileDb)
            assertEquals(RestoreResult.Success, BackupManager.restore(fileDb, json))
        } finally {
            fileDb.close()
        }
        // Reopen the same file and run the same maintenance the app
        // performs on startup: coherent restored plans must survive.
        val reopened = Room.databaseBuilder(ctx, SpentIADatabase::class.java, "bak-test.db")
            .addMigrations(*SpentIADatabase.ALL_MIGRATIONS).build()
        try {
            InstallmentPlans.dedupePending(reopened)
            assertEquals(
                listOf(instPaid, instPending),
                reopened.installmentDao().getAll().sortedBy { it.id }
            )
            assertEquals(
                seededExpenses(),
                reopened.expenseDao().getAll().sortedBy { it.id }
            )
        } finally {
            reopened.close()
            file.delete()
        }
    }

    // ---------- restored orphans vs ID reuse ----------

    @Test
    fun `restored orphan references cannot reconnect to new records`() = runBlocking {
        // Legitimate historical orphans: PAID installment whose plan
        // (999) and linked expense (888) no longer exist, plus a
        // categoryId (777) cleared by category deletion.
        val json = v2With(
            """{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":999,"installmentNo":1,"installmentTotal":3}""",
            instJson(20, 999, 2, "PAID", ""","expenseId":888,"categoryId":777""")
        )
        assertEquals(RestoreResult.Success, BackupManager.restore(db, json))
        // New auto-generated rows must skip every id the retained
        // references still point at — otherwise they would silently
        // reconnect to unrelated records.
        val newExpenseId = db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1, sourcePackage = "t", rawText = null,
                merchant = null, categoryId = null
            )
        )
        val newCategoryId = db.categoryDao().insert(CategoryEntity(0, "N", "i", "#000"))
        assertTrue("expense id $newExpenseId reuses an orphan reference", newExpenseId > 999)
        assertTrue("category id $newCategoryId reuses an orphan reference", newCategoryId > 777)
    }

    // ---------- export restorability ----------

    @Test
    fun `export of a coherent database passes validation`() = runBlocking {
        seed()
        val r = BackupManager.export(db)
        assertTrue(r is BackupManager.ExportResult.Success)
        assertEquals(
            RestoreResult.Success,
            BackupManager.restore(db, (r as BackupManager.ExportResult.Success).json)
        )
    }

    @Test
    fun `export refuses to emit an unrestorable backup`() = runBlocking {
        db.categoryDao().insertAll(listOf(cat1))
        // Runtime orphan the validator rejects: PENDING row whose plan
        // anchor does not exist — exporting it would promise data the
        // startup deduper deletes anyway.
        db.installmentDao().insertAll(listOf(instPending.copy(id = 50, planId = 999)))
        assertTrue(BackupManager.export(db) is BackupManager.ExportResult.Incompatible)
        assertEquals(listOf(instPending.copy(id = 50, planId = 999)), db.installmentDao().getAll())
    }

    // ---------- genuine plan anchors & startup-safe values ----------

    private val ordinaryExpense =
        """{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1}"""

    @Test
    fun `pending installment on a non-anchor expense rejected`() = runBlocking {
        seed()
        assertRejectedUnchanged(v2With(ordinaryExpense, instJson(20, 10, 2)))
        // Same for an expense that belongs to a different plan.
        assertRejectedUnchanged(
            v2With(
                """{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":7,"installmentNo":1,"installmentTotal":3}""",
                instJson(20, 10, 2)
            )
        )
    }

    @Test
    fun `pending installment diverging from anchor rejected`() = runBlocking {
        seed()
        val anchor = """{"id":10,"amountCents":100,"currency":"EUR","merchant":"T","categoryId":1,"sourcePackage":"p","timestamp":1,"installmentPlanId":10,"installmentNo":1,"installmentTotal":3}"""
        val cat = """{"id":1,"name":"C","icon":"i","colorHex":"#FFF"}"""
        fun file(inst: String) = """{
            "version":2,"categories":[$cat],"rules":[],"expenses":[$anchor],
            "trips":[],"installments":[$inst]
        }"""
        // Startup resyncPendingFromPlans would silently rewrite these
        // fields from the anchor — the file must match or be rejected.
        assertRejectedUnchanged(
            file(instJson(20, 10, 2, "PENDING", ""","merchant":"T","categoryId":1""").replace("100", "101"))
        )
        assertRejectedUnchanged(
            file(instJson(20, 10, 2, "PENDING", ""","merchant":"T","categoryId":1""").replace("EUR", "USD"))
        )
        assertRejectedUnchanged(
            file(instJson(20, 10, 2, "PENDING", ""","merchant":"Other","categoryId":1"""))
        )
        assertRejectedUnchanged(
            file(instJson(20, 10, 2, "PENDING", ""","merchant":"T","categoryId":2"""))
        )
        // A matching row restores untouched.
        assertEquals(
            RestoreResult.Success,
            BackupManager.restore(
                db, file(instJson(20, 10, 2, "PENDING", ""","merchant":"T","categoryId":1"""))
            )
        )
    }

    // ---------- stale notification actions ----------

    private val ctx get() = RuntimeEnvironment.getApplication()

    /**
     * Mirrors AjustesViewModel.restoreBackup: invalidation is durable
     * BEFORE the destructive replace inside the shared lock, so a crash
     * can never leave restored rows exposed to stale intents — at worst
     * pre-issued actions die while the database is preserved.
     */
    private suspend fun restoreAndBump(json: String, confirmLegacy: Boolean = false) =
        InstallmentReminders.withRestoreLock {
            BackupManager.restore(db, json, confirmLegacy) {
                InstallmentReminders.bumpGeneration(ctx)
            }
        }

    @Test
    fun `stale notification action cannot modify a restored installment`() = runBlocking {
        seed()
        val before = db.installmentDao().getById(21)!!
        val gen = InstallmentReminders.generation(ctx)
        // Action issued before the restore, when id 21 belonged to a
        // different installment: identity proof does not match.
        val applied = InstallmentReminders.applyAction(
            ctx, db, InstallmentReminders.ACTION_CONFIRM,
            id = 21, plan = 7, number = 1, due = 9_999L, generation = gen
        )
        assertTrue(!applied)
        assertEquals(before, db.installmentDao().getById(21))
        // Pre-BAK-01 intents carry no proof extras at all: -1 defaults
        // can never match a real row either.
        assertTrue(
            !InstallmentReminders.applyAction(
                ctx, db, InstallmentReminders.ACTION_CANCEL, 21, -1L, -1L, -1L, -1L
            )
        )
        // The genuine action still works.
        assertTrue(
            InstallmentReminders.applyAction(
                ctx, db, InstallmentReminders.ACTION_CANCEL,
                21, before.planId, before.number.toLong(), before.dueDate, gen
            )
        )
        assertEquals("CANCELLED", db.installmentDao().getById(21)!!.status)
    }

    @Test
    fun `exact identity collision across restore is generation-invalidated`() = runBlocking {
        seed()
        // An intent issued for the CURRENT row — every identity field
        // matches what the restore will write back. The tuple alone
        // cannot distinguish pre/post-restore; the generation must.
        val issuedGen = InstallmentReminders.generation(ctx)
        assertEquals(RestoreResult.Success, restoreAndBump(exportJson()))
        assertTrue(
            !InstallmentReminders.applyAction(
                ctx, db, InstallmentReminders.ACTION_CONFIRM,
                id = 21, plan = instPending.planId,
                number = instPending.number.toLong(),
                due = instPending.dueDate, generation = issuedGen
            )
        )
        // The restored row is untouched — the stale action mutated nothing.
        assertEquals(instPending, db.installmentDao().getById(21))
    }

    @Test
    fun `concurrent action and restore leave a consistent post-restore state`() = runBlocking {
        seed()
        val staleGen = InstallmentReminders.generation(ctx)
        // Snapshot taken before the race starts — the lock guards the
        // mutation-vs-replace ordering, not the export.
        val json = exportJson()
        // Whatever the interleaving: either the action lands on
        // pre-restore data and is then replaced, or it waits out the
        // restore and is generation-rejected. Final state = fixture.
        val action = async {
            InstallmentReminders.applyAction(
                ctx, db, InstallmentReminders.ACTION_CONFIRM,
                21, instPending.planId, instPending.number.toLong(),
                instPending.dueDate, staleGen
            )
        }
        val restore = async { restoreAndBump(json) }
        restore.await()
        action.await()
        assertEquals(
            listOf(instPaid, instPending),
            db.installmentDao().getAll().sortedBy { it.id }
        )
    }

    @Test
    fun `current-generation action after restore still applies`() = runBlocking {
        seed()
        restoreAndBump(exportJson())
        val gen = InstallmentReminders.generation(ctx)
        assertTrue(
            InstallmentReminders.applyAction(
                ctx, db, InstallmentReminders.ACTION_CANCEL,
                21, instPending.planId, instPending.number.toLong(),
                instPending.dueDate, gen
            )
        )
        assertEquals("CANCELLED", db.installmentDao().getById(21)!!.status)
    }

    @Test
    fun `rejected restore does not invalidate pending actions`() = runBlocking {
        seed()
        val gen = InstallmentReminders.generation(ctx)
        // Validation failure never reaches the destructive phase: the
        // generation is untouched and old actions stay valid.
        InstallmentReminders.withRestoreLock {
            assertTrue(BackupManager.restore(db, """{"version":2}""") is RestoreResult.Invalid)
        }
        assertEquals(gen, InstallmentReminders.generation(ctx))
        assertTrue(
            InstallmentReminders.applyAction(
                ctx, db, InstallmentReminders.ACTION_CANCEL,
                21, instPending.planId, instPending.number.toLong(),
                instPending.dueDate, gen
            )
        )
    }

    @Test
    fun `generation persistence failure aborts restore before any write`() = runBlocking {
        seed()
        val before = snapshot()
        val gen = InstallmentReminders.generation(ctx)
        // The invalidation step fails: restore must abort BEFORE the
        // destructive transaction, leaving data and generation intact.
        val r = BackupManager.restore(db, exportJson()) { false }
        assertEquals(RestoreResult.Failed, r)
        assertEquals(before, snapshot())
        assertEquals(gen, InstallmentReminders.generation(ctx))
        assertTrue(
            InstallmentReminders.applyAction(
                ctx, db, InstallmentReminders.ACTION_CANCEL,
                21, instPending.planId, instPending.number.toLong(),
                instPending.dueDate, gen
            )
        )
    }

    @Test
    fun `failed restore after invalidation preserves DB but kills stale actions`() = runBlocking {
        seed()
        val before = snapshot()
        val oldGen = InstallmentReminders.generation(ctx)
        // Deterministic mid-transaction failure AFTER the durable
        // invalidation point — the accepted safety-first trade-off:
        // stale actions stay dead, the financial database is preserved.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_restore BEFORE INSERT ON installments " +
                "BEGIN SELECT RAISE(ABORT, 'forced'); END"
        )
        assertEquals(RestoreResult.Failed, restoreAndBump(exportJson()))
        assertEquals(before, snapshot())
        assertTrue(InstallmentReminders.generation(ctx) > oldGen)
        assertTrue(
            !InstallmentReminders.applyAction(
                ctx, db, InstallmentReminders.ACTION_CONFIRM,
                21, instPending.planId, instPending.number.toLong(),
                instPending.dueDate, oldGen
            )
        )
        // Current-generation actions on the preserved data still work.
        assertTrue(
            InstallmentReminders.applyAction(
                ctx, db, InstallmentReminders.ACTION_CANCEL,
                21, instPending.planId, instPending.number.toLong(),
                instPending.dueDate, InstallmentReminders.generation(ctx)
            )
        )
    }

    @Test
    fun `crash between invalidation and restore leaves stale actions dead`() = runBlocking {
        seed()
        val oldGen = InstallmentReminders.generation(ctx)
        // Simulated process termination: the generation commit landed,
        // the restore never ran. Stale intents must be dead while the
        // financial database is completely preserved.
        assertTrue(InstallmentReminders.bumpGeneration(ctx))
        assertTrue(
            !InstallmentReminders.applyAction(
                ctx, db, InstallmentReminders.ACTION_CONFIRM,
                21, instPending.planId, instPending.number.toLong(),
                instPending.dueDate, oldGen
            )
        )
        assertEquals(instPending, db.installmentDao().getById(21))
        // New-generation actions on the preserved rows remain functional.
        assertTrue(
            InstallmentReminders.applyAction(
                ctx, db, InstallmentReminders.ACTION_CANCEL,
                21, instPending.planId, instPending.number.toLong(),
                instPending.dueDate, InstallmentReminders.generation(ctx)
            )
        )
        assertEquals("CANCELLED", db.installmentDao().getById(21)!!.status)
    }

    // ---------- exact numeric validation ----------

    @Test
    fun `fractional and overflowing numerics rejected without writes`() = runBlocking {
        seed()
        // fractional id / amount / installment number
        assertRejectedUnchanged(v2With("""{"id":1.5,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1}"""))
        assertRejectedUnchanged(v2With("""{"id":1,"amountCents":1.5,"currency":"EUR","sourcePackage":"p","timestamp":1}"""))
        assertRejectedUnchanged(
            v2With(
                """{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":10,"installmentNo":1,"installmentTotal":3}""",
                """{"id":20,"planId":10,"number":1.5,"total":3,"amountCents":100,"currency":"EUR","dueDate":1,"status":"PENDING"}"""
            )
        )
        // fractional version
        assertTrue(BackupManager.restore(db, """{"version":1.5}""") is RestoreResult.Invalid)
        // numeric overflow / out-of-range
        assertRejectedUnchanged(v2With("""{"id":1,"amountCents":99999999999999999999,"currency":"EUR","sourcePackage":"p","timestamp":1}"""))
        assertRejectedUnchanged(v2With("""{"id":1,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentNo":3000000000}"""))
        assertTrue(BackupManager.restore(db, """{"version":99999999999}""") is RestoreResult.Invalid)
    }

    // ---------- plan total coherence ----------

    @Test
    fun `installment total inconsistent with anchor rejected`() = runBlocking {
        seed()
        val anchor = """{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":10,"installmentNo":1,"installmentTotal":3}"""
        // Anchor declares 1/3; the pending row claims 2/9.
        assertRejectedUnchanged(v2With(anchor, instJson(20, 10, 2, total = 9)))
        // Same for a retained PAID row: an inconsistent file is rejected
        // rather than "silently repaired" on restore.
        assertRejectedUnchanged(v2With(anchor, instJson(20, 10, 2, "PAID", ""","expenseId":10""", total = 4)))
        // Matching totals restore fine.
        assertEquals(
            RestoreResult.Success,
            BackupManager.restore(db, v2With(anchor, instJson(20, 10, 2, total = 3)))
        )
        // Orphan rows (no anchor in file) keep being tolerated.
        assertEquals(
            RestoreResult.Success,
            BackupManager.restore(db, v2With(baseExpense(1), instJson(20, 999, 2, "PAID", total = 9)))
        )
    }

    // ---------- sqlite_sequence hardening ----------

    private fun seqEntries(table: String): List<Long> {
        val out = mutableListOf<Long>()
        db.openHelper.writableDatabase
            .query("SELECT seq FROM sqlite_sequence WHERE name = ?", arrayOf<Any>(table))
            .use { while (it.moveToNext()) out += it.getLong(0) }
        return out
    }

    @Test
    fun `repeated restores do not accumulate sqlite_sequence entries`() = runBlocking {
        val json = v2With(
            """{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":999,"installmentNo":1,"installmentTotal":3}""",
            instJson(20, 999, 2, "PAID", ""","expenseId":888,"categoryId":777""")
        )
        repeat(3) { assertEquals(RestoreResult.Success, BackupManager.restore(db, json)) }
        assertEquals(1, seqEntries("expenses").size)
        assertEquals(1, seqEntries("categories").size)
    }

    @Test
    fun `existing high-water marks are never lowered`() = runBlocking {
        // A live sequence far above anything the backup references.
        db.expenseDao().insert(
            ExpenseEntity(id = 5000, amountCents = 1, currency = "EUR",
                merchant = null, categoryId = null, rawText = null,
                sourcePackage = "p", timestamp = 1)
        )
        val json = v2With(baseExpense(1), instJson(20, 999, 2, "PAID"))
        assertEquals(RestoreResult.Success, BackupManager.restore(db, json))
        assertTrue(seqEntries("expenses").single() >= 5000)
        // And future inserts still skip every retained reference.
        val newId = db.expenseDao().insert(
            ExpenseEntity(amountCents = 1, currency = "EUR", merchant = null,
                categoryId = null, rawText = null, sourcePackage = "t", timestamp = 2)
        )
        assertTrue(newId > 5000)
    }

    // ---------- ID exhaustion ----------

    @Test
    fun `ids at the AUTOINCREMENT edge rejected without writes`() = runBlocking {
        seed()
        val max = Long.MAX_VALUE
        assertRejectedUnchanged(v2With("""{"id":$max,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1}"""))
        // Retained orphan references exhaust the range too — a future
        // insert must never be able to reconnect them.
        assertRejectedUnchanged(v2With(baseExpense(1), instJson(20, 999, 2, "PAID", ""","expenseId":$max""")))
        assertRejectedUnchanged(v2With("""{"id":10,"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1,"installmentPlanId":$max,"installmentNo":1,"installmentTotal":3}"""))
        assertRejectedUnchanged(v2With(baseExpense(1), """{"id":20,"planId":$max,"number":2,"total":3,"amountCents":100,"currency":"EUR","dueDate":1,"status":"PAID"}"""))
        // Long.MAX_VALUE - 1 is the largest importable id: raising the
        // floor to it still leaves one insertable value (MAX_VALUE).
        assertEquals(
            RestoreResult.Success,
            BackupManager.restore(db, v2With("""{"id":${max - 1},"amountCents":100,"currency":"EUR","sourcePackage":"p","timestamp":1}"""))
        )
    }

    // ---------- exclusiveOp: single in-flight backup operation ----------

    @Test
    fun `exclusiveOp refuses a concurrent second call`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val running = async {
            BackupManager.exclusiveOp { gate.await(); "first" }
        }
        yield() // the first operation is inside the gate now
        assertEquals(null, BackupManager.exclusiveOp { "second" })
        gate.complete(Unit)
        assertEquals("first", running.await())
        // The gate is free again for a later, valid operation.
        assertEquals("third", BackupManager.exclusiveOp { "third" })
    }

    @Test
    fun `exclusiveOp releases the gate on failure and cancellation`() = runBlocking {
        try {
            BackupManager.exclusiveOp { throw IllegalStateException("forced") }
            error("should have thrown")
        } catch (e: IllegalStateException) {
            assertEquals("forced", e.message)
        }
        assertEquals("recovered", BackupManager.exclusiveOp { "recovered" })

        val running = async {
            BackupManager.exclusiveOp { awaitCancellation() }
        }
        yield()
        running.cancel()
        try {
            running.await()
            error("should have been cancelled")
        } catch (e: CancellationException) {
            // expected — the gate must still be released
        }
        assertEquals("after cancel", BackupManager.exclusiveOp { "after cancel" })
    }
}
