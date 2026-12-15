package com.spentia.app.core

import androidx.room.Room
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.InstallmentStatus
import com.spentia.app.data.repository.BackupManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * DEDUP-00: startup maintenance must never delete legitimate pending
 * installments belonging to DIFFERENT plans — not even when every
 * comparable attribute (merchant, currency, amount, number, due date)
 * is identical. Same-plan (planId, number) duplicates are still removed.
 *
 * All fixtures are synthetic; no user data is involved.
 */
@RunWith(RobolectricTestRunner::class)
class DedupePendingTest {

    private lateinit var db: SpentIADatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(), SpentIADatabase::class.java
        ).build()
    }

    @After
    fun tearDown() = db.close()

    private val now = System.currentTimeMillis()

    /** An anchor expense (installmentPlanId = its own id) + one PENDING row. */
    private suspend fun seedPlan(
        anchorId: Long, instId: Long, merchant: String, cents: Long,
        currency: String, number: Int, due: Long
    ) {
        db.expenseDao().insert(
            ExpenseEntity(
                id = anchorId, amountCents = cents, currency = currency,
                merchant = merchant, categoryId = null, sourcePackage = "t",
                rawText = null, timestamp = now - 30L * 86_400_000L,
                installmentPlanId = anchorId, installmentNo = number - 1,
                installmentTotal = 3
            )
        )
        db.installmentDao().insertAll(
            listOf(
                InstallmentEntity(
                    id = instId, planId = anchorId, number = number, total = 3,
                    amountCents = cents, currency = currency, merchant = merchant,
                    categoryId = null, dueDate = due, status = InstallmentStatus.PENDING
                )
            )
        )
    }

    private suspend fun pending() = db.installmentDao().getPending().sortedBy { it.id }

    @Test
    fun `two plans differing only in currency both survive startup`() = runBlocking {
        seedPlan(10, 20, "PayPal", 2666, "EUR", 2, now + 5L * 86_400_000L)
        seedPlan(11, 21, "PayPal", 2666, "USD", 2, now + 5L * 86_400_000L)

        InstallmentPlans.dedupePending(db)

        val p = pending()
        assertEquals(2, p.size)
        assertEquals(
            setOf(20L to "EUR", 21L to "USD"),
            p.map { it.id to it.currency }.toSet()
        )
    }

    @Test
    fun `two identical plans both survive startup`() = runBlocking {
        // Same merchant, amount, currency, number and due date: still
        // two independent legitimate plans.
        seedPlan(10, 20, "PayPal", 2666, "EUR", 2, now + 5L * 86_400_000L)
        seedPlan(11, 21, "PayPal", 2666, "EUR", 2, now + 5L * 86_400_000L)

        InstallmentPlans.dedupePending(db)

        assertEquals(setOf(20L, 21L), pending().map { it.id }.toSet())
    }

    @Test
    fun `same-plan duplicate pending is still removed`() = runBlocking {
        seedPlan(10, 20, "PayPal", 2666, "EUR", 2, now + 5L * 86_400_000L)
        // True duplicate inside plan 10: same number, different row id.
        db.installmentDao().insertAll(
            listOf(
                InstallmentEntity(
                    id = 30, planId = 10, number = 2, total = 3,
                    amountCents = 2666, currency = "EUR", merchant = "PayPal",
                    categoryId = null, dueDate = now + 4L * 86_400_000L,
                    status = InstallmentStatus.PENDING
                )
            )
        )

        InstallmentPlans.dedupePending(db)

        assertEquals(listOf(20L), pending().map { it.id })
    }

    @Test
    fun `startup maintenance is idempotent`() = runBlocking {
        seedPlan(10, 20, "PayPal", 2666, "EUR", 2, now + 5L * 86_400_000L)
        seedPlan(11, 21, "PayPal", 2666, "USD", 2, now + 5L * 86_400_000L)

        InstallmentPlans.dedupePending(db)
        val once = pending()
        InstallmentPlans.dedupePending(db)
        val twice = pending()

        assertEquals(once, twice)
        assertEquals(2, twice.size)
    }

    @Test
    fun `orphan pending rows are still removed`() = runBlocking {
        seedPlan(10, 20, "PayPal", 2666, "EUR", 2, now + 5L * 86_400_000L)
        // Pending whose plan anchor expense no longer exists.
        db.installmentDao().insertAll(
            listOf(
                InstallmentEntity(
                    id = 40, planId = 999, number = 2, total = 3,
                    amountCents = 2666, currency = "EUR", merchant = "PayPal",
                    categoryId = null, dueDate = now + 4L * 86_400_000L,
                    status = InstallmentStatus.PENDING
                )
            )
        )

        InstallmentPlans.dedupePending(db)

        assertEquals(listOf(20L), pending().map { it.id })
    }

    @Test
    fun `cross-plan pending rows keep full contents after maintenance`() = runBlocking {
        seedPlan(10, 20, "PayPal", 2666, "EUR", 2, now + 5L * 86_400_000L)
        seedPlan(11, 21, "PayPal", 2666, "USD", 2, now + 5L * 86_400_000L)
        val before = pending()

        InstallmentPlans.dedupePending(db)

        assertEquals(before, pending())
    }

    /**
     * Restore a valid v2 backup holding two similar-but-distinct plans,
     * then run the REAL startup maintenance on a reopened file DB.
     * Every restored row must survive — full content comparison.
     */
    @Test
    fun `restored twin plans survive close-reopen and startup maintenance`() = runBlocking {
        val anchorA =
            """{"id":10,"amountCents":2666,"currency":"EUR","merchant":"PayPal",""" +
            """"categoryId":null,"sourcePackage":"p","rawText":null,"timestamp":1,""" +
            """"installmentPlanId":10,"installmentNo":1,"installmentTotal":3}"""
        val anchorB =
            """{"id":11,"amountCents":2666,"currency":"USD","merchant":"PayPal",""" +
            """"categoryId":null,"sourcePackage":"p","rawText":null,"timestamp":2,""" +
            """"installmentPlanId":11,"installmentNo":1,"installmentTotal":3}"""
        val instA =
            """{"id":20,"planId":10,"number":2,"total":3,"amountCents":2666,""" +
            """"currency":"EUR","merchant":"PayPal","categoryId":null,""" +
            """"dueDate":10,"status":"PENDING"}"""
        val instB =
            """{"id":21,"planId":11,"number":2,"total":3,"amountCents":2666,""" +
            """"currency":"USD","merchant":"PayPal","categoryId":null,""" +
            """"dueDate":10,"status":"PENDING"}"""
        val json = """{"version":2,"categories":[],"rules":[],""" +
            """"expenses":[$anchorA,$anchorB],"trips":[],""" +
            """"installments":[$instA,$instB]}"""

        val ctx = RuntimeEnvironment.getApplication()
        val file = ctx.getDatabasePath("dedup00-test.db")
        file.delete()
        val fileDb = Room.databaseBuilder(ctx, SpentIADatabase::class.java, "dedup00-test.db").build()
        try {
            assertEquals(
                BackupManager.RestoreResult.Success,
                BackupManager.restore(fileDb, json)
            )
        } finally {
            fileDb.close()
        }
        val reopened = Room.databaseBuilder(
            ctx, SpentIADatabase::class.java, "dedup00-test.db"
        ).addMigrations(*SpentIADatabase.ALL_MIGRATIONS).build()
        try {
            val instBefore = reopened.installmentDao().getAll().sortedBy { it.id }
            val expBefore = reopened.expenseDao().getAll().sortedBy { it.id }
            InstallmentPlans.dedupePending(reopened)
            InstallmentPlans.dedupePending(reopened) // idempotent
            assertEquals(
                instBefore,
                reopened.installmentDao().getAll().sortedBy { it.id }
            )
            assertEquals(
                expBefore,
                reopened.expenseDao().getAll().sortedBy { it.id }
            )
            assertEquals(2, reopened.installmentDao().getPending().size)
        } finally {
            reopened.close()
            file.delete()
        }
    }
}
