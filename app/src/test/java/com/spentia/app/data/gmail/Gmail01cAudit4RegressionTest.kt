package com.spentia.app.data.gmail

import androidx.room.Room
import com.spentia.app.core.MailReconciliation
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.repository.BackupManager
import java.util.Base64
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
 * GMAIL-01c audit round 4 regression — financial classification of
 * Gmail-API mails: the full-mail classification is persisted in the
 * snapshot at process time (never re-derived, never re-reading
 * Gmail), credited refunds materialise as REFUND movements and
 * pending refund requests never create a movement. Real
 * GmailCapture → materialize path, synthetic fixtures.
 */
@RunWith(RobolectricTestRunner::class)
class Gmail01cAudit4RegressionTest {

    private lateinit var db: SpentIADatabase
    private lateinit var capture: GmailCapture
    private val acct = "accthash0123456789"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
        capture = GmailCapture(db)
        PaymentCapture.gmailApiConnectedProbe = { false }
        PaymentCapture.gmailAutoCaptureConsentedProbe = { false }
        PaymentCapture.gmailApiEraProbe = { false }
    }

    @After
    fun tearDown() {
        db.close()
        PaymentCapture.gmailApiConnectedProbe = { false }
        PaymentCapture.gmailAutoCaptureConsentedProbe = { false }
        PaymentCapture.gmailApiEraProbe = { false }
    }

    private fun b64(text: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun fullMail(id: String, bodyText: String, date: Long = 1700000000000L) =
        GmailMessage(
            id = id,
            internalDate = date.toString(),
            payload = GmailPayload(
                headers = listOf(GmailHeader("From", "PayPal <service@paypal.com>")),
                mimeType = "text/plain",
                body = GmailPartBody(data = b64(bodyText))
            )
        )

    private fun key(msgId: String) = GmailCapture.mailKey(acct, msgId)

    private suspend fun snapshotOf(msgId: String) =
        db.mailDao().identityByKey(key(msgId))?.snapshotJson?.let {
            com.google.gson.Gson().fromJson(
                it, PaypalMailParser.MailSnapshot::class.java
            )
        }

    // The audit's reproduction case: classified PERFORMED by the
    // PayPal vocabulary ("se ha procesado") yet a credited refund.
    private val creditedRefundMail =
        "Se ha procesado tu reembolso. Te hemos devuelto 55,00 EUR."

    private val pendingRefundMail =
        "Se ha procesado tu solicitud de devolución de 55,00 EUR."

    private val normalPaymentMail =
        "Has realizado un pago de 55,00 EUR a TIENDA DOS."

    @Test
    fun `credited refund mail persists classification and materialises as REFUND`() =
        runBlocking {
            val r = capture.process(acct, fullMail("mc1", creditedRefundMail))
            assertEquals(GmailCapture.Result.ReviewItem, r)
            // The classification is durable snapshot evidence — no
            // dependence on re-reading Gmail or on discarded text.
            assertEquals(ExpenseType.REFUND, snapshotOf("mc1")?.movementClass)
            assertEquals(
                MailReconciliation.OpResult.Done,
                MailReconciliation.materialize(db, key("mc1"))
            )
            val e = db.expenseDao().getAll().single()
            assertEquals(ExpenseType.REFUND, e.type)
            assertEquals(5500L, e.amountCents)
        }

    @Test
    fun `pending refund request never creates a movement`() = runBlocking {
        val r = capture.process(acct, fullMail("mc2", pendingRefundMail))
        assertEquals(GmailCapture.Result.ReviewItem, r)
        assertEquals(
            PaypalMailParser.PENDING_REFUND,
            snapshotOf("mc2")?.movementClass
        )
        assertEquals(
            MailReconciliation.OpResult.Rejected("pending_refund_not_chargeable"),
            MailReconciliation.materialize(db, key("mc2"))
        )
        assertTrue(db.expenseDao().getAll().isEmpty())
        // Retry — same refusal, still zero writes.
        assertEquals(
            MailReconciliation.OpResult.Rejected("pending_refund_not_chargeable"),
            MailReconciliation.materialize(db, key("mc2"))
        )
        assertTrue(db.expenseDao().getAll().isEmpty())
        // The mail identity persists as review evidence.
        assertTrue(db.mailDao().identityByKey(key("mc2")) != null)
    }

    @Test
    fun `normal payment still materialises as EXPENSE`() = runBlocking {
        capture.process(acct, fullMail("mc3", normalPaymentMail))
        assertEquals(ExpenseType.EXPENSE, snapshotOf("mc3")?.movementClass)
        assertEquals(
            MailReconciliation.OpResult.Done,
            MailReconciliation.materialize(db, key("mc3"))
        )
        assertEquals(ExpenseType.EXPENSE, db.expenseDao().getAll().single().type)
    }

    // ---------- legacy snapshots: absent/invalid classification ----------

    /** Minimal well-formed v8 document carrying ONE mail identity
     *  whose snapshotJson is the literal given JSON — the shape a
     *  backup written before movementClass existed would have. */
    private fun legacyV8Doc(msgKey: String, snapshotPlain: String): String {
        // snapshotJson is a JSON string nested inside the document —
        // escape programmatically, never by hand.
        val escaped = snapshotPlain
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        return """{
            "version":8,"exportedAt":1700000000000,
            "categories":[{"id":1,"name":"C","icon":"i","colorHex":"#FFF"}],
            "rules":[],"expenses":[],"trips":[],"installments":[],
            "fxRates":[],"reconLinks":[],"reconVetoes":[],
            "dedupLinks":[],"dedupVetoes":[],"merchantAliases":[],
            "mailIdentities":[{"id":1,"messageKey":"$msgKey",
                "accountHash":"h","vetoedExpenseIds":"[]","status":"VETOED",
                "snapshotJson":"$escaped",
                "createdAt":1700000000000}],
            "mailPlanProposals":[],"notifReviewItems":[]
        }"""
    }

    private val legacyRefundSnapshotNoClass =
        "{\"kind\":\"PERFORMED\",\"amountCents\":5500," +
            "\"currency\":\"EUR\",\"merchant\":\"X\"," +
            "\"internalDate\":1700000000000}"

    @Test
    fun `legacy v8 snapshot without movementClass never materialises`() =
        runBlocking {
            val doc = legacyV8Doc("gmail:h:leg1", legacyRefundSnapshotNoClass)
            assertEquals(
                BackupManager.RestoreResult.Success,
                BackupManager.restore(db, doc)
            )
            // The restored evidence is intact — but materialisation
            // refuses explicitly: assuming EXPENSE could turn a refund
            // into spending.
            assertEquals(
                MailReconciliation.OpResult.Rejected("unknown_movement_class"),
                MailReconciliation.materialize(db, "gmail:h:leg1")
            )
            assertTrue(db.expenseDao().getAll().isEmpty())
            // Retry — same refusal, the snapshot stays for explicit
            // review.
            assertEquals(
                MailReconciliation.OpResult.Rejected("unknown_movement_class"),
                MailReconciliation.materialize(db, "gmail:h:leg1")
            )
            assertTrue(db.expenseDao().getAll().isEmpty())
            assertTrue(db.mailDao().identityByKey("gmail:h:leg1") != null)
        }

    @Test
    fun `legacy v8 snapshot with invalid movementClass never materialises`() =
        runBlocking {
            val invalid = legacyRefundSnapshotNoClass.replace(
                "}", ",\"movementClass\":\"EXPENSEE\"}"
            )
            val doc = legacyV8Doc("gmail:h:leg2", invalid)
            assertEquals(
                BackupManager.RestoreResult.Success,
                BackupManager.restore(db, doc)
            )
            assertEquals(
                MailReconciliation.OpResult.Rejected("unknown_movement_class"),
                MailReconciliation.materialize(db, "gmail:h:leg2")
            )
            assertTrue(db.expenseDao().getAll().isEmpty())
            assertTrue(db.mailDao().identityByKey("gmail:h:leg2") != null)
        }

    @Test
    fun `positive control - new snapshots with valid class still materialise`() =
        runBlocking {
            capture.process(acct, fullMail("mc9", normalPaymentMail))
            assertEquals(
                MailReconciliation.OpResult.Done,
                MailReconciliation.materialize(db, key("mc9"))
            )
            assertEquals(1, db.expenseDao().getAll().size)
        }

    @Test
    fun `backup restore preserves the persisted classification`() = runBlocking {
        capture.process(acct, fullMail("mc4", creditedRefundMail))
        capture.process(acct, fullMail("mc5", pendingRefundMail))
        val json = (BackupManager.export(db) as BackupManager.ExportResult.Success).json

        db.close()
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
        assertEquals(
            BackupManager.RestoreResult.Success,
            BackupManager.restore(db, json)
        )
        // The snapshot evidence survived the roundtrip verbatim.
        assertEquals(ExpenseType.REFUND, snapshotOf("mc4")?.movementClass)
        assertEquals(
            PaypalMailParser.PENDING_REFUND,
            snapshotOf("mc5")?.movementClass
        )
        // And the operations honour it exactly as before the backup.
        assertEquals(
            MailReconciliation.OpResult.Done,
            MailReconciliation.materialize(db, key("mc4"))
        )
        assertEquals(
            ExpenseType.REFUND,
            db.expenseDao().getAll().single().type
        )
        assertEquals(
            MailReconciliation.OpResult.Rejected("pending_refund_not_chargeable"),
            MailReconciliation.materialize(db, key("mc5"))
        )
        assertEquals(1, db.expenseDao().getAll().size)
    }
}
