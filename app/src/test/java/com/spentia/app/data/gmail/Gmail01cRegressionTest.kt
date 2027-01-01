package com.spentia.app.data.gmail

import androidx.room.Room
import org.robolectric.RuntimeEnvironment
import com.spentia.app.core.MailReconciliation
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CaptureEventEntity
import com.spentia.app.data.local.entity.CaptureOutcome
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.InstallmentStatus
import com.spentia.app.data.local.entity.MailIdentityEntity
import com.spentia.app.data.local.entity.MailPlanProposalEntity
import com.spentia.app.data.repository.BackupManager
import com.spentia.app.core.InstallmentPlans
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * GMAIL-01c: deterministic regressions over synthetic fixtures —
 * the design's acceptance-matrix cases at engine level. No real
 * mail, no real notification, no personal data.
 */
@RunWith(RobolectricTestRunner::class)
class Gmail01cRegressionTest {

    private lateinit var db: SpentIADatabase
    private lateinit var capture: GmailCapture
    private val acct = "accthash0123456789" // opaque fixture, never an email

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
        capture = GmailCapture(db)
        PaymentCapture.gmailApiConnectedProbe = { false }
        PaymentCapture.gmailAutoCaptureConsentedProbe = { false }
    }

    @After
    fun tearDown() {
        db.close()
        PaymentCapture.gmailApiConnectedProbe = { false }
        PaymentCapture.gmailAutoCaptureConsentedProbe = { false }
    }

    // ---------- fixtures ----------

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

    private val planWithBreakdown =
        "Tu plan de pago a plazos se ha completado.\n" +
            "Total: 115,89 EUR en 3 cuotas.\n" +
            "Cuota 1: 38,63 EUR el 15/02/2027\n" +
            "Cuota 2: 38,63 EUR el 15/03/2027\n" +
            "Cuota 3: 38,63 EUR el 15/04/2027\n" +
            "ID de transacción: REFPLAN12345"

    private val planNoBreakdown =
        "El pago de 133,81 EUR se ha completado. Paga en 3 plazos."

    private val loanApproval =
        "Tu solicitud de crédito ha sido aprobada por 500,00 EUR."

    private fun key(msgId: String) = GmailCapture.mailKey(acct, msgId)

    private suspend fun expense(
        cents: Long, pkg: String, ts: Long, raw: String? = null,
        payMethod: String? = null
    ): ExpenseEntity {
        val e = ExpenseEntity(
            amountCents = cents, currency = "EUR", merchant = "X",
            categoryId = null, sourcePackage = pkg, rawText = raw,
            timestamp = ts, type = ExpenseType.EXPENSE,
            payMethod = payMethod, seenSources = pkg
        )
        val id = db.expenseDao().insert(e)
        return e.copy(id = id)
    }

    // ---------- case 1: direct payment vs ambiguous plan ----------

    @Test
    fun `direct payment produces review item with zero financial effects`() =
        runBlocking {
            val r = capture.process(acct, fullMail("m1", directPayment))
            assertEquals(GmailCapture.Result.ReviewItem, r)
            val row = db.mailDao().identityByKey(key("m1"))!!
            assertNull(row.expenseId)
            assertEquals("[]", row.vetoedExpenseIds)
            assertNull(row.decidedAt)
            // CERO efectos financieros: ni gasto, ni cuota, ni plan.
            assertTrue(db.expenseDao().getAll().isEmpty())
            assertTrue(db.installmentDao().getPending().isEmpty())
        }

    @Test
    fun `ambiguous plan produces proposal never expense nor installments`() =
        runBlocking {
            val r = capture.process(acct, fullMail("m2", planWithBreakdown))
            assertEquals(GmailCapture.Result.Proposal, r)
            val p = db.mailDao().proposalByKey(key("m2"))!!
            assertEquals(MailPlanProposalEntity.PROPOSAL, p.status)
            assertEquals(11589L, p.totalCents)
            assertEquals(3, p.installmentsNo)
            assertEquals(3863L, p.installmentCents)
            assertTrue(db.expenseDao().getAll().isEmpty())
            assertTrue(db.installmentDao().getPending().isEmpty())
        }

    // ---------- case 2: plan without breakdown + confirmed without anchor ----------

    @Test
    fun `plan without breakdown is an informative proposal with null fields`() =
        runBlocking {
            capture.process(acct, fullMail("m3", planNoBreakdown))
            val p = db.mailDao().proposalByKey(key("m3"))!!
            assertEquals(MailPlanProposalEntity.PROPOSAL, p.status)
            // Nothing invented: no per-installment amount, no schedule.
            assertNull(p.installmentCents)
            assertTrue(db.expenseDao().getAll().isEmpty())
        }

    @Test
    fun `confirmed plan without anchor creates nothing`() = runBlocking {
        capture.process(acct, fullMail("m4", planWithBreakdown))
        assertEquals(
            MailReconciliation.OpResult.Done,
            MailReconciliation.confirmProposal(db, key("m4"))
        )
        val p = db.mailDao().proposalByKey(key("m4"))!!
        assertEquals(MailPlanProposalEntity.CONFIRMED, p.status)
        // Explicit confirmation alone creates ZERO installments and
        // zero past payments (design 4.2.1).
        assertTrue(db.installmentDao().getPending().isEmpty())
        assertTrue(db.expenseDao().getAll().isEmpty())
    }

    // ---------- case 3: installment vs same-amount independent purchase ----------

    @Test
    fun `independent purchase same amount never marks mail-plan installment PAID`() =
        runBlocking {
            // Plan anchored from a mail proposal (explicit user path).
            capture.process(acct, fullMail("m5", planWithBreakdown))
            MailReconciliation.confirmProposal(db, key("m5"))
            val anchor = expense(3863, "com.bank", 1700000000000L)
            assertEquals(
                MailReconciliation.OpResult.Done,
                MailReconciliation.anchorProposal(db, key("m5"), anchor.id)
            )
            val pending = db.installmentDao().getPending()
            assertTrue(pending.isNotEmpty())
            // An independent same-amount purchase arrives later, in
            // the installment window — it must NOT link by amount+date.
            val independent = expense(
                3863, "com.bank", pending.first().dueDate + 1000
            )
            val result = InstallmentPlans.linkIfMatches(db, independent)
            assertNull(result.installmentPlanId)
            assertTrue(
                db.installmentDao().getPending()
                    .all { it.status == InstallmentStatus.PENDING }
            )
        }

    // ---------- case 4: verifiable common reference + explicit confirmation ----------

    @Test
    fun `amount plus date plus paypal alone never auto-links - reference required`() =
        runBlocking {
            // Mail WITHOUT the reference that the bank carries.
            capture.process(
                acct,
                fullMail("m6", "Has realizado un pago de 50,00 EUR a TIENDA.")
            )
            val bank = expense(
                5000, "com.bank", 1700000000000L,
                raw = "cargo paypal ref OTRAREF987654", payMethod = "PayPal"
            )
            val suggestions = MailReconciliation.suggestAttachments(db)
            val s = suggestions.single { it.expenseId == bank.id }
            // Suggestion exists but is NEVER high confidence without
            // the operation correlator — and nothing linked itself.
            assertTrue(!s.highConfidence)
            assertNull(db.mailDao().identityByKey(key("m6"))!!.expenseId)
        }

    @Test
    fun `verifiable common reference yields high confidence suggestion`() =
        runBlocking {
            capture.process(acct, fullMail("m7", directPayment))
            val bank = expense(
                11588, "com.bank", 1700000000000L,
                raw = "cargo paypal REFUNO123456", payMethod = "PayPal"
            )
            val suggestions = MailReconciliation.suggestAttachments(db)
            val s = suggestions.single { it.expenseId == bank.id }
            assertTrue(s.hasReference)
            assertTrue(s.highConfidence)
            // Still zero automatic effect: the user confirms.
            assertNull(db.mailDao().identityByKey(key("m7"))!!.expenseId)
            assertEquals(
                MailReconciliation.OpResult.Done,
                MailReconciliation.attachTo(db, key("m7"), bank.id)
            )
            val row = db.mailDao().identityByKey(key("m7"))!!
            assertEquals(MailIdentityEntity.ATTACHED, row.status)
            assertEquals(bank.id, row.expenseId)
            assertTrue(
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(bank.id)!!)
                    .contains(PaymentCapture.GMAIL_PKG)
            )
        }

    // ---------- case 5: several mails for the same payment ----------

    @Test
    fun `several mails attach to the same expense without collision`() =
        runBlocking {
            capture.process(acct, fullMail("m8a", directPayment))
            capture.process(
                acct, fullMail("m8b", "Has realizado un pago de 115,88 EUR a COMERCIO UNO.")
            )
            val bank = expense(11588, "com.bank", 1700000000000L)
            MailReconciliation.attachTo(db, key("m8a"), bank.id)
            MailReconciliation.attachTo(db, key("m8b"), bank.id)
            assertEquals(
                2,
                db.mailDao().identitiesForExpense(bank.id)
                    .count { it.status == MailIdentityEntity.ATTACHED }
            )
            // Separating one never affects the other, and the gmail
            // provenance token survives while one anchor remains.
            MailReconciliation.keepSeparate(db, key("m8a"), bank.id)
            val surviving = db.mailDao().identityByKey(key("m8b"))!!
            assertEquals(MailIdentityEntity.ATTACHED, surviving.status)
            assertTrue(
                PaymentCapture.seenSourcesOf(db.expenseDao().getById(bank.id)!!)
                    .contains(PaymentCapture.GMAIL_PKG)
            )
        }

    // ---------- case 6: mail and notification in both orders ----------

    @Test
    fun `notification with api active never creates expense - mail first`() =
        runBlocking {
            PaymentCapture.gmailApiConnectedProbe = { true }
            capture.process(acct, fullMail("m9", directPayment))
            val r = PaymentCapture.process(
                db, PaymentCapture.GMAIL_PKG, "PayPal",
                "Has realizado un pago de 115,88 EUR a COMERCIO UNO",
                sbnKey = "sbn-m9", postTime = 1700000001000L
            )
            assertTrue(r is PaymentCapture.CaptureResult.Discarded)
            assertTrue(db.expenseDao().getAll().isEmpty())
        }

    @Test
    fun `notification with api active never creates expense - notification first`() =
        runBlocking {
            PaymentCapture.gmailApiConnectedProbe = { true }
            val r = PaymentCapture.process(
                db, PaymentCapture.GMAIL_PKG, "PayPal",
                "Has realizado un pago de 115,88 EUR a COMERCIO UNO",
                sbnKey = "sbn-m10", postTime = 1700000001000L
            )
            assertTrue(r is PaymentCapture.CaptureResult.Discarded)
            assertEquals(
                "gmail_api_active",
                (r as PaymentCapture.CaptureResult.Discarded).reason
            )
            capture.process(acct, fullMail("m10", directPayment))
            assertTrue(db.expenseDao().getAll().isEmpty())
            // A single review item — not duplicated by the pair.
            assertEquals(1, db.mailDao().allIdentities().size)
        }

    // ---------- case 7: disconnect, reconnect, late notification ----------

    @Test
    fun `late notification after disconnect falls in mandatory transition review`() =
        runBlocking {
            // API era: mail processed and confirmed into a movement.
            capture.process(acct, fullMail("m11", directPayment))
            MailReconciliation.materialize(db, key("m11"))
            assertEquals(1, db.expenseDao().getAll().size)
            // Disconnect (probe off) — mail_identities persist. A late
            // notification of the SAME payment arrives days later.
            val r = PaymentCapture.process(
                db, PaymentCapture.GMAIL_PKG, "PayPal",
                "Has realizado un pago de 115,88 EUR a COMERCIO UNO",
                sbnKey = "sbn-m11-late", postTime = 1700000000000L + 3 * 86_400_000L
            )
            assertTrue(r is PaymentCapture.CaptureResult.Discarded)
            assertTrue(
                (r as PaymentCapture.CaptureResult.Discarded)
                    .reason.startsWith("transition_review")
            )
            // NEVER a second expense — even days later (no time-based
            // recovery, design 4.5.1).
            assertEquals(1, db.expenseDao().getAll().size)
        }

    @Test
    fun `reconnect restores api-active policy for late notifications`() =
        runBlocking {
            capture.process(acct, fullMail("m11b", directPayment))
            // Disconnect → transition review.
            val duringDisconnect = PaymentCapture.process(
                db, PaymentCapture.GMAIL_PKG, "PayPal",
                "Has realizado un pago de 115,88 EUR a COMERCIO UNO",
                sbnKey = "sbn-disc", postTime = 1700000001000L
            )
            assertTrue(
                (duringDisconnect as PaymentCapture.CaptureResult.Discarded)
                    .reason.startsWith("transition_review")
            )
            // Reconnect → the API owns the channel again.
            PaymentCapture.gmailApiConnectedProbe = { true }
            val afterReconnect = PaymentCapture.process(
                db, PaymentCapture.GMAIL_PKG, "PayPal",
                "Has realizado un pago de 115,88 EUR a COMERCIO UNO",
                sbnKey = "sbn-reconn", postTime = 1700000002000L
            )
            assertEquals(
                "gmail_api_active",
                (afterReconnect as PaymentCapture.CaptureResult.Discarded)
                    .reason
            )
            assertTrue(db.expenseDao().getAll().isEmpty())
        }

    @Test
    fun `transition review applies even without any candidate`() = runBlocking {
            capture.process(acct, fullMail("m12", directPayment))
            // No expense at all in the database — the absence of
            // candidates does not prove a distinct payment.
            val r = PaymentCapture.process(
                db, PaymentCapture.GMAIL_PKG, "PayPal",
                "Has realizado un pago de 77,00 EUR a OTRO COMERCIO",
                sbnKey = "sbn-m12", postTime = 1700000001000L
            )
            assertTrue(r is PaymentCapture.CaptureResult.Discarded)
            assertTrue(db.expenseDao().getAll().isEmpty())
        }

    @Test
    fun `edited expense still detected through snapshot comparison`() =
        runBlocking {
            capture.process(acct, fullMail("m13", directPayment))
            MailReconciliation.materialize(db, key("m13"))
            val e = db.expenseDao().getAll().single()
            // User edits the movement afterwards — amount no longer
            // matches the mail.
            db.expenseDao().update(e.copy(amountCents = 99999, userEdited = true))
            val n = MailReconciliation.countOverlapCandidates(
                db, 11588, "EUR", 1700000000500L
            )
            assertEquals(1, n)
        }

    @Test
    fun `explicit consent re-enables automatic capture`() = runBlocking {
            capture.process(acct, fullMail("m14", directPayment))
            PaymentCapture.gmailAutoCaptureConsentedProbe = { true }
            val r = PaymentCapture.process(
                db, PaymentCapture.GMAIL_PKG, "PayPal",
                "Has realizado un pago de 55,00 EUR a COMERCIO NUEVO",
                sbnKey = "sbn-m14", postTime = 1700000001000L
            )
            // With the explicit consent the pre-API behaviour returns.
            assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        }

    // ---------- case 8: veto M-A preserved when authorizing M-B ----------

    @Test
    fun `veto of pair M-A survives authorizing M-B`() = runBlocking {
        capture.process(acct, fullMail("m15", directPayment))
        val a = expense(11588, "com.bank", 1700000000000L)
        val b = expense(11588, "com.paypal.android.p2pmobile", 1700000001000L)
        MailReconciliation.keepSeparate(db, key("m15"), a.id)
        assertEquals(
            MailReconciliation.OpResult.Done,
            MailReconciliation.attachTo(db, key("m15"), b.id)
        )
        val row = db.mailDao().identityByKey(key("m15"))!!
        assertEquals(MailIdentityEntity.ATTACHED, row.status)
        assertEquals(b.id, row.expenseId)
        // The veto to A is INTACT on the same UNIQUE row.
        assertTrue(MailReconciliation.vetoedIds(row).contains(a.id))
        // A never re-attaches: the veto is permanent per pair.
        assertEquals(
            MailReconciliation.OpResult.Rejected("pair_vetoed"),
            MailReconciliation.attachTo(db, key("m15"), a.id)
        )
        // And a re-read of the mail never resurrects anything.
        assertEquals(
            GmailCapture.Result.Replayed,
            capture.process(acct, fullMail("m15", directPayment))
        )
    }

    // ---------- case 9: backup v8 roundtrip + restore v7 ----------

    @Test
    fun `backup v8 roundtrip preserves mail decisions and flag`() = runBlocking {
        capture.process(acct, fullMail("m16", directPayment))
        capture.process(acct, fullMail("m17", planWithBreakdown))
        val a = expense(11588, "com.bank", 1700000000000L)
        MailReconciliation.keepSeparate(db, key("m16"), a.id)
        MailReconciliation.confirmProposal(db, key("m17"))
        BackupManager.gmailNotifConsentProvider = { true }
        var restoredFlag: Boolean? = null
        BackupManager.gmailNotifConsentRestorer = { restoredFlag = it }
        val json = (BackupManager.export(db) as BackupManager.ExportResult.Success).json

        // wipe + restore into a fresh database
        db.close()
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
        assertEquals(
            BackupManager.RestoreResult.Success,
            BackupManager.restore(db, json)
        )
        val row = db.mailDao().identityByKey(key("m16"))!!
        assertTrue(MailReconciliation.vetoedIds(row).contains(a.id))
        val p = db.mailDao().proposalByKey(key("m17"))!!
        assertEquals(MailPlanProposalEntity.CONFIRMED, p.status)
        assertEquals(true, restoredFlag)
        BackupManager.gmailNotifConsentProvider = { false }
        BackupManager.gmailNotifConsentRestorer = {}
    }

    @Test
    fun `restore v7 file succeeds with empty mail tables`() = runBlocking {
        val v7 = """{
            "version":7,"exportedAt":1700000000000,
            "categories":[{"id":1,"name":"C","icon":"i","colorHex":"#FFF"}],
            "rules":[],
            "expenses":[{"id":1,"amountCents":100,"currency":"EUR",
                "sourcePackage":"p","timestamp":1700000000000,"type":"EXPENSE"}],
            "trips":[],"installments":[],"fxRates":[],
            "reconLinks":[],"reconVetoes":[],
            "dedupLinks":[],"dedupVetoes":[],"merchantAliases":[]
        }"""
        assertEquals(
            BackupManager.RestoreResult.Success,
            BackupManager.restore(db, v7)
        )
        assertTrue(db.mailDao().allIdentities().isEmpty())
        assertTrue(db.mailDao().allProposals().isEmpty())
    }

    @Test
    fun `reimport of the same backup is idempotent`() = runBlocking {
        capture.process(acct, fullMail("m18", directPayment))
        val json = (BackupManager.export(db) as BackupManager.ExportResult.Success).json
        assertEquals(
            BackupManager.RestoreResult.Success,
            BackupManager.restore(db, json)
        )
        assertEquals(
            BackupManager.RestoreResult.Success,
            BackupManager.restore(db, json)
        )
        assertEquals(1, db.mailDao().allIdentities().size)
    }

    // ---------- case 11: OBSERVED reprocessing (01b upgrade) ----------

    @Test
    fun `observed rows from 01b never block reprocessing`() = runBlocking {
        // 01b observation ledger exactly as the observation mode wrote it.
        db.captureEventDao().insert(
            CaptureEventEntity(
                sourcePackage = GmailCapture.SOURCE_PACKAGE,
                sbnKey = "$acct:m19",
                postTime = 1700000000000L,
                contentHash = 0L,
                outcome = CaptureOutcome.OBSERVED,
                reason = GmailCapture.REASON_CONSISTENT
            )
        )
        // The scan reports it as pending reprocessing...
        assertEquals(listOf("m19"), capture.observedPendingReprocess(acct))
        // ...and process() does NOT treat the observed row as processed.
        val r = capture.process(acct, fullMail("m19", directPayment))
        assertEquals(GmailCapture.Result.ReviewItem, r)
        // After processing, the scan is clean.
        assertTrue(capture.observedPendingReprocess(acct).isEmpty())
        // And a second process is a proper replay.
        assertEquals(
            GmailCapture.Result.Replayed,
            capture.process(acct, fullMail("m19", directPayment))
        )
        assertEquals(1, db.mailDao().allIdentities().size)
    }

    // ---------- case 12: rollback, concurrency, zero financial effects ----------

    @Test
    fun `processing many mails leaves zero financial footprint`() = runBlocking {
        repeat(20) { i ->
            capture.process(acct, fullMail("mx$i", directPayment, 1700000000000L + i))
        }
        capture.process(acct, fullMail("mp1", planWithBreakdown))
        capture.process(acct, fullMail("ml1", loanApproval))
        assertTrue(db.expenseDao().getAll().isEmpty())
        assertTrue(db.installmentDao().getPending().isEmpty())
        assertEquals(20, db.mailDao().allIdentities().size)
        assertEquals(1, db.mailDao().allProposals().size)
        // Loan approval: bitácora DISCARDED, never a review item.
        assertTrue(
            db.captureEventDao().getAll().any {
                it.reason == GmailCapture.REASON_LOAN_APPROVAL &&
                    it.outcome == CaptureOutcome.DISCARDED
            }
        )
    }

    @Test
    fun `concurrent processing of the same message yields exactly one row`() =
        runBlocking {
            kotlinx.coroutines.coroutineScope {
                (1..8).map {
                    async(Dispatchers.IO) {
                        capture.process(acct, fullMail("mc", directPayment))
                    }
                }.forEach { it.await() }
            }
            assertEquals(1, db.mailDao().allIdentities().size)
        }

    @Test
    fun `double materialize is idempotent - never a second expense`() = runBlocking {
        capture.process(acct, fullMail("m20", directPayment))
        assertEquals(
            MailReconciliation.OpResult.Done,
            MailReconciliation.materialize(db, key("m20"))
        )
        assertEquals(
            MailReconciliation.OpResult.Done,
            MailReconciliation.materialize(db, key("m20"))
        )
        assertEquals(1, db.expenseDao().getAll().size)
        val e = db.expenseDao().getAll().single()
        assertEquals(key("m20"), e.externalId)
        assertEquals(11588L, e.amountCents)
    }

    @Test
    fun `anchor materializes only real schedule rows - never invented`() =
        runBlocking {
            capture.process(acct, fullMail("m21", planNoBreakdown))
            MailReconciliation.confirmProposal(db, key("m21"))
            val anchor = expense(4460, "com.bank", 1700000000000L)
            // A breakdown-less proposal has NO materializable schedule —
            // anchoring refuses honestly rather than inventing dates.
            val r = MailReconciliation.anchorProposal(db, key("m21"), anchor.id)
            assertTrue(r is MailReconciliation.OpResult.Rejected)
            assertTrue(db.installmentDao().getPending().isEmpty())
        }

    @Test
    fun `bank movement matching confirmed plan only proposes the anchor`() =
        runBlocking {
            capture.process(acct, fullMail("m23", planWithBreakdown))
            MailReconciliation.confirmProposal(db, key("m23"))
            // The first-installment-shaped bank charge arrives through
            // the normal capture path — it inserts its own movement
            // and only PROPOSES the anchor candidate.
            val r = PaymentCapture.process(
                db, "com.bank", "Banco",
                "Cargo de 38,63 EUR en cuenta",
                sbnKey = "sbn-bank-c1",
                postTime = 1802692800000L // 2027-02-15 12:00 UTC
            )
            assertTrue(r is PaymentCapture.CaptureResult.Inserted)
            val p = db.mailDao().proposalByKey(key("m23"))!!
            val inserted = db.expenseDao().getAll().single()
            assertEquals(inserted.id, p.candidateExpenseId)
            // PROPOSING is all it does: zero installments, zero links,
            // plan still merely CONFIRMED.
            assertEquals(MailPlanProposalEntity.CONFIRMED, p.status)
            assertTrue(db.installmentDao().getPending().isEmpty())
            assertNull(inserted.installmentPlanId)
        }

    @Test
    fun `anchored proposal persists user-confirmed evidence as data`() =
        runBlocking {
            capture.process(acct, fullMail("m22", planWithBreakdown))
            MailReconciliation.confirmProposal(db, key("m22"))
            val anchor = expense(3863, "com.bank", 1700000000000L)
            MailReconciliation.anchorProposal(db, key("m22"), anchor.id)
            val p = db.mailDao().proposalByKey(key("m22"))!!
            assertEquals(MailPlanProposalEntity.ANCHORED, p.status)
            assertEquals(
                MailPlanProposalEntity.EVIDENCE_USER_CONFIRMED,
                p.anchorEvidence
            )
            assertNotEquals(null, p.decidedAt)
            assertEquals(anchor.id, p.candidateExpenseId)
            // Real rows only: 2 and 3 (1 is the anchor) with the
            // extracted amounts/dates.
            val rows = db.installmentDao().getByPlan(anchor.id)
            assertEquals(2, rows.size)
            assertTrue(rows.all { it.status == InstallmentStatus.PENDING })
            assertTrue(rows.all { it.amountCents == 3863L })
        }
}
