package com.spentia.app.data.gmail

import androidx.room.Room
import com.spentia.app.core.InstallmentPlans
import com.spentia.app.core.MailReconciliation
import com.spentia.app.core.PaymentCapture
import com.spentia.app.core.TransitionReview
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.InstallmentStatus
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
 * GMAIL-01c audit round 3 regressions — the three focused findings:
 * movement classification of notification evidence (refunds never
 * become expenses, pending requests never materialise), full gmail
 * provenance coverage in the installment guards (including
 * notif-materialised movements), and shared provenance preservation
 * when evidence is reassigned in either order. Synthetic fixtures.
 */
@RunWith(RobolectricTestRunner::class)
class Gmail01cAudit3RegressionTest {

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

    private fun key(msgId: String) = GmailCapture.mailKey(acct, msgId)

    private suspend fun expense(
        cents: Long, pkg: String = "com.bank", ts: Long = 1700000000000L
    ): ExpenseEntity {
        val e = ExpenseEntity(
            amountCents = cents, currency = "EUR", merchant = "X",
            categoryId = null, sourcePackage = pkg, rawText = null,
            timestamp = ts, type = ExpenseType.EXPENSE, seenSources = pkg
        )
        return e.copy(id = db.expenseDao().insert(e))
    }

    private suspend fun transitionNotification(
        text: String, sbnKey: String, postTime: Long
    ) = PaymentCapture.process(
        db, PaymentCapture.GMAIL_PKG, "PayPal", text,
        sbnKey = sbnKey, postTime = postTime
    )

    /** Routes a notification through the REAL capture path in
     *  transition mode and returns its inbox item. */
    private suspend fun captureInboxItem(
        seedMailId: String, text: String, sbnKey: String, postTime: Long
    ): com.spentia.app.data.local.entity.NotifReviewItemEntity {
        if (db.mailDao().identityCount() == 0L) {
            capture.process(acct, fullMail(seedMailId, directPayment))
        }
        transitionNotification(text, sbnKey, postTime)
        return db.mailDao().allReviewItems()
            .first { it.sbnKey == sbnKey && it.postTime == postTime }
    }

    // ---------- finding 1: movement classification of the evidence ----------

    @Test
    fun `credited refund materialises as REFUND never as expense`() = runBlocking {
        val item = captureInboxItem(
            "rf0", "Te hemos devuelto 30,00 EUR de COMERCIO UNO.",
            "sbn-rf1", 1700000001500L
        )
        assertEquals(
            TransitionReview.OpResult.Done,
            TransitionReview.confirmDistinctPayment(db, item.id)
        )
        val e = db.expenseDao().getAll().single()
        // The refund reduces spending — it is NEVER an expense.
        assertEquals(ExpenseType.REFUND, e.type)
        assertEquals(3000L, e.amountCents)
    }

    @Test
    fun `pending refund request never materialises at all`() = runBlocking {
        val item = captureInboxItem(
            "rf1", "Hemos recibido tu solicitud de devolución de 30,00 EUR.",
            "sbn-rf2", 1700000001500L
        )
        assertEquals(
            TransitionReview.OpResult.Rejected("pending_refund_not_chargeable"),
            TransitionReview.confirmDistinctPayment(db, item.id)
        )
        assertTrue(db.expenseDao().getAll().isEmpty())
        // Retry — same refusal, still zero movements.
        assertEquals(
            TransitionReview.OpResult.Rejected("pending_refund_not_chargeable"),
            TransitionReview.confirmDistinctPayment(db, item.id)
        )
        assertTrue(db.expenseDao().getAll().isEmpty())
    }

    @Test
    fun `performed payment control still materialises as EXPENSE`() = runBlocking {
        val item = captureInboxItem(
            "rf2", "Has realizado un pago de 55,00 EUR a TIENDA DOS",
            "sbn-rf3", 1700000001500L
        )
        assertEquals(
            TransitionReview.OpResult.Done,
            TransitionReview.confirmDistinctPayment(db, item.id)
        )
        assertEquals(ExpenseType.EXPENSE, db.expenseDao().getAll().single().type)
    }

    // ---------- finding 2: full gmail provenance in installment guards ----------

    /** Materialises a notification into an expense through the real
     *  capture+confirmation path and returns the expense row. */
    private suspend fun materializeNotifExpense(
        seedMailId: String, text: String, sbnKey: String, postTime: Long
    ): ExpenseEntity {
        val item = captureInboxItem(seedMailId, text, sbnKey, postTime)
        assertEquals(
            TransitionReview.OpResult.Done,
            TransitionReview.confirmDistinctPayment(db, item.id)
        )
        return db.expenseDao().getAll()
            .first { it.externalId?.startsWith("notif:") == true }
    }

    @Test
    fun `notif materialised movement carries gmail provenance`() = runBlocking {
        val e = materializeNotifExpense(
            "pv0", "Has realizado un pago de 55,00 EUR a TIENDA DOS",
            "sbn-pv1", 1700000001500L
        )
        assertTrue(MailReconciliation.hasGmailProvenance(db, e))
    }

    @Test
    fun `linkIfMatches never marks PAID a notif materialised charge by amount and date`() =
        runBlocking {
            // Bank-born plan with pending installments.
            val anchor = expense(3863, "com.bank", 1700000000000L)
            db.expenseDao().update(
                anchor.copy(installmentNo = 1, installmentTotal = 3)
            )
            InstallmentPlans.openPlan(db, db.expenseDao().getById(anchor.id)!!)
            val pending = db.installmentDao().getPending()
            assertTrue(pending.isNotEmpty())
            // A notification-materialised charge of the exact amount
            // inside the installment window — amount+date fit perfectly.
            val notifExpense = materializeNotifExpense(
                "pv1", "Has realizado un pago de 38,63 EUR a TIENDA",
                "sbn-pv2", pending.first().dueDate + 1000
            )
            assertEquals(3863L, notifExpense.amountCents)
            val result = InstallmentPlans.linkIfMatches(db, notifExpense)
            assertNull(result.installmentPlanId)
            assertTrue(
                db.installmentDao().getPending()
                    .all { it.status == InstallmentStatus.PENDING }
            )
        }

    @Test
    fun `backfillPast never marks PAID a notif materialised charge by amount and date`() =
        runBlocking {
            val now = System.currentTimeMillis()
            // The notification-materialised charge already exists in
            // history, dated ~45 days ago.
            val notifTs = now - 45L * 86_400_000L
            materializeNotifExpense(
                "pv2", "Has realizado un pago de 38,63 EUR a TIENDA",
                "sbn-pv3", notifTs
            )
            // The user now marks an OLD bank charge (~75 days ago) as
            // installment 1 of 3 — backfillPast scans history for the
            // past-due installments and the gmail charge fits by
            // amount+date. It must NEVER link without evidence.
            val anchorTs = now - 75L * 86_400_000L
            val anchor = expense(3863, "com.bank", anchorTs)
            db.expenseDao().update(
                anchor.copy(installmentNo = 1, installmentTotal = 3)
            )
            InstallmentPlans.openPlan(db, db.expenseDao().getById(anchor.id)!!)
            val rows = db.installmentDao().getPending() +
                db.installmentDao().getByPlan(anchor.id)
            assertTrue(
                db.installmentDao().getByPlan(anchor.id)
                    .all { it.status == InstallmentStatus.PENDING }
            )
            // The gmail charge is still its own movement, unlinked.
            val notifRow = db.expenseDao().getAll()
                .first { it.externalId?.startsWith("notif:") == true }
            assertNull(notifRow.installmentPlanId)
        }

    // ---------- finding 3: shared provenance preservation ----------

    private fun gmailTokenPresent(expenseId: Long): Boolean = runBlocking {
        PaymentCapture.seenSourcesOf(db.expenseDao().getById(expenseId)!!)
            .contains(PaymentCapture.GMAIL_PKG)
    }

    @Test
    fun `moving a notification keeps token while a mail stays attached`() =
        runBlocking {
            capture.process(acct, fullMail("sp1", directPayment))
            val a = expense(11588)
            val b = expense(11588, ts = 1700000001000L)
            // Mail attached to A, notification confirmed-same to A.
            assertEquals(
                MailReconciliation.OpResult.Done,
                MailReconciliation.attachTo(db, key("sp1"), a.id)
            )
            val item = captureInboxItem(
                "sp1x", "Has realizado un pago de 115,88 EUR a COMERCIO UNO.",
                "sbn-sp1", 1700000001500L
            )
            assertEquals(
                TransitionReview.OpResult.Done,
                TransitionReview.confirmSamePayment(db, item.id, a.id)
            )
            assertTrue(gmailTokenPresent(a.id))
            // The notification moves to B — the mail still legitimises
            // the token on A, so it MUST stay.
            assertEquals(
                TransitionReview.OpResult.Done,
                TransitionReview.confirmSamePayment(db, item.id, b.id)
            )
            assertTrue(gmailTokenPresent(a.id))
            assertTrue(gmailTokenPresent(b.id))
        }

    @Test
    fun `detaching a mail keeps token while a notification stays confirmed`() =
        runBlocking {
            capture.process(acct, fullMail("sp2", directPayment))
            val a = expense(11588)
            val c = expense(11588, ts = 1700000002000L)
            val item = captureInboxItem(
                "sp2x", "Has realizado un pago de 115,88 EUR a COMERCIO UNO.",
                "sbn-sp2", 1700000001500L
            )
            assertEquals(
                TransitionReview.OpResult.Done,
                TransitionReview.confirmSamePayment(db, item.id, a.id)
            )
            assertEquals(
                MailReconciliation.OpResult.Done,
                MailReconciliation.attachTo(db, key("sp2"), a.id)
            )
            assertTrue(gmailTokenPresent(a.id))
            // The mail moves elsewhere — the confirmed notification
            // still legitimises the token on A.
            assertEquals(
                MailReconciliation.OpResult.Done,
                MailReconciliation.attachTo(db, key("sp2"), c.id)
            )
            assertTrue(gmailTokenPresent(a.id))
            assertTrue(gmailTokenPresent(c.id))
        }

    @Test
    fun `both orders - token strips only when the last evidence leaves`() =
        runBlocking {
            capture.process(acct, fullMail("sp3", directPayment))
            val a = expense(11588)
            val b = expense(11588, ts = 1700000001000L)
            val c = expense(11588, ts = 1700000002000L)
            val item = captureInboxItem(
                "sp3x", "Has realizado un pago de 115,88 EUR a COMERCIO UNO.",
                "sbn-sp3", 1700000001500L
            )
            TransitionReview.confirmSamePayment(db, item.id, a.id)
            MailReconciliation.attachTo(db, key("sp3"), a.id)
            // Order 1: mail leaves first — token stays (notification).
            MailReconciliation.attachTo(db, key("sp3"), c.id)
            assertTrue(gmailTokenPresent(a.id))
            // Then the notification leaves — nothing remains, strip.
            TransitionReview.confirmSamePayment(db, item.id, b.id)
            assertTrue(!gmailTokenPresent(a.id))
            assertTrue(gmailTokenPresent(b.id))
        }

    @Test
    fun `moving the only evidence strips the token`() = runBlocking {
        capture.process(acct, fullMail("sp4", directPayment))
        val a = expense(11588)
        val b = expense(11588, ts = 1700000001000L)
        val item = captureInboxItem(
            "sp4x", "Has realizado un pago de 115,88 EUR a COMERCIO UNO.",
            "sbn-sp4", 1700000001500L
        )
        TransitionReview.confirmSamePayment(db, item.id, a.id)
        assertTrue(gmailTokenPresent(a.id))
        TransitionReview.confirmSamePayment(db, item.id, b.id)
        assertTrue(!gmailTokenPresent(a.id))
        assertTrue(gmailTokenPresent(b.id))
    }

    @Test
    fun `veto detaching keeps token while a notification stays confirmed`() =
        runBlocking {
            capture.process(acct, fullMail("sp5", directPayment))
            val a = expense(11588)
            val item = captureInboxItem(
                "sp5x", "Has realizado un pago de 115,88 EUR a COMERCIO UNO.",
                "sbn-sp5", 1700000001500L
            )
            TransitionReview.confirmSamePayment(db, item.id, a.id)
            MailReconciliation.attachTo(db, key("sp5"), a.id)
            // keepSeparate vetoes the mail pair — the anchor drops,
            // but the confirmed notification keeps the token.
            assertEquals(
                MailReconciliation.OpResult.Done,
                MailReconciliation.keepSeparate(db, key("sp5"), a.id)
            )
            assertTrue(gmailTokenPresent(a.id))
        }
}
