package com.spentia.app.data.gmail

import androidx.room.Room
import com.spentia.app.core.MailReconciliation
import com.spentia.app.core.PaymentCapture
import com.spentia.app.core.TransitionReview
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.NotifReviewItemEntity
import com.spentia.app.data.repository.BackupManager
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * GMAIL-01c audit-round regressions — the six focused findings:
 * durable transition era, reviewable notifications, monetary
 * integrity, backup id validation, materialise→reattach transition,
 * UPCOMING never chargeable. Synthetic fixtures only.
 */
@RunWith(RobolectricTestRunner::class)
class Gmail01cAuditRegressionTest {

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

    private val directPayment =
        "Has realizado un pago de 115,88 EUR a COMERCIO UNO.\n" +
            "ID de transacción: REFUNO123456"

    private val upcomingReminder =
        "Tu próximo pago de 38,63 EUR está en camino. Se cargará el día 15."

    private fun key(msgId: String) = GmailCapture.mailKey(acct, msgId)

    private suspend fun expense(cents: Long, ts: Long = 1700000000000L): ExpenseEntity {
        val e = ExpenseEntity(
            amountCents = cents, currency = "EUR", merchant = "X",
            categoryId = null, sourcePackage = "com.bank", rawText = null,
            timestamp = ts, type = ExpenseType.EXPENSE, seenSources = "com.bank"
        )
        return e.copy(id = db.expenseDao().insert(e))
    }

    private suspend fun transitionNotification(
        text: String, sbnKey: String, postTime: Long
    ) = PaymentCapture.process(
        db, PaymentCapture.GMAIL_PKG, "PayPal", text,
        sbnKey = sbnKey, postTime = postTime
    )

    // ---------- finding 1: durable transition era ----------

    @Test
    fun `era flag alone forces transition review without any mail rows`() =
        runBlocking {
            // Gmail WAS connected once but no PayPal mail was ever
            // processed — mail_identities is empty. The durable era
            // fact alone must keep mandatory review.
            PaymentCapture.gmailApiEraProbe = { true }
            val r = transitionNotification(
                "Has realizado un pago de 20,00 EUR a TIENDA",
                "sbn-era1", 1700000001000L
            )
            assertTrue(r is PaymentCapture.CaptureResult.Discarded)
            assertTrue(
                (r as PaymentCapture.CaptureResult.Discarded)
                    .reason.startsWith("transition_review")
            )
            assertTrue(db.expenseDao().getAll().isEmpty())
        }

    @Test
    fun `without era flag and without mail rows capture is normal`() = runBlocking {
        val r = transitionNotification(
            "Has realizado un pago de 20,00 EUR a TIENDA",
            "sbn-era2", 1700000001000L
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
    }

    @Test
    fun `era restore is sticky - a file can never erase local history`() = runBlocking {
        var restored: Boolean? = null
        BackupManager.gmailApiEraRestorer = { restored = it }
        // v7-era shaped file WITHOUT the metadata key: restorer
        // receives null, and GmailEra.restore(null) changes nothing.
        val json = (BackupManager.export(db) as BackupManager.ExportResult.Success).json
        BackupManager.restore(db, json)
        assertTrue(restored != null) // seam invoked with the v8 value
        BackupManager.gmailApiEraRestorer = {}
        // Sticky semantics of the helper itself.
        val ctx = RuntimeEnvironment.getApplication()
        assertTrue(!GmailEra.wasEverConnected(ctx))
        GmailEra.restore(ctx, null)
        assertTrue(!GmailEra.wasEverConnected(ctx))
        GmailEra.restore(ctx, true)
        assertTrue(GmailEra.wasEverConnected(ctx))
        GmailEra.restore(ctx, false) // a later file must NOT clear it
        assertTrue(GmailEra.wasEverConnected(ctx))
        ctx.getSharedPreferences("gmail_connection", 0)
            .edit().remove(GmailConnectionManager.KEY_API_ERA).apply()
    }

    // ---------- finding 2: reviewable notifications ----------

    @Test
    fun `transition notification persists a durable review item`() = runBlocking {
        capture.process(acct, fullMail("n1", directPayment))
        transitionNotification(
            "Has realizado un pago de 55,00 EUR a TIENDA DOS",
            "sbn-n1", 1700000001000L
        )
        val items = db.mailDao().allReviewItems()
        assertEquals(1, items.size)
        val item = items.single()
        assertEquals(5500L, item.amountCents)
        assertEquals("EUR", item.currency)
        assertEquals(NotifReviewItemEntity.PENDING, item.status)
        assertTrue(item.rawText.orEmpty().contains("55,00"))
        // Zero financial effects.
        assertTrue(db.expenseDao().getAll().isEmpty())
    }

    @Test
    fun `exact redelivery never duplicates the review item`() =
        runBlocking {
            capture.process(acct, fullMail("n2", directPayment))
            transitionNotification(
                "Has realizado un pago de 55,00 EUR a TIENDA DOS",
                "sbn-n2", 1700000001000L
            )
            // Exact redelivery — same key, same postTime, same
            // content: the same review item, and the event layer
            // reports a replay.
            transitionNotification(
                "Has realizado un pago de 55,00 EUR a TIENDA DOS",
                "sbn-n2", 1700000001000L
            )
            assertEquals(1, db.mailDao().allReviewItems().size)
        }

    @Test
    fun `review item survives capture event pruning`() = runBlocking {
        capture.process(acct, fullMail("n3", directPayment))
        transitionNotification(
            "Has realizado un pago de 55,00 EUR a TIENDA DOS",
            "sbn-n3", 1700000001000L
        )
        // The 30-day event retention prunes every event — the durable
        // inbox is untouched.
        db.captureEventDao().deleteBefore(System.currentTimeMillis() + 1)
        assertTrue(db.captureEventDao().getAll().isEmpty())
        assertEquals(1, db.mailDao().allReviewItems().size)
    }

    @Test
    fun `confirm same payment attaches provenance without new expense`() =
        runBlocking {
            capture.process(acct, fullMail("n4", directPayment))
            val existing = expense(5500, 1700000000000L)
            transitionNotification(
                "Has realizado un pago de 55,00 EUR a TIENDA DOS",
                "sbn-n4", 1700000001500L
            )
            val item = db.mailDao().allReviewItems().single()
            assertEquals(
                TransitionReview.OpResult.Done,
                TransitionReview.confirmSamePayment(db, item.id, existing.id)
            )
            assertEquals(1, db.expenseDao().getAll().size)
            val e = db.expenseDao().getById(existing.id)!!
            assertTrue(
                PaymentCapture.seenSourcesOf(e).contains(PaymentCapture.GMAIL_PKG)
            )
            val decided = db.mailDao().reviewItemById(item.id)!!
            assertEquals(NotifReviewItemEntity.CONFIRMED_SAME, decided.status)
            assertEquals(existing.id, decided.expenseId)
            // Idempotent re-confirm.
            assertEquals(
                TransitionReview.OpResult.Done,
                TransitionReview.confirmSamePayment(db, item.id, existing.id)
            )
        }

    @Test
    fun `confirm distinct payment materialises exactly one expense`() = runBlocking {
        capture.process(acct, fullMail("n5", directPayment))
        transitionNotification(
            "Has realizado un pago de 55,00 EUR a TIENDA DOS",
            "sbn-n5", 1700000001500L
        )
        val item = db.mailDao().allReviewItems().single()
        assertEquals(
            TransitionReview.OpResult.Done,
            TransitionReview.confirmDistinctPayment(db, item.id)
        )
        assertEquals(1, db.expenseDao().getAll().size)
        // Idempotent retry — never a second row.
        assertEquals(
            TransitionReview.OpResult.Done,
            TransitionReview.confirmDistinctPayment(db, item.id)
        )
        assertEquals(1, db.expenseDao().getAll().size)
    }

    @Test
    fun `confirm distinct after confirm same is an explicit conflict`() = runBlocking {
        capture.process(acct, fullMail("n6", directPayment))
        val existing = expense(5500, 1700000000000L)
        transitionNotification(
            "Has realizado un pago de 55,00 EUR a TIENDA DOS",
            "sbn-n6", 1700000001500L
        )
        val item = db.mailDao().allReviewItems().single()
        TransitionReview.confirmSamePayment(db, item.id, existing.id)
        assertEquals(
            TransitionReview.OpResult.Rejected("already_confirmed_same"),
            TransitionReview.confirmDistinctPayment(db, item.id)
        )
        assertEquals(1, db.expenseDao().getAll().size)
    }

    @Test
    fun `backup roundtrip preserves review items and reopen dangling anchors`() =
        runBlocking {
            capture.process(acct, fullMail("n7", directPayment))
            val victim = expense(5500, 1700000000000L)
            transitionNotification(
                "Has realizado un pago de 55,00 EUR a TIENDA DOS",
                "sbn-n7", 1700000001500L
            )
            val item = db.mailDao().allReviewItems().single()
            TransitionReview.confirmSamePayment(db, item.id, victim.id)
            val json = (BackupManager.export(db) as BackupManager.ExportResult.Success).json
            assertTrue(json.contains("notifReviewItems"))

            db.close()
            db = Room.inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                SpentIADatabase::class.java
            ).allowMainThreadQueries().build()
            // A straight roundtrip keeps the decision first.
            assertEquals(
                BackupManager.RestoreResult.Success,
                BackupManager.restore(db, json)
            )
            val kept = db.mailDao().allReviewItems().single()
            assertEquals(NotifReviewItemEntity.CONFIRMED_SAME, kept.status)
            assertEquals(victim.id, kept.expenseId)
        }

    // ---------- finding 3: monetary integrity ----------

    @Test
    fun `plain four-digit integer part is never truncated`() = runBlocking {
        capture.process(
            acct, fullMail("mon1", "Has realizado un pago de 1234,56 EUR a X.")
        )
        val snap = snapshotOf("mon1")
        assertEquals(123456L, snap?.amountCents)
    }

    @Test
    fun `apostrophe separator invalidates the whole amount`() = runBlocking {
        capture.process(
            acct, fullMail("mon2", "Has realizado un pago de 1'234,56 EUR a X.")
        )
        val snap = snapshotOf("mon2")
        // Rejected whole — NEVER the partial "234,56".
        assertNull(snap?.amountCents)
    }

    @Test
    fun `grouped european and us formats parse exactly`() = runBlocking {
        capture.process(
            acct, fullMail("mon3", "Has realizado un pago de 1.234,56 EUR a X.")
        )
        assertEquals(123456L, snapshotOf("mon3")?.amountCents)
        capture.process(
            acct, fullMail("mon4", "You paid $1,234.56 to X.")
        )
        assertEquals(123456L, snapshotOf("mon4")?.amountCents)
    }

    @Test
    fun `an invalid token invalidates extraction even with valid siblings`() =
        runBlocking {
            capture.process(
                acct,
                fullMail(
                    "mon5",
                    "Has realizado un pago de 1'234,56 EUR a X. " +
                        "Comisión: 0,25 EUR."
                )
            )
            // The unreadable primary invalidates everything — the
            // valid small sibling NEVER stands in as the payment.
            assertNull(snapshotOf("mon5")?.amountCents)
        }

    @Test
    fun `malformed inputs yield unknown amount`() {
        assertNull(PaypalMailParser.parseAmountToCents("12,34,56"))
        assertNull(PaypalMailParser.parseAmountToCents("abc"))
        assertNull(PaypalMailParser.parseAmountToCents(""))
        assertEquals(123456L, PaypalMailParser.parseAmountToCents("1.234,56"))
        assertEquals(123456L, PaypalMailParser.parseAmountToCents("1,234.56"))
    }

    private suspend fun snapshotOf(msgId: String) =
        db.mailDao().identityByKey(key(msgId))?.snapshotJson?.let {
            com.google.gson.Gson().fromJson(
                it, PaypalMailParser.MailSnapshot::class.java
            )
        }

    // ---------- finding 4: backup unique-id validation ----------

    /** Minimal well-formed v8 document with the given mail table
     *  rows — literal JSON, no forgery of real exports. */
    private fun v8Doc(identities: String, proposals: String = "[]") = """{
        "version":8,"exportedAt":1700000000000,
        "categories":[{"id":1,"name":"C","icon":"i","colorHex":"#FFF"}],
        "rules":[],"expenses":[],"trips":[],"installments":[],
        "fxRates":[],"reconLinks":[],"reconVetoes":[],
        "dedupLinks":[],"dedupVetoes":[],"merchantAliases":[],
        "mailIdentities":""" + identities + """,
        "mailPlanProposals":""" + proposals + """,
        "notifReviewItems":[]
    }"""

    private val identityRow =
        """{"id":%d,"messageKey":"gmail:h:%s","accountHash":"h",""" +
            """"vetoedExpenseIds":"[]","status":"VETOED"}"""

    @Test
    fun `duplicate primary id in mail identities rejects before any write`() =
        runBlocking {
            val doc = v8Doc(
                "[" + identityRow.format(1, "m1") + "," +
                    identityRow.format(1, "m2") + "]"
            )
            val victim = expense(100, 1700000000000L)
            var hookRan = false
            val result = BackupManager.restore(db, doc) {
                hookRan = true; true
            }
            assertTrue(result is BackupManager.RestoreResult.Invalid)
            // The destructive hook NEVER ran and prior data is intact.
            assertTrue(!hookRan)
            assertTrue(db.expenseDao().getById(victim.id) != null)
        }

    @Test
    fun `duplicate primary id in plan proposals rejects the file`() = runBlocking {
        val proposalRow =
            """{"id":7,"messageKey":"gmail:h:p1","status":"PROPOSAL",""" +
                """"createdAt":1700000000000}"""
        val proposalRow2 =
            """{"id":7,"messageKey":"gmail:h:p2","status":"PROPOSAL",""" +
                """"createdAt":1700000000000}"""
        val doc = v8Doc("[]", "[$proposalRow,$proposalRow2]")
        val victim = expense(100, 1700000000000L)
        var hookRan = false
        val result = BackupManager.restore(db, doc) { hookRan = true; true }
        assertTrue(result is BackupManager.RestoreResult.Invalid)
        assertTrue(!hookRan)
        assertTrue(db.expenseDao().getById(victim.id) != null)
    }

    @Test
    fun `duplicate primary id in review items rejects the file`() = runBlocking {
        val itemRow =
            """{"id":3,"sbnKey":"k","postTime":1700000000000,""" +
                """"contentHash":1,"overlapCount":0,"status":"PENDING",""" +
                """"createdAt":1700000000000}"""
        val doc = v8Doc("[]").replace(
            """"notifReviewItems":[]""",
            """"notifReviewItems":[$itemRow,$itemRow]"""
        )
        assertTrue(
            BackupManager.restore(db, doc) is BackupManager.RestoreResult.Invalid
        )
    }

    @Test
    fun `well formed v8 with distinct ids restores fine`() = runBlocking {
        val doc = v8Doc("[" + identityRow.format(1, "m1") + "]")
        assertEquals(
            BackupManager.RestoreResult.Success,
            BackupManager.restore(db, doc)
        )
        assertEquals(1, db.mailDao().allIdentities().size)
    }

    // ---------- finding 5: materialise then re-attach ----------

    @Test
    fun `attach elsewhere absorbs a clean materialised expense`() = runBlocking {
        capture.process(acct, fullMail("mat1", directPayment))
        MailReconciliation.materialize(db, key("mat1"))
        assertEquals(1, db.expenseDao().getAll().size)
        val bank = expense(11588, 1700000000500L)
        assertEquals(2, db.expenseDao().getAll().size)
        assertEquals(
            MailReconciliation.OpResult.Done,
            MailReconciliation.attachTo(db, key("mat1"), bank.id)
        )
        // The materialised movement is gone — never a duplicate
        // orphan of the same payment; the bank row carries provenance.
        val all = db.expenseDao().getAll()
        assertEquals(1, all.size)
        assertEquals(bank.id, all.single().id)
        assertTrue(
            PaymentCapture.seenSourcesOf(all.single())
                .contains(PaymentCapture.GMAIL_PKG)
        )
        val identity = db.mailDao().identityByKey(key("mat1"))!!
        assertEquals(bank.id, identity.expenseId)
    }

    @Test
    fun `attach elsewhere refuses when the materialised expense has user data`() =
        runBlocking {
            capture.process(acct, fullMail("mat2", directPayment))
            MailReconciliation.materialize(db, key("mat2"))
            val materialized = db.expenseDao().getAll().single()
            // The user edited the materialised movement — absorbing it
            // would lose user data.
            db.expenseDao().update(materialized.copy(userEdited = true))
            val bank = expense(11588, 1700000000500L)
            assertEquals(
                MailReconciliation.OpResult.Rejected("materialized_conflict"),
                MailReconciliation.attachTo(db, key("mat2"), bank.id)
            )
            // Nothing changed at all: both rows intact, identity still
            // anchored to the materialised one.
            assertEquals(2, db.expenseDao().getAll().size)
            val identity = db.mailDao().identityByKey(key("mat2"))!!
            assertEquals(materialized.id, identity.expenseId)
            assertTrue(
                !PaymentCapture.seenSourcesOf(
                    db.expenseDao().getById(bank.id)!!
                ).contains(PaymentCapture.GMAIL_PKG)
            )
        }

    @Test
    fun `veto of the own materialised pair absorbs or conflicts equally`() =
        runBlocking {
            capture.process(acct, fullMail("mat3", directPayment))
            MailReconciliation.materialize(db, key("mat3"))
            val materialized = db.expenseDao().getAll().single()
            assertEquals(
                MailReconciliation.OpResult.Done,
                MailReconciliation.keepSeparate(db, key("mat3"), materialized.id)
            )
            // The repudiated materialisation is absorbed; the mail
            // persists anchorless with the veto recorded.
            assertTrue(db.expenseDao().getAll().isEmpty())
            val identity = db.mailDao().identityByKey(key("mat3"))!!
            assertNull(identity.expenseId)
        }

    @Test
    fun `repeated reattach after absorption is idempotent`() = runBlocking {
        capture.process(acct, fullMail("mat4", directPayment))
        MailReconciliation.materialize(db, key("mat4"))
        val bank = expense(11588, 1700000000500L)
        MailReconciliation.attachTo(db, key("mat4"), bank.id)
        assertEquals(
            MailReconciliation.OpResult.Done,
            MailReconciliation.attachTo(db, key("mat4"), bank.id)
        )
        assertEquals(1, db.expenseDao().getAll().size)
    }

    // ---------- finding 6: UPCOMING never chargeable ----------

    @Test
    fun `upcoming reminder is review evidence but never materialises`() =
        runBlocking {
            val r = capture.process(acct, fullMail("up1", upcomingReminder))
            assertEquals(GmailCapture.Result.ReviewItem, r)
            assertEquals(
                MailReconciliation.OpResult.Rejected("upcoming_not_chargeable"),
                MailReconciliation.materialize(db, key("up1"))
            )
            assertTrue(db.expenseDao().getAll().isEmpty())
        }

    @Test
    fun `performed payment still materialises after the upcoming guard`() =
        runBlocking {
            capture.process(acct, fullMail("up2", directPayment))
            assertEquals(
                MailReconciliation.OpResult.Done,
                MailReconciliation.materialize(db, key("up2"))
            )
            assertEquals(1, db.expenseDao().getAll().size)
        }
}
