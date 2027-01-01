package com.spentia.app.data.gmail

import androidx.room.Room
import com.spentia.app.core.MailReconciliation
import com.spentia.app.core.PaymentCapture
import com.spentia.app.core.TransitionReview
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.NotifReviewItemEntity
import com.spentia.app.data.repository.ExpenseRepository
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
 * GMAIL-01c audit round 2 regressions — the five focused findings:
 * invisible user edits (category/date) blocking absorption, UPCOMING
 * and PLAN_TOTAL notification evidence never chargeable, reverse
 * confirmation conflict, balance context never read as payment, and
 * durable notification identity that never collapses distinct
 * payments. Synthetic fixtures only.
 */
@RunWith(RobolectricTestRunner::class)
class Gmail01cAudit2RegressionTest {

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

    // ---------- finding 1: invisible user edits block absorption ----------

    @Test
    fun `category edit through the real repository blocks absorption`() =
        runBlocking {
            capture.process(acct, fullMail("ed1", directPayment))
            MailReconciliation.materialize(db, key("ed1"))
            val materialized = db.expenseDao().getAll().single()
            // The REAL user edit path: a category assignment does not
            // set userEdited (by design — category is not identity).
            val repo = ExpenseRepository(db.expenseDao(), db)
            repo.update(materialized.copy(categoryId = 7L))
            val edited = db.expenseDao().getById(materialized.id)!!
            assertEquals(7L, edited.categoryId)
            assertTrue(!edited.userEdited) // invisible to the flag
            val bank = expense(11588, 1700000000500L)
            assertEquals(
                MailReconciliation.OpResult.Rejected("materialized_conflict"),
                MailReconciliation.attachTo(db, key("ed1"), bank.id)
            )
            // Zero writes: both rows intact, anchor unmoved, the edit
            // itself untouched.
            assertEquals(2, db.expenseDao().getAll().size)
            assertEquals(7L, db.expenseDao().getById(materialized.id)!!.categoryId)
            assertEquals(
                materialized.id,
                db.mailDao().identityByKey(key("ed1"))!!.expenseId
            )
        }

    @Test
    fun `date edit through the real repository blocks absorption`() = runBlocking {
        capture.process(acct, fullMail("ed2", directPayment))
        MailReconciliation.materialize(db, key("ed2"))
        val materialized = db.expenseDao().getAll().single()
        val repo = ExpenseRepository(db.expenseDao(), db)
        val newTs = materialized.timestamp + 86_400_000L
        repo.update(materialized.copy(timestamp = newTs))
        val edited = db.expenseDao().getById(materialized.id)!!
        assertEquals(newTs, edited.timestamp)
        assertTrue(!edited.userEdited) // invisible to the flag
        val bank = expense(11588, 1700000000500L)
        assertEquals(
            MailReconciliation.OpResult.Rejected("materialized_conflict"),
            MailReconciliation.attachTo(db, key("ed2"), bank.id)
        )
        assertEquals(2, db.expenseDao().getAll().size)
        assertEquals(newTs, db.expenseDao().getById(materialized.id)!!.timestamp)
    }

    @Test
    fun `pristine materialised expense still absorbs cleanly`() = runBlocking {
        capture.process(acct, fullMail("ed3", directPayment))
        MailReconciliation.materialize(db, key("ed3"))
        val bank = expense(11588, 1700000000500L)
        assertEquals(
            MailReconciliation.OpResult.Done,
            MailReconciliation.attachTo(db, key("ed3"), bank.id)
        )
        assertEquals(1, db.expenseDao().getAll().size)
    }

    // ---------- finding 2: UPCOMING / PLAN_TOTAL never chargeable ----------

    private suspend fun insertReviewItem(
        text: String, sbnKey: String, postTime: Long, cents: Long,
        messageClass: String
    ): Long {
        val item = NotifReviewItemEntity(
            sbnKey = sbnKey,
            postTime = postTime,
            contentHash = text.hashCode().toLong(),
            amountCents = cents,
            currency = "EUR",
            merchant = "X",
            rawText = text,
            overlapCount = 0,
            messageClass = messageClass,
            status = NotifReviewItemEntity.PENDING,
            createdAt = System.currentTimeMillis()
        )
        db.mailDao().insertReviewItem(item)
        return db.mailDao().allReviewItems()
            .first { it.sbnKey == sbnKey && it.postTime == postTime }.id
    }

    @Test
    fun `upcoming review item never materialises as an expense`() = runBlocking {
        val id = insertReviewItem(
            "Tu próximo pago de 38,63 EUR está en camino.",
            "sbn-up", 1700000001000L, 3863, "UPCOMING"
        )
        assertEquals(
            TransitionReview.OpResult.Rejected("upcoming_not_chargeable"),
            TransitionReview.confirmDistinctPayment(db, id)
        )
        assertTrue(db.expenseDao().getAll().isEmpty())
        // Retry — same refusal, still zero effects.
        assertEquals(
            TransitionReview.OpResult.Rejected("upcoming_not_chargeable"),
            TransitionReview.confirmDistinctPayment(db, id)
        )
        assertTrue(db.expenseDao().getAll().isEmpty())
        assertEquals(
            NotifReviewItemEntity.PENDING,
            db.mailDao().reviewItemById(id)!!.status
        )
    }

    @Test
    fun `plan total review item never materialises as an expense`() = runBlocking {
        val id = insertReviewItem(
            "El pago de 133,81 EUR se ha completado.",
            "sbn-plan", 1700000001000L, 13381, "PLAN_TOTAL_AMBIGUOUS"
        )
        assertEquals(
            TransitionReview.OpResult.Rejected("plan_total_not_chargeable"),
            TransitionReview.confirmDistinctPayment(db, id)
        )
        assertTrue(db.expenseDao().getAll().isEmpty())
    }

    @Test
    fun `performed review item still materialises as control`() = runBlocking {
        // Full real capture path: the PERFORMED notification enters
        // the transition inbox carrying its classification evidence.
        capture.process(acct, fullMail("ctl1", directPayment))
        transitionNotification(
            "Has realizado un pago de 55,00 EUR a TIENDA DOS",
            "sbn-ctl", 1700000001500L
        )
        val item = db.mailDao().allReviewItems().single()
        assertEquals("PERFORMED", item.messageClass)
        assertEquals(
            TransitionReview.OpResult.Done,
            TransitionReview.confirmDistinctPayment(db, item.id)
        )
        assertEquals(1, db.expenseDao().getAll().size)
    }

    @Test
    fun `capture persists the classification evidence`() = runBlocking {
        capture.process(acct, fullMail("cls1", directPayment))
        transitionNotification(
            "Has realizado un pago de 55,00 EUR a TIENDA DOS",
            "sbn-cls", 1700000001500L
        )
        assertEquals(
            "PERFORMED",
            db.mailDao().allReviewItems().single().messageClass
        )
    }

    // ---------- finding 3: reverse confirmation conflict ----------

    @Test
    fun `confirm same after confirm distinct is explicit conflict with zero writes`() =
        runBlocking {
            capture.process(acct, fullMail("rev1", directPayment))
            transitionNotification(
                "Has realizado un pago de 55,00 EUR a TIENDA DOS",
                "sbn-rev", 1700000001500L
            )
            val item = db.mailDao().allReviewItems().single()
            // First decision: distinct payment — an expense is born.
            assertEquals(
                TransitionReview.OpResult.Done,
                TransitionReview.confirmDistinctPayment(db, item.id)
            )
            assertEquals(1, db.expenseDao().getAll().size)
            val materialized = db.expenseDao().getAll().single()
            // Reversing to "same payment" would orphan the materialised
            // expense as a duplicate — explicit conflict, zero writes.
            val bank = expense(5500, 1700000000000L)
            assertEquals(
                TransitionReview.OpResult.Rejected("already_confirmed_distinct"),
                TransitionReview.confirmSamePayment(db, item.id, bank.id)
            )
            // Nothing changed: materialised expense intact, item still
            // CONFIRMED_DISTINCT, bank carries no gmail provenance.
            assertEquals(2, db.expenseDao().getAll().size)
            val decided = db.mailDao().reviewItemById(item.id)!!
            assertEquals(NotifReviewItemEntity.CONFIRMED_DISTINCT, decided.status)
            assertEquals(materialized.id, decided.expenseId)
            assertTrue(
                !PaymentCapture.seenSourcesOf(db.expenseDao().getById(bank.id)!!)
                    .contains(PaymentCapture.GMAIL_PKG)
            )
            // Retry — same refusal, still zero writes.
            assertEquals(
                TransitionReview.OpResult.Rejected("already_confirmed_distinct"),
                TransitionReview.confirmSamePayment(db, item.id, bank.id)
            )
            assertEquals(2, db.expenseDao().getAll().size)
            // The original direction still confirms idempotently.
            assertEquals(
                TransitionReview.OpResult.Done,
                TransitionReview.confirmDistinctPayment(db, item.id)
            )
            assertEquals(2, db.expenseDao().getAll().size)
        }

    // ---------- finding 4: balance context never a payment ----------

    private suspend fun snapshotOf(msgId: String) =
        db.mailDao().identityByKey(key(msgId))?.snapshotJson?.let {
            com.google.gson.Gson().fromJson(
                it, PaypalMailParser.MailSnapshot::class.java
            )
        }

    @Test
    fun `balance alone produces unknown amount`() = runBlocking {
        capture.process(
            acct, fullMail("bal1", "Has realizado un pago. Saldo 900,00 EUR")
        )
        assertNull(snapshotOf("bal1")?.amountCents)
    }

    @Test
    fun `payment followed by balance reads only the payment`() = runBlocking {
        capture.process(
            acct,
            fullMail(
                "bal2",
                "Has realizado un pago de 10,00 EUR a X. Saldo: 900,00 EUR"
            )
        )
        assertEquals(1000L, snapshotOf("bal2")?.amountCents)
    }

    @Test
    fun `parenthesised balance produces unknown amount`() = runBlocking {
        capture.process(
            acct, fullMail("bal3", "Has realizado un pago. (Saldo 900,00 EUR)")
        )
        assertNull(snapshotOf("bal3")?.amountCents)
        capture.process(
            acct,
            fullMail(
                "bal4",
                "Has realizado un pago de 10,00 EUR a X (saldo disponible 900,00 EUR)"
            )
        )
        assertEquals(1000L, snapshotOf("bal4")?.amountCents)
    }

    @Test
    fun `english balance wording is equally informational`() = runBlocking {
        capture.process(
            acct, fullMail("bal5", "You sent a payment. Balance: 900.00 EUR")
        )
        assertNull(snapshotOf("bal5")?.amountCents)
    }

    // ---------- finding 5: distinct payments never collapse ----------

    @Test
    fun `identical content with new postTime is a distinct review item`() =
        runBlocking {
            capture.process(acct, fullMail("dp1", directPayment))
            val text = "Has realizado un pago de 55,00 EUR a TIENDA DOS"
            transitionNotification(text, "sbn-dp", 1700000001000L)
            // Android reused the key; a DIFFERENT payment of the same
            // amount to the same merchant produces identical text —
            // it must survive as its own review item.
            transitionNotification(text, "sbn-dp", 1700000099000L)
            assertEquals(2, db.mailDao().allReviewItems().size)
        }

    @Test
    fun `exact redelivery same postTime still dedupes`() = runBlocking {
        capture.process(acct, fullMail("dp2", directPayment))
        val text = "Has realizado un pago de 55,00 EUR a TIENDA DOS"
        transitionNotification(text, "sbn-dd", 1700000001000L)
        transitionNotification(text, "sbn-dd", 1700000001000L)
        assertEquals(1, db.mailDao().allReviewItems().size)
    }

    @Test
    fun `decided item does not block a new identical payment`() = runBlocking {
        capture.process(acct, fullMail("dp3", directPayment))
        val text = "Has realizado un pago de 55,00 EUR a TIENDA DOS"
        transitionNotification(text, "sbn-dc", 1700000001000L)
        val first = db.mailDao().allReviewItems().single()
        // The user decides the first one…
        assertEquals(
            TransitionReview.OpResult.Done,
            TransitionReview.confirmDistinctPayment(db, first.id)
        )
        // …and a NEW payment with identical content arrives later —
        // the prior decision must not swallow it.
        transitionNotification(text, "sbn-dc", 1700000999000L)
        val items = db.mailDao().allReviewItems()
        assertEquals(2, items.size)
        val pending = items.first { it.id != first.id }
        assertEquals(NotifReviewItemEntity.PENDING, pending.status)
        // And the user can capture it independently.
        assertEquals(
            TransitionReview.OpResult.Done,
            TransitionReview.confirmDistinctPayment(db, pending.id)
        )
        assertEquals(2, db.expenseDao().getAll().size)
    }
}
