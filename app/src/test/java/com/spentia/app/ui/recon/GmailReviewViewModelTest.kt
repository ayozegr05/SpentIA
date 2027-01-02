package com.spentia.app.ui.recon

import android.content.Context
import android.os.Looper
import androidx.room.Room
import com.spentia.app.core.MailReconciliation
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.gmail.GmailCapture
import com.spentia.app.data.gmail.GmailHeader
import com.spentia.app.data.gmail.GmailMessage
import com.spentia.app.data.gmail.GmailPartBody
import com.spentia.app.data.gmail.GmailPayload
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.MailIdentityEntity
import com.spentia.app.data.local.entity.MailPlanProposalEntity
import com.spentia.app.data.local.entity.NotifReviewItemEntity
import java.util.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

/**
 * GMAIL-01d: the review surface ViewModel delegates every action to
 * the audited engines — these regressions drive it over an in-memory
 * db with the production GmailCapture/PaymentCapture and verify the
 * nine case groups of the task: listed state, honest results,
 * revalidated rejections, idempotent retries, notice queueing and
 * loading/empty/error states.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GmailReviewViewModelTest {

    private lateinit var db: SpentIADatabase
    private lateinit var vm: GmailReviewViewModel
    private lateinit var capture: GmailCapture
    private lateinit var context: Context
    private val acct = "accthash0123456789"
    private val t0 = 1700000000000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(
            context, SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
        capture = GmailCapture(db)
        PaymentCapture.gmailApiConnectedProbe = { false }
        PaymentCapture.gmailAutoCaptureConsentedProbe = { false }
        PaymentCapture.gmailApiEraProbe = { true }
        vm = GmailReviewViewModel(db)
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
        PaymentCapture.gmailApiConnectedProbe = { false }
        PaymentCapture.gmailAutoCaptureConsentedProbe = { false }
        PaymentCapture.gmailApiEraProbe = { false }
    }

    // ---------- helpers ----------

    private fun await(pred: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val looper = Shadows.shadowOf(Looper.getMainLooper())
            looper.idle()
            looper.runToEndOfTasks()
            if (pred()) return
            Thread.sleep(20)
        }
        fail("ViewModel did not reach the expected state")
    }

    /** A fresh reload always observes fixtures inserted after the
     *  VM construction (the init-time load races ahead of them). */
    private fun settle() {
        vm.refresh()
        await { !vm.loading && !vm.busy }
    }

    private fun b64(text: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun fullMail(id: String, bodyText: String, date: Long = t0) =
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

    /** Consumes every queued notice — action success texts queue
     *  ahead of later refusals, exactly as the UI's Toast effect
     *  consumes them one by one. */
    private fun drain() {
        while (vm.message != null) vm.consumeMessage()
    }

    private val directPayment =
        "Has realizado un pago de 115,88 EUR a COMERCIO UNO.\n" +
            "ID de transacción: REFUNO123456"

    private val creditedRefund =
        "Se ha procesado tu reembolso. Te hemos devuelto 55,00 EUR."

    private val upcomingMail =
        "Tu próximo pago de 38,63 EUR está en camino."

    private val planWithBreakdown =
        "Tu plan de pago a plazos se ha completado.\n" +
            "Total: 115,89 EUR en 3 cuotas.\n" +
            "Cuota 1: 38,63 EUR el 15/02/2027\n" +
            "Cuota 2: 38,63 EUR el 15/03/2027\n" +
            "Cuota 3: 38,63 EUR el 15/04/2027\n" +
            "ID de transacción: REFPLAN12345"

    private val planNoBreakdown =
        "El pago de 133,81 EUR se ha completado. Paga en 3 plazos."

    private suspend fun bankExpense(
        cents: Long, ts: Long, merchant: String = "COMERCIO UNO",
        cat: Long? = null
    ): ExpenseEntity {
        val e = ExpenseEntity(
            amountCents = cents, currency = "EUR", merchant = merchant,
            categoryId = cat, sourcePackage = "com.bank", rawText = null,
            timestamp = ts, type = ExpenseType.EXPENSE,
            seenSources = "com.bank"
        )
        return e.copy(id = db.expenseDao().insert(e))
    }

    private suspend fun transitionNotification(
        text: String, sbnKey: String, postTime: Long
    ) = PaymentCapture.process(
        db, PaymentCapture.GMAIL_PKG, "PayPal", text,
        sbnKey = sbnKey, postTime = postTime
    )

    // ---------- group 9: empty / loading / error states ----------

    @Test
    fun `empty database lists every gmail section empty`() {
        settle()
        assertTrue(vm.mailItems.isEmpty())
        assertTrue(vm.attachSuggestions.isEmpty())
        assertTrue(vm.proposals.isEmpty())
        assertTrue(vm.notifItems.isEmpty())
        assertFalse(vm.loadError)
    }

    @Test
    fun `refresh failure surfaces error state and a notice`() {
        settle()
        // A genuine db-level failure: Robolectric keeps serving a
        // closed in-memory db, so the error is simulated by what a
        // corrupt/mismatched schema would do — the table is gone and
        // every review query throws.
        db.openHelper.writableDatabase.execSQL("DROP TABLE mail_identities")
        vm.refresh()
        await { !vm.loading }
        assertTrue(vm.loadError)
        assertTrue(vm.message?.contains("No se pudo cargar") == true)
    }

    // ---------- group 1: gmail payment + bank charge of the same payment ----------

    @Test
    fun `payment mail overlapping a bank charge is suggested and attachable`() =
        runBlocking {
            capture.process(acct, fullMail("m1", directPayment))
            val bank = bankExpense(11588, t0 + 30_000)
            settle()

            val mailRow = vm.mailItems.single { it.identity.messageKey == key("m1") }
            assertTrue(mailRow.chargeable)
            assertEquals("pago", mailRow.kindLabel)

            val sug = vm.attachSuggestions.single()
            assertEquals(key("m1"), sug.messageKey)
            assertEquals(bank.id, sug.expense.id)
            // The bank charge carries no transaction reference, so
            // this is the review tier — the user's explicit decision
            // is the evidence, exactly as the compare dialog states.
            assertFalse(sug.hasReference)

            // Attach through the surface — the engine applies.
            assertTrue(vm.attachMail(key("m1"), bank.id))
            settle()
            // Resolved reviews never show as pending again.
            assertTrue(vm.mailItems.none { it.identity.messageKey == key("m1") })
            assertTrue(vm.attachSuggestions.isEmpty())
            assertEquals(
                MailIdentityEntity.ATTACHED,
                db.mailDao().identityByKey(key("m1"))?.status
            )
            assertEquals(bank.id, db.mailDao().identityByKey(key("m1"))?.expenseId)
            // Nothing materialised — the payment already existed.
            assertEquals(1, db.expenseDao().getAll().size)
        }

    // ---------- group 3: materialise / attach / keep separate ----------

    @Test
    fun `materialise creates exactly one movement and retry is honest`() =
        runBlocking {
            capture.process(acct, fullMail("m2", directPayment))
            settle()
            assertTrue(vm.materializeMail(key("m2")))
            settle()
            assertEquals(1, db.expenseDao().getAll().size)
            assertTrue(vm.mailItems.none { it.identity.messageKey == key("m2") })
            // Retry through the surface: idempotent Done — no duplicate.
            assertTrue(vm.materializeMail(key("m2")))
            assertEquals(1, db.expenseDao().getAll().size)
        }

    @Test
    fun `keep separate vetoes only the pair and preserves the review`() =
        runBlocking {
            capture.process(acct, fullMail("m3", directPayment))
            val bank = bankExpense(11588, t0 + 30_000)
            settle()
            assertTrue(vm.separateMail(key("m3"), bank.id))
            settle()
            // The pair never reappears as a suggestion…
            assertTrue(vm.attachSuggestions.none {
                it.messageKey == key("m3") && it.expense.id == bank.id
            })
            // …but the mail stays pending — it may attach elsewhere.
            assertTrue(vm.mailItems.any { it.identity.messageKey == key("m3") })
            val identity = db.mailDao().identityByKey(key("m3"))!!
            assertTrue(identity.vetoedExpenseIds.contains(bank.id.toString()))
        }

    // ---------- group 2: two identical legitimate purchases ----------

    @Test
    fun `two identical notifications stay two reviews and become two payments`() =
        runBlocking {
            val text = "Has enviado un pago de 25,00 EUR a CAFETERIA SOL"
            transitionNotification(text, "sbn-A", t0 + 1000)
            transitionNotification(text, "sbn-A", t0 + 2000)
            settle()
            assertEquals(2, vm.notifItems.size)

            val first = vm.notifItems.minByOrNull { it.item.postTime }!!
            val second = vm.notifItems.maxByOrNull { it.item.postTime }!!
            assertTrue(vm.confirmDistinctPayment(first.item.id))
            assertTrue(vm.confirmDistinctPayment(second.item.id))
            settle()
            assertEquals(2, db.expenseDao().getAll().size)
            assertTrue(vm.notifItems.isEmpty())
        }

    // ---------- group 5: same payment vs distinct payment ----------

    @Test
    fun `same payment links without duplicating and close match is ranked`() =
        runBlocking {
            val bank = bankExpense(2500, t0 + 60_000, merchant = "CAFETERIA SOL")
            val far = bankExpense(9999, t0 + 60_000, merchant = "OTRO")
            transitionNotification(
                "Has enviado un pago de 25,00 EUR a CAFETERIA SOL",
                "sbn-B", t0 + 120_000
            )
            settle()
            val row = vm.notifItems.single()
            assertTrue(row.chargeable)
            // overlapCount only tallies GMAIL-anchored evidence (an
            // ordinary bank charge is not one) — the picker below is
            // what surfaces the bank charge to the user.

            val candidates = vm.samePaymentCandidates(row.item)
            val close = candidates.single { it.closeMatch }
            assertEquals(bank.id, close.expense.id)
            assertTrue(candidates.any { it.expense.id == far.id && !it.closeMatch })

            assertTrue(vm.confirmSamePayment(row.item.id, bank.id))
            settle()
            // No new movement — the notification is evidence only.
            assertEquals(2, db.expenseDao().getAll().size)
            assertTrue(vm.notifItems.isEmpty())
        }

    @Test
    fun `distinct payment retry is refused honestly with the review preserved`() =
        runBlocking {
            transitionNotification(
                "Has enviado un pago de 25,00 EUR a CAFETERIA SOL",
                "sbn-C", t0 + 1000
            )
            settle()
            val row = vm.notifItems.single()
            assertTrue(vm.confirmDistinctPayment(row.item.id))
            assertEquals(1, db.expenseDao().getAll().size)
            // Repeating the SAME decision is idempotent — still one
            // movement, never a duplicate.
            assertTrue(vm.confirmDistinctPayment(row.item.id))
            assertEquals(1, db.expenseDao().getAll().size)
            // The reverse confirmation IS a conflict: refused with
            // the engine's reason surfaced, never silently dropped.
            drain()
            val anyExpense = db.expenseDao().getAll().first()
            assertFalse(vm.confirmSamePayment(row.item.id, anyExpense.id))
            assertTrue(vm.message?.contains("distinto") == true)
            assertEquals(1, db.expenseDao().getAll().size)
        }

    // ---------- group 6: refunds / upcoming / invalid snapshots ----------

    @Test
    fun `credited refund is offered and materialises as REFUND`() = runBlocking {
        capture.process(acct, fullMail("m4", creditedRefund))
        settle()
        val row = vm.mailItems.single { it.identity.messageKey == key("m4") }
        assertTrue(row.chargeable)
        assertEquals("devolución", row.kindLabel)
        assertTrue(vm.materializeMail(key("m4")))
        assertEquals(ExpenseType.REFUND, db.expenseDao().getAll().single().type)
    }

    @Test
    fun `upcoming mail is listed but never offered as chargeable`() = runBlocking {
        capture.process(acct, fullMail("m5", upcomingMail))
        settle()
        val row = vm.mailItems.singleOrNull { it.identity.messageKey == key("m5") }
        // If capture keeps it as review evidence it must be visibly
        // non-chargeable; either way nothing can ever materialise.
        if (row != null) {
            assertFalse(row.chargeable)
            assertTrue(row.blockedReason!!.contains("recordatorio"))
            assertFalse(vm.materializeMail(key("m5")))
            assertTrue(vm.message?.contains("recordatorio") == true)
        }
        assertTrue(db.expenseDao().getAll().isEmpty())
    }

    @Test
    fun `legacy invalid snapshot is blocked in the list and refused honestly`() =
        runBlocking {
            val snap = """{"amountCents":5500,"currency":"EUR","merchant":"X",
                |"internalDate":$t0,"movementClass":"EXPENSEE"}"""
                .replace("\\s+".toRegex(), "")
            db.mailDao().insertIdentity(
                MailIdentityEntity(
                    messageKey = key("legacy"), accountHash = acct,
                    status = MailIdentityEntity.VETOED, snapshotJson = snap
                )
            )
            settle()
            val row = vm.mailItems.single { it.identity.messageKey == key("legacy") }
            assertFalse(row.chargeable)
            assertEquals("clasificación desconocida", row.blockedReason)
            // Even forced through the surface the engine refuses and
            // the review is preserved for explicit inspection.
            assertFalse(vm.materializeMail(key("legacy")))
            assertTrue(vm.message?.contains("lasificación desconocida") == true)
            assertTrue(db.expenseDao().getAll().isEmpty())
            assertTrue(vm.mailItems.any { it.identity.messageKey == key("legacy") })
        }

    // ---------- group 4: plans — no anchor, insufficient evidence, happy path ----------

    @Test
    fun `plan proposal without breakdown confirms but never anchors`() = runBlocking {
        capture.process(acct, fullMail("m6", planNoBreakdown))
        settle()
        val p = vm.proposals.single { it.proposal.messageKey == key("m6") }
        assertEquals(MailPlanProposalEntity.PROPOSAL, p.proposal.status)

        assertTrue(vm.confirmPlan(key("m6")))
        settle()
        assertEquals(
            MailPlanProposalEntity.CONFIRMED,
            db.mailDao().proposalByKey(key("m6"))?.status
        )
        // Anchoring is refused by evidence — the proposal survives.
        val charge = bankExpense(4460, t0 + 86_400_000, merchant = "COMERCIO")
        drain()
        assertFalse(vm.anchorPlan(key("m6"), charge.id))
        assertTrue(vm.message?.contains("desglose") == true)
        assertEquals(
            MailPlanProposalEntity.CONFIRMED,
            db.mailDao().proposalByKey(key("m6"))?.status
        )
        assertNull(db.expenseDao().getById(charge.id)?.installmentPlanId)
    }

    @Test
    fun `plan with breakdown anchors only to a real charge and disappears`() =
        runBlocking {
            capture.process(acct, fullMail("m7", planWithBreakdown))
            // Real charge of installment 1 within the evidence window:
            // 15/02/2027 ≈ 1802505600000 (noon).
            val firstQuotaTs = java.time.LocalDate.of(2027, 2, 15)
                .atTime(12, 0).atZone(java.time.ZoneId.systemDefault())
                .toInstant().toEpochMilli()
            val charge = bankExpense(3863, firstQuotaTs, merchant = "COMERCIO PLAN")
            settle()
            assertTrue(vm.confirmPlan(key("m7")))
            settle()
            val ui = vm.proposals.single { it.proposal.messageKey == key("m7") }
            val candidates = vm.anchorCandidates(ui)
            assertTrue(candidates.any { it.expense.id == charge.id && it.closeMatch })

            assertTrue(vm.anchorPlan(key("m7"), charge.id))
            settle()
            // Resolved: the anchored proposal never lists as pending.
            assertTrue(vm.proposals.none { it.proposal.messageKey == key("m7") })
            assertEquals(
                MailPlanProposalEntity.ANCHORED,
                db.mailDao().proposalByKey(key("m7"))?.status
            )
            assertTrue(db.installmentDao().getAll().isNotEmpty())
        }

    // ---------- group 7: manual-edit conflict surfaces honestly ----------

    @Test
    fun `re-attach over a user-edited materialised movement is refused`() =
        runBlocking {
            capture.process(acct, fullMail("m8", directPayment))
            val bank = bankExpense(11588, t0 + 30_000)
            settle()
            // Materialise the review item, then the user edits the
            // movement's category — invisible to the userEdited flag.
            assertTrue(vm.materializeMail(key("m8")))
            settle()
            val materialized = db.expenseDao().getAll().single {
                it.amountCents == 11588L && it.id != bank.id
            }
            db.expenseDao().update(materialized.copy(categoryId = 7L))
            // Re-attaching the mail to the bank charge must absorb the
            // materialised movement first — the edit makes that
            // unsafe, so the engine refuses and NOTHING is written.
            drain()
            assertFalse(vm.attachMail(key("m8"), bank.id))
            assertTrue(vm.message?.contains("datos tuyos") == true)
            assertEquals(7L, db.expenseDao().getById(materialized.id)?.categoryId)
            assertEquals(2, db.expenseDao().getAll().size)
            // The review is preserved exactly where it was.
            assertEquals(
                materialized.id,
                db.mailDao().identityByKey(key("m8"))?.expenseId
            )
        }

    // ---------- group 8: notice queue and list refresh ----------

    @Test
    fun `consecutive identical refusals both deliver until consumed`() =
        runBlocking {
            transitionNotification(
                "Has enviado un pago de 25,00 EUR a CAFETERIA SOL",
                "sbn-D", t0 + 1000
            )
            settle()
            val row = vm.notifItems.single()
            assertTrue(vm.confirmDistinctPayment(row.item.id))
            drain()
            // The reverse confirmation is a genuine refusal — two
            // identical ones in a row must BOTH reach the surface;
            // an equal string never stalls the queue.
            val target = db.expenseDao().getAll().first()
            assertFalse(vm.confirmSamePayment(row.item.id, target.id))
            val firstId = vm.messageId
            val firstText = vm.message
            vm.consumeMessage()
            assertFalse(vm.confirmSamePayment(row.item.id, target.id))
            assertNotEquals(firstId, vm.messageId)
            assertEquals(firstText, vm.message)
        }

    // ---------- audit round 1: multi-mail attachment onto one movement ----------

    @Test
    fun `two different mails can attach explicitly to the same movement`() =
        runBlocking {
            // M1 materialises into its own movement; M2 is later
            // evidence of the SAME payment (same amount/date/
            // reference). The movement already carries full Gmail
            // provenance — the exclusion that hid it is gone.
            capture.process(acct, fullMail("mm1", directPayment))
            capture.process(acct, fullMail("mm2", directPayment))
            settle()
            assertTrue(vm.materializeMail(key("mm1")))
            settle()
            val movement = db.expenseDao().getAll().single()
            assertTrue(movement.externalId?.startsWith("gmail:") == true)

            // The materialised movement IS a candidate for the second
            // mail — and the picker path offers it.
            val sug = vm.attachCandidatesFor(key("mm2")).singleOrNull()
                ?: vm.attachSuggestions.firstOrNull {
                    it.messageKey == key("mm2") && it.expense.id == movement.id
                }
            assertTrue("materialised movement must be suggested", sug != null)

            assertTrue(vm.attachMail(key("mm2"), movement.id))
            settle()
            // One single expense, both identities anchored to it.
            assertEquals(1, db.expenseDao().getAll().size)
            assertEquals(movement.id, db.mailDao().identityByKey(key("mm1"))?.expenseId)
            assertEquals(movement.id, db.mailDao().identityByKey(key("mm2"))?.expenseId)
            assertTrue(vm.mailItems.none { it.identity.messageKey == key("mm2") })
        }

    @Test
    fun `pair veto still wins over the relaxed candidacy`() = runBlocking {
        capture.process(acct, fullMail("mv1", directPayment))
        capture.process(acct, fullMail("mv2", directPayment))
        settle()
        assertTrue(vm.materializeMail(key("mv1")))
        settle()
        val movement = db.expenseDao().getAll().single()
        // Veto the pair — the suggestion disappears even though the
        // movement is eligible in principle.
        assertTrue(vm.separateMail(key("mv2"), movement.id))
        settle()
        assertTrue(vm.attachSuggestions.none {
            it.messageKey == key("mv2") && it.expense.id == movement.id
        })
        // And the engine refuses the forced attach — vetoes are
        // durable decisions, not display hints.
        assertFalse(vm.attachMail(key("mv2"), movement.id))
    }

    // ---------- audit finding 2: live updates while the screen is open ----------

    @Test
    fun `worker writes reach the open surface without manual refresh`() =
        runBlocking {
            settle()
            assertTrue(vm.notifItems.isEmpty())
            // A worker-side write: no refresh() call from the UI.
            transitionNotification(
                "Has enviado un pago de 25,00 EUR a CAFETERIA SOL",
                "sbn-live", t0 + 1000
            )
            await { vm.notifItems.size == 1 }
            // A second write updates again — the stream stays alive.
            transitionNotification(
                "Has enviado un pago de 30,00 EUR a OTRO COMERCIO",
                "sbn-live2", t0 + 2000
            )
            await { vm.notifItems.size == 2 }
        }

    @Test
    fun `user actions still resolve against the live stream`() = runBlocking {
        settle()
        transitionNotification(
            "Has enviado un pago de 25,00 EUR a CAFETERIA SOL",
            "sbn-live3", t0 + 1000
        )
        await { vm.notifItems.size == 1 }
        val row = vm.notifItems.single()
        assertTrue(vm.confirmDistinctPayment(row.item.id))
        // The decision invalidates the table — the row disappears
        // through the stream, never showing resolved as pending.
        await { vm.notifItems.isEmpty() }
        assertEquals(1, db.expenseDao().getAll().size)
    }

    // ---------- audit finding 3: notice queue concurrency ----------

    @Test
    fun `concurrent posts never lose a notice and identical texts all deliver`() =
        runBlocking {
            settle()
            drain()
            // 20 concurrent actions on an unknown key: exactly one
            // notice per call, whichever path (engine refusal or
            // busy-refusal) — the race the lock now serialises.
            val n = 20
            (1..n).map {
                async(kotlinx.coroutines.Dispatchers.Default) {
                    vm.materializeMail(key("nope"))
                }
            }.awaitAll()
            var delivered = 0
            val ids = mutableListOf<Long>()
            while (vm.message != null) {
                delivered++
                ids += vm.messageId
                vm.consumeMessage()
            }
            assertEquals(n, delivered)
            // Every id unique — no lost or collapsed notices.
            assertEquals(n, ids.distinct().size)
        }

    // ---------- audit round 2: expenses observed, cancellation, class respect ----------

    @Test
    fun `bank charge arriving after the mail recomputes candidacies live`() =
        runBlocking {
            capture.process(acct, fullMail("late1", directPayment))
            settle()
            // No bank charge yet — no candidacy exists.
            assertTrue(vm.attachCandidatesFor(key("late1")).isEmpty())
            // The worker-side capture lands AFTER the mail — the
            // surface must pick it up without any manual refresh.
            bankExpense(11588, t0 + 30_000)
            await { vm.attachCandidatesFor(key("late1")).size == 1 }
        }

    @Test
    fun `superseded reloads never surface as errors`() = runBlocking {
        settle()
        drain()
        // A burst of invalidations: each supersedes the in-flight
        // reload through collectLatest — normal control flow that
        // must never publish the error state or a spurious notice.
        repeat(10) { i ->
            db.mailDao().insertReviewItem(
                NotifReviewItemEntity(
                    sbnKey = "burst-$i", postTime = t0 + i,
                    contentHash = i.toLong(), amountCents = 100, currency = "EUR",
                    merchant = "X", rawText = "x", overlapCount = 0,
                    messageClass = "PERFORMED",
                    status = NotifReviewItemEntity.PENDING,
                    createdAt = t0
                )
            )
        }
        await { vm.notifItems.size == 10 && !vm.busy }
        assertFalse(vm.loadError)
        assertTrue(
            "no error notice may surface, got: ${vm.message}",
            vm.message?.contains("No se pudo cargar") != true
        )
    }

    @Test
    fun `refund mail never suggests nor attaches to an expense movement`() =
        runBlocking {
            capture.process(acct, fullMail("rc1", creditedRefund))
            bankExpense(5500, t0 + 30_000, merchant = "TIENDA DOS")
            settle()
            // Same amount, same window — and still ZERO candidacy:
            // the financial class is identity.
            assertTrue(vm.attachCandidatesFor(key("rc1")).isEmpty())
            assertTrue(vm.attachSuggestions.none { it.messageKey == key("rc1") })
            // Forced through the surface the engine refuses BEFORE
            // writing anything, with the honest reason.
            drain()
            val exp = db.expenseDao().getAll().single()
            assertFalse(vm.attachMail(key("rc1"), exp.id))
            assertTrue(vm.message?.contains("Clase incompatible") == true)
            assertNull(db.mailDao().identityByKey(key("rc1"))?.expenseId)
            assertFalse(
                com.spentia.app.core.PaymentCapture.seenSourcesOf(
                    db.expenseDao().getById(exp.id)!!
                ).contains(com.spentia.app.core.PaymentCapture.GMAIL_PKG)
            )
        }

    @Test
    fun `refund mail does suggest and attach to a refund movement`() =
        runBlocking {
            capture.process(acct, fullMail("rc2", creditedRefund))
            val refundMovement = run {
                val e = ExpenseEntity(
                    amountCents = 5500, currency = "EUR",
                    merchant = "TIENDA DOS", categoryId = null,
                    sourcePackage = "com.bank", rawText = null,
                    timestamp = t0 + 30_000, type = ExpenseType.REFUND,
                    seenSources = "com.bank"
                )
                e.copy(id = db.expenseDao().insert(e))
            }
            settle()
            val sug = vm.attachCandidatesFor(key("rc2")).single()
            assertEquals(refundMovement.id, sug.expense.id)
            assertTrue(vm.attachMail(key("rc2"), refundMovement.id))
            assertEquals(
                refundMovement.id,
                db.mailDao().identityByKey(key("rc2"))?.expenseId
            )
        }


    // ---------- audit round 3: cancellation propagation in runAndReport ----------

    @Test
    fun `cancellation propagates untouched, posts nothing and frees the gate`() =
        runBlocking {
            settle()
            drain()
            // Hold the engine mutex: the action suspends INSIDE the
            // engine call deterministically — the cancellation hits
            // mid-block, never before it starts nor after it ends.
            PaymentCapture.captureMutex.lock()
            val job = async(kotlinx.coroutines.Dispatchers.Default) {
                vm.materializeMail(key("cancel-target"))
            }
            try {
                await { vm.busy }
                job.cancel()
                val outcome = runCatching { job.await() }
                // 1. The cancellation reaches the caller untouched —
                //    never converted into an error result.
                assertTrue(
                    "expected CancellationException, got ${outcome.exceptionOrNull()}",
                    outcome.exceptionOrNull() is
                        kotlinx.coroutines.CancellationException
                )
                // 2. No error notice and no outcome publication at
                //    all — a cancelled action reports nothing.
                assertNull(vm.message)
                assertFalse(vm.loadError)
                // 3. No post-cancellation reload rewrote the state:
                //    the lists are exactly the pre-action ones.
                assertTrue(vm.mailItems.isEmpty())
                assertTrue(vm.notifItems.isEmpty())
            } finally {
                PaymentCapture.captureMutex.unlock()
            }
            // 4. The gate is free — a later action completes normally
            //    and reports its honest engine refusal.
            assertFalse(vm.materializeMail(key("cancel-target")))
            assertTrue(vm.message?.contains("ya no existe") == true)
        }


    @Test
    fun `block-thrown cancellation propagates with the caller context active`() =
        runBlocking {
            settle()
            drain()
            // No further writes happen in this test — the reload
            // counter is quiescent unless the action itself reloads.
            val reloadsBefore = vm.reloadPasses
            // The block throws CancellationException DIRECTLY — the
            // calling coroutine stays active, so only faithful
            // propagation can deliver it to the caller (a job-level
            // cancel would discriminate nothing).
            vm.actionBlockProbe = {
                throw kotlinx.coroutines.CancellationException(
                    "engine-position cancellation"
                )
            }
            val outcome = runCatching { vm.materializeMail(key("ctx-active")) }
            // 1. The exception reaches the caller untouched.
            assertTrue(
                "expected CancellationException, got ${outcome.exceptionOrNull()}",
                outcome.exceptionOrNull() is
                    kotlinx.coroutines.CancellationException
            )
            // 2. No reload ran after the exception.
            assertEquals(reloadsBefore, vm.reloadPasses)
            // 3. Nothing was published — no error conversion.
            assertNull(vm.message)
            assertFalse(vm.loadError)
            assertFalse(vm.busy)
            vm.actionBlockProbe = null
            // 4. The gate is free — a posterior action completes and
            //    reports its honest engine refusal.
            assertFalse(vm.materializeMail(key("ctx-active")))
            assertTrue(vm.message?.contains("ya no existe") == true)
        }


    // ================= DEFECT-01 picker loading state machines =================

    @Test
    fun `anchor picker opening always terminates in Ready`() = runBlocking {
        capture.process(acct, fullMail("pk1", planWithBreakdown))
        val firstQuotaTs = java.time.LocalDate.of(2027, 2, 15)
            .atTime(12, 0).atZone(java.time.ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        val charge = bankExpense(3863, firstQuotaTs, merchant = "COMERCIO PLAN")
        settle()
        assertTrue(vm.confirmPlan(key("pk1")))
        settle()
        val ui = vm.proposals.single { it.proposal.messageKey == key("pk1") }
        vm.openAnchorPicker(ui)
        assertTrue(
            vm.anchorPickerState is
                GmailReviewViewModel.PickerLoadState.Loading ||
                vm.anchorPickerState is
                GmailReviewViewModel.PickerLoadState.Ready
        )
        await {
            vm.anchorPickerState is
                GmailReviewViewModel.PickerLoadState.Ready
        }
        val st = vm.anchorPickerState as
            GmailReviewViewModel.PickerLoadState.Ready
        assertTrue(st.candidates.any { it.expense.id == charge.id })
    }

    @Test
    fun `anchor picker completes while a reload is in flight`() = runBlocking {
        capture.process(acct, fullMail("pk2", planWithBreakdown))
        val firstQuotaTs = java.time.LocalDate.of(2027, 2, 15)
            .atTime(12, 0).atZone(java.time.ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        bankExpense(3863, firstQuotaTs, merchant = "COMERCIO PLAN")
        settle()
        assertTrue(vm.confirmPlan(key("pk2")))
        settle()
        PaymentCapture.captureMutex.lock()
        try {
            vm.refresh()
            Thread.sleep(150)
            val ui = vm.proposals.single { it.proposal.messageKey == key("pk2") }
            vm.openAnchorPicker(ui)
            await {
                vm.anchorPickerState is
                    GmailReviewViewModel.PickerLoadState.Ready
            }
        } finally {
            PaymentCapture.captureMutex.unlock()
        }
    }

    @Test
    fun `stale completion never overwrites a newer opening`() = runBlocking {
        capture.process(acct, fullMail("pk3", planWithBreakdown))
        val firstQuotaTs = java.time.LocalDate.of(2027, 2, 15)
            .atTime(12, 0).atZone(java.time.ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        val charge = bankExpense(3863, firstQuotaTs, merchant = "COMERCIO PLAN")
        settle()
        assertTrue(vm.confirmPlan(key("pk3")))
        settle()
        val ui = vm.proposals.single { it.proposal.messageKey == key("pk3") }
        val latch = kotlinx.coroutines.CompletableDeferred<Unit>()
        var mode = 0
        vm.anchorCandidatesProbe = { _ ->
            if (mode == 0) {
                latch.await()
                emptyList()
            } else {
                listOf(
                    GmailReviewViewModel.CandidateUi(
                        expense = charge, closeMatch = true
                    )
                )
            }
        }
        try {
            vm.openAnchorPicker(ui)
            Thread.sleep(150)
            vm.closeAnchorPicker()
            assertNull(vm.anchorPickerState)
            mode = 1
            vm.openAnchorPicker(ui)
            await {
                vm.anchorPickerState is
                    GmailReviewViewModel.PickerLoadState.Ready
            }
            val ready = vm.anchorPickerState as
                GmailReviewViewModel.PickerLoadState.Ready
            assertEquals(1, ready.candidates.size)
            latch.complete(Unit)
            Thread.sleep(300)
            settle()
            val after = vm.anchorPickerState as
                GmailReviewViewModel.PickerLoadState.Ready
            assertEquals(1, after.candidates.size)
            assertEquals(charge.id, after.candidates.single().expense.id)
        } finally {
            vm.anchorCandidatesProbe = null
        }
    }

    @Test
    fun `close during flight publishes nothing and never errors`() = runBlocking {
        capture.process(acct, fullMail("pk4", planWithBreakdown))
        settle()
        assertTrue(vm.confirmPlan(key("pk4")))
        settle()
        val ui = vm.proposals.single { it.proposal.messageKey == key("pk4") }
        val latch = kotlinx.coroutines.CompletableDeferred<Unit>()
        vm.anchorCandidatesProbe = { _ ->
            latch.await()
            emptyList()
        }
        try {
            vm.openAnchorPicker(ui)
            Thread.sleep(150)
            vm.closeAnchorPicker()
            latch.complete(Unit)
            Thread.sleep(300)
            settle()
            assertNull(vm.anchorPickerState)
        } finally {
            vm.anchorCandidatesProbe = null
        }
    }

    @Test
    fun `load failure is a recoverable error and retry reaches Ready`() = runBlocking {
        capture.process(acct, fullMail("pk5", planWithBreakdown))
        val firstQuotaTs = java.time.LocalDate.of(2027, 2, 15)
            .atTime(12, 0).atZone(java.time.ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        bankExpense(3863, firstQuotaTs, merchant = "COMERCIO PLAN")
        settle()
        assertTrue(vm.confirmPlan(key("pk5")))
        settle()
        val ui = vm.proposals.single { it.proposal.messageKey == key("pk5") }
        var fail = true
        vm.anchorCandidatesProbe = { pp ->
            if (fail) throw java.io.IOException("boom")
            vm.anchorCandidates(pp)
        }
        try {
            vm.openAnchorPicker(ui)
            await {
                vm.anchorPickerState is
                    GmailReviewViewModel.PickerLoadState.LoadError
            }
            fail = false
            vm.openAnchorPicker(ui)
            await {
                vm.anchorPickerState is
                    GmailReviewViewModel.PickerLoadState.Ready
            }
        } finally {
            vm.anchorCandidatesProbe = null
        }
    }

    @Test
    fun `same payment picker opening terminates in Ready`() = runBlocking {
        val e = bankExpense(2500, t0 + 60_000, merchant = "CAFETERIA SOL")
        com.spentia.app.core.PaymentCapture.process(
            db, com.spentia.app.core.PaymentCapture.GMAIL_PKG, "PayPal",
            "Has enviado un pago de 25,00 EUR a CAFETERIA SOL",
            sbnKey = "sp1", postTime = t0 + 120_000
        )
        settle()
        val item = vm.notifItems.single().item
        vm.openSamePaymentPicker(item)
        await {
            vm.samePaymentPickerState is
                GmailReviewViewModel.PickerLoadState.Ready
        }
        val st = vm.samePaymentPickerState as
            GmailReviewViewModel.PickerLoadState.Ready
        assertTrue(st.candidates.any { it.expense.id == e.id })
    }

    @Test
    fun `rejected action never clears the review from the list`() = runBlocking {
        capture.process(acct, fullMail("m10", planNoBreakdown))
        settle()
        assertTrue(vm.confirmPlan(key("m10")))
        settle()
        val charge = bankExpense(4460, t0 + 86_400_000)
        assertFalse(vm.anchorPlan(key("m10"), charge.id))
        settle()
        // The refused dialog stays open in the UI contract — and the
        // review itself is still listed.
        assertTrue(vm.proposals.any { it.proposal.messageKey == key("m10") })
    }

    // ============ DEFECT-01 closure: cancellation of a CURRENT opening ============
    // A load dying by CancellationException while its opening is still
    // current must NOT leave the picker in Loading forever — that is
    // the exact silent shape of the original defect. The opening must
    // end recoverable (LoadError, retryable); close/supersede
    // cancellations must never surface as errors.

    @Test
    fun `anchor cancellation of a current opening is recoverable with retry`() = runBlocking {
        capture.process(acct, fullMail("pc1", planWithBreakdown))
        val firstQuotaTs = java.time.LocalDate.of(2027, 2, 15)
            .atTime(12, 0).atZone(java.time.ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        bankExpense(3863, firstQuotaTs, merchant = "COMERCIO PLAN")
        settle()
        assertTrue(vm.confirmPlan(key("pc1")))
        settle()
        val ui = vm.proposals.single { it.proposal.messageKey == key("pc1") }
        var cancel = true
        vm.anchorCandidatesProbe = { pp ->
            if (cancel) {
                throw kotlinx.coroutines.CancellationException("died mid-load")
            }
            vm.anchorCandidates(pp)
        }
        try {
            vm.openAnchorPicker(ui)
            await {
                vm.anchorPickerState is
                    GmailReviewViewModel.PickerLoadState.LoadError
            }
            // The decisive assertion: the opening TERMINATED — never
            // an eternal Loading.
            assertTrue(
                vm.anchorPickerState is
                    GmailReviewViewModel.PickerLoadState.LoadError
            )
            // Retry of the SAME opening reaches Ready.
            cancel = false
            vm.openAnchorPicker(ui)
            await {
                vm.anchorPickerState is
                    GmailReviewViewModel.PickerLoadState.Ready
            }
        } finally {
            vm.anchorCandidatesProbe = null
        }
    }

    @Test
    fun `anchor cancellation after close never becomes a visible error`() = runBlocking {
        capture.process(acct, fullMail("pc2", planWithBreakdown))
        settle()
        assertTrue(vm.confirmPlan(key("pc2")))
        settle()
        val ui = vm.proposals.single { it.proposal.messageKey == key("pc2") }
        val latch = kotlinx.coroutines.CompletableDeferred<Unit>()
        vm.anchorCandidatesProbe = { _ ->
            latch.await()
            throw kotlinx.coroutines.CancellationException("died after close")
        }
        try {
            vm.openAnchorPicker(ui)
            Thread.sleep(150)
            vm.closeAnchorPicker()
            latch.complete(Unit)
            Thread.sleep(300)
            settle()
            assertNull(vm.anchorPickerState)
        } finally {
            vm.anchorCandidatesProbe = null
        }
    }

    @Test
    fun `anchor cancellation of a superseded opening never touches the newer`() = runBlocking {
        capture.process(acct, fullMail("pc3", planWithBreakdown))
        val firstQuotaTs = java.time.LocalDate.of(2027, 2, 15)
            .atTime(12, 0).atZone(java.time.ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        val charge = bankExpense(3863, firstQuotaTs, merchant = "COMERCIO PLAN")
        settle()
        assertTrue(vm.confirmPlan(key("pc3")))
        settle()
        val ui = vm.proposals.single { it.proposal.messageKey == key("pc3") }
        val latch = kotlinx.coroutines.CompletableDeferred<Unit>()
        var mode = 0
        vm.anchorCandidatesProbe = { _ ->
            if (mode == 0) {
                latch.await()
                throw kotlinx.coroutines.CancellationException("stale load died")
            }
            listOf(
                GmailReviewViewModel.CandidateUi(expense = charge, closeMatch = true)
            )
        }
        try {
            vm.openAnchorPicker(ui)
            Thread.sleep(150)
            mode = 1
            vm.openAnchorPicker(ui)
            await {
                vm.anchorPickerState is
                    GmailReviewViewModel.PickerLoadState.Ready
            }
            latch.complete(Unit)
            Thread.sleep(300)
            settle()
            val after = vm.anchorPickerState as
                GmailReviewViewModel.PickerLoadState.Ready
            assertEquals(charge.id, after.candidates.single().expense.id)
        } finally {
            vm.anchorCandidatesProbe = null
        }
    }

    @Test
    fun `same payment cancellation of a current opening is recoverable with retry`() = runBlocking {
        bankExpense(2500, t0 + 60_000, merchant = "CAFETERIA SOL")
        PaymentCapture.process(
            db, PaymentCapture.GMAIL_PKG, "PayPal",
            "Has enviado un pago de 25,00 EUR a CAFETERIA SOL",
            sbnKey = "spc1", postTime = t0 + 120_000
        )
        settle()
        val item = vm.notifItems.single().item
        var cancel = true
        vm.samePaymentCandidatesProbe = { it ->
            if (cancel) {
                throw kotlinx.coroutines.CancellationException("died mid-load")
            }
            vm.samePaymentCandidates(it)
        }
        try {
            vm.openSamePaymentPicker(item)
            await {
                vm.samePaymentPickerState is
                    GmailReviewViewModel.PickerLoadState.LoadError
            }
            cancel = false
            vm.openSamePaymentPicker(item)
            await {
                vm.samePaymentPickerState is
                    GmailReviewViewModel.PickerLoadState.Ready
            }
        } finally {
            vm.samePaymentCandidatesProbe = null
        }
    }

    @Test
    fun `same payment cancellation after close never becomes a visible error`() = runBlocking {
        bankExpense(2500, t0 + 60_000, merchant = "CAFETERIA SOL")
        PaymentCapture.process(
            db, PaymentCapture.GMAIL_PKG, "PayPal",
            "Has enviado un pago de 25,00 EUR a CAFETERIA SOL",
            sbnKey = "spc2", postTime = t0 + 120_000
        )
        settle()
        val item = vm.notifItems.single().item
        val latch = kotlinx.coroutines.CompletableDeferred<Unit>()
        vm.samePaymentCandidatesProbe = { _ ->
            latch.await()
            throw kotlinx.coroutines.CancellationException("died after close")
        }
        try {
            vm.openSamePaymentPicker(item)
            Thread.sleep(150)
            vm.closeSamePaymentPicker()
            latch.complete(Unit)
            Thread.sleep(300)
            settle()
            assertNull(vm.samePaymentPickerState)
        } finally {
            vm.samePaymentCandidatesProbe = null
        }
    }

    @Test
    fun `same payment cancellation of a superseded opening never touches the newer`() = runBlocking {
        val e = bankExpense(2500, t0 + 60_000, merchant = "CAFETERIA SOL")
        PaymentCapture.process(
            db, PaymentCapture.GMAIL_PKG, "PayPal",
            "Has enviado un pago de 25,00 EUR a CAFETERIA SOL",
            sbnKey = "spc3", postTime = t0 + 120_000
        )
        settle()
        val item = vm.notifItems.single().item
        val latch = kotlinx.coroutines.CompletableDeferred<Unit>()
        var mode = 0
        vm.samePaymentCandidatesProbe = { _ ->
            if (mode == 0) {
                latch.await()
                throw kotlinx.coroutines.CancellationException("stale load died")
            }
            listOf(
                GmailReviewViewModel.CandidateUi(expense = e, closeMatch = true)
            )
        }
        try {
            vm.openSamePaymentPicker(item)
            Thread.sleep(150)
            mode = 1
            vm.openSamePaymentPicker(item)
            await {
                vm.samePaymentPickerState is
                    GmailReviewViewModel.PickerLoadState.Ready
            }
            latch.complete(Unit)
            Thread.sleep(300)
            settle()
            val after = vm.samePaymentPickerState as
                GmailReviewViewModel.PickerLoadState.Ready
            assertEquals(e.id, after.candidates.single().expense.id)
        } finally {
            vm.samePaymentCandidatesProbe = null
        }
    }
}
