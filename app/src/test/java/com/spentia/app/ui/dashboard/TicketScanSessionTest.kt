package com.spentia.app.ui.dashboard

import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.tickets.DocumentKind
import com.spentia.app.tickets.TicketExtraction
import com.spentia.app.tickets.TicketField
import com.spentia.app.tickets.ParsedTicket
import com.spentia.app.tickets.TicketRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * P1 regression: the editable review draft lives in [TicketScanSession],
 * outside the dialog's transient composition. Manual edits must survive
 * every cloud round-trip path, and a Gemini result is only ever a
 * suggestion until the user explicitly applies it.
 */
class TicketScanSessionTest {

    private fun local() = TicketExtraction(
        TicketRoute.LOCAL_OCR,
        ParsedTicket(
            merchant = TicketField.inferred("COMERCIO LOCAL"),
            totalCents = TicketField.of(3949L),
            currency = TicketField.of("EUR")
        )
    )

    private fun cloud() = TicketExtraction(
        TicketRoute.CLOUD_GEMINI,
        ParsedTicket(
            merchant = TicketField.of("Cloud Merchant"),
            totalCents = TicketField.of(1234L),
            currency = TicketField.of("USD"),
            date = TicketField.of("2026-12-15")
        ),
        modelUsed = "gemini-test"
    )

    private fun session() = TicketScanSession { e -> TicketDraft(e, emptyList()) }

    @Test
    fun `local result opens review with a fresh draft`() {
        val s = session()
        s.onEncoded("b64")
        s.onLocalResult(local())
        assertNotNull(s.displayed)
        assertEquals(TicketRoute.LOCAL_OCR, s.displayed?.route)
        assertEquals("COMERCIO LOCAL", s.draft?.merchant)
        assertEquals("39,49", s.draft?.amountText)
        assertEquals("EUR", s.draft?.currency)
        assertNull(s.suggestion)
    }

    @Test
    fun `cloud result is a pending suggestion that never touches the draft`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.merchant = "MANUAL EDIT"
        s.draft?.amountText = "9,99"

        s.beginCloudReanalysis()
        assertNull(s.displayed)          // review hidden while cloud runs
        assertEquals("MANUAL EDIT", s.draft?.merchant) // draft intact

        s.onCloudResult(cloud())
        // Suggestion offered; review restored to the local extraction;
        // user edits preserved — nothing silently overwritten.
        assertNotNull(s.suggestion)
        assertEquals(TicketRoute.LOCAL_OCR, s.displayed?.route)
        assertEquals("MANUAL EDIT", s.draft?.merchant)
        assertEquals("9,99", s.draft?.amountText)
    }

    @Test
    fun `applying the suggestion replaces only the suggested fields`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.merchant = "MANUAL EDIT"
        // Manual fields the cloud suggestion cannot know.
        s.draft?.noteText = "mi nota"
        s.draft?.tripPickedId = 7L
        s.draft?.tripForced = true
        s.draft?.installmentNo = 3
        s.draft?.chargeDayText = "15"
        s.onCloudResult(cloud())

        s.onApplySuggestion()
        assertNull(s.suggestion)
        assertEquals(TicketRoute.CLOUD_GEMINI, s.displayed?.route)
        // Suggested fields replace their draft counterparts.
        assertEquals("Cloud Merchant", s.draft?.merchant)
        assertEquals("12,34", s.draft?.amountText)
        assertEquals("USD", s.draft?.currency)
        // Manual fields the suggestion does not provide survive.
        assertEquals("mi nota", s.draft?.noteText)
        assertEquals(7L, s.draft?.tripPickedId)
        assertEquals(true, s.draft?.tripForced)
        assertEquals(3, s.draft?.installmentNo)
        assertEquals("15", s.draft?.chargeDayText)
    }

    @Test
    fun `fields the suggestion leaves unknown keep the draft value`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.amountText = "9,99"
        s.draft?.currency = "GBP"
        // Sparse cloud result: only a merchant — no amount, no currency.
        s.onCloudResult(
            cloud().copy(
                ticket = cloud().ticket.copy(
                    totalCents = TicketField.unknown(),
                    currency = TicketField.unknown()
                )
            )
        )
        s.onApplySuggestion()
        assertEquals("Cloud Merchant", s.draft?.merchant)
        assertEquals("9,99", s.draft?.amountText)
        assertEquals("GBP", s.draft?.currency)
    }

    @Test
    fun `amount-only suggestion preserves the existing pair`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.amountText = "39,49"
        s.draft?.currency = "EUR"
        // Gemini suggests 12.34 but no currency — applying it must NOT
        // produce "12.34 EUR" from the draft's currency: the pair is
        // replaced only together.
        s.onCloudResult(
            cloud().copy(
                ticket = cloud().ticket.copy(currency = TicketField.unknown())
            )
        )
        s.onApplySuggestion()
        assertEquals("39,49", s.draft?.amountText)
        assertEquals("EUR", s.draft?.currency)
        // Non-financial suggested fields still apply.
        assertEquals("Cloud Merchant", s.draft?.merchant)
    }

    @Test
    fun `unsupported currency keeps the whole pair`() {
        // Gemini: 12.34 CHF — the currency does not normalize to a
        // supported code, so the pair must be preserved entirely
        // (never "12.34 EUR" nor "12.34 CHF").
        val s = session()
        s.onLocalResult(local())
        s.draft?.amountText = "39,49"
        s.draft?.currency = "EUR"
        s.onCloudResult(
            cloud().copy(
                ticket = cloud().ticket.copy(currency = TicketField.of("CHF"))
            )
        )
        s.onApplySuggestion()
        assertEquals("39,49", s.draft?.amountText)
        assertEquals("EUR", s.draft?.currency)
    }

    @Test
    fun `blank currency keeps the whole pair`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.amountText = "39,49"
        s.draft?.currency = "EUR"
        s.onCloudResult(
            cloud().copy(
                ticket = cloud().ticket.copy(currency = TicketField.of("  "))
            )
        )
        s.onApplySuggestion()
        assertEquals("39,49", s.draft?.amountText)
        assertEquals("EUR", s.draft?.currency)
    }

    @Test
    fun `complete amount+currency pair replaces together`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.amountText = "9,99"
        s.draft?.currency = "GBP"
        s.onCloudResult(cloud()) // 12.34 USD — both present
        s.onApplySuggestion()
        assertEquals("12,34", s.draft?.amountText)
        assertEquals("USD", s.draft?.currency)
    }

    @Test
    fun `initial fill keeps amount with unknown currency selectable`() {
        // Local extraction with an amount but unknown currency must
        // still prefill the amount — the user picks currency manually.
        val d = TicketDraft(
            local().copy(
                ticket = local().ticket.copy(currency = TicketField.unknown())
            ),
            emptyList()
        )
        assertEquals("39,49", d.amountText)
        assertNull(d.currency)
    }

    @Test
    fun `currency-only suggestion does not relabel the manual amount`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.amountText = "9,99"
        s.draft?.currency = "GBP"
        // Cloud supplies USD but no amount — linked pair: the lone
        // currency must not reinterpret the existing amount.
        s.onCloudResult(
            cloud().copy(
                ticket = cloud().ticket.copy(totalCents = TicketField.unknown())
            )
        )
        s.onApplySuggestion()
        assertEquals("9,99", s.draft?.amountText)
        assertEquals("GBP", s.draft?.currency)
    }

    @Test
    fun `installment forces paypal even without payMethod`() {
        // Existing card source + installment suggestion with NO
        // payMethod: the effective source is PayPal — preview and
        // apply compute it through the same helper.
        val s = session()
        s.onLocalResult(local())
        s.draft?.source = "tarjeta"
        s.onCloudResult(
            cloud().copy(
                ticket = cloud().ticket.copy(installment = TicketField.of(true))
            )
        )
        s.onApplySuggestion()
        assertEquals("paypal", s.draft?.source)
        assertEquals(true, s.draft?.installmentOn)
    }

    @Test
    fun `installment wins over a suggested non-paypal method`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.source = "ticket-scan"
        s.onCloudResult(
            cloud().copy(
                ticket = cloud().ticket.copy(
                    installment = TicketField.of(true),
                    payMethod = TicketField.of("tarjeta")
                )
            )
        )
        s.onApplySuggestion()
        assertEquals("paypal", s.draft?.source)
        assertEquals(true, s.draft?.installmentOn)
    }

    @Test
    fun `bizum suggestion disables hidden paypal installments`() {
        // Draft: PayPal + active installments. Gemini suggests Bizum
        // without installment info → source switches AND installments
        // disable — save must never carry an orphan installment plan.
        val s = session()
        s.onLocalResult(local())
        s.draft?.source = "paypal"
        s.draft?.installmentOn = true
        s.draft?.installmentNo = 3
        val sug = cloud().copy(
            ticket = cloud().ticket.copy(payMethod = TicketField.of("bizum"))
        )
        // Preview computes the same effective values the apply will do.
        assertEquals("bizum", effectiveSuggestedSource(sug.ticket))
        assertEquals(false, effectiveSuggestedInstallment(sug.ticket, true))

        s.onCloudResult(sug)
        s.onApplySuggestion()
        assertEquals("bizum", s.draft?.source)
        assertEquals(false, s.draft?.installmentOn)
    }

    @Test
    fun `unsupported source preserves source and installments`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.source = "paypal"
        s.draft?.installmentOn = true
        s.onCloudResult(
            cloud().copy(
                ticket = cloud().ticket.copy(
                    payMethod = TicketField.of("revolut")
                )
            )
        )
        s.onApplySuggestion()
        assertEquals("paypal", s.draft?.source)
        assertEquals(true, s.draft?.installmentOn)
    }

    @Test
    fun `non-paypal suggestion plus installment keeps paypal precedence`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.source = "ticket-scan"
        s.onCloudResult(
            cloud().copy(
                ticket = cloud().ticket.copy(
                    payMethod = TicketField.of("bizum"),
                    installment = TicketField.of(true)
                )
            )
        )
        s.onApplySuggestion()
        assertEquals("paypal", s.draft?.source)
        assertEquals(true, s.draft?.installmentOn)
    }

    @Test
    fun `effective preview helpers match the applied draft`() {
        // Whatever the summary shows via the effective-* helpers is
        // exactly what onApplySuggestion leaves in the draft.
        val cases = listOf(
            ParsedTicket(payMethod = TicketField.of("bizum")),
            ParsedTicket(
                payMethod = TicketField.of("tarjeta"),
                installment = TicketField.of(true)
            ),
            ParsedTicket(payMethod = TicketField.of("desconocido")),
            ParsedTicket(installment = TicketField.of(false))
        )
        for (init in listOf("paypal" to true, "tarjeta" to false)) {
            for (t in cases) {
                val s = session()
                s.onLocalResult(local())
                s.draft?.source = init.first
                s.draft?.installmentOn = init.second
                val sug = cloud().copy(ticket = t)
                s.onCloudResult(sug)
                s.onApplySuggestion()
                effectiveSuggestedSource(t)?.let {
                    org.junit.Assert.assertEquals(
                        "src=${init.first} inst=${init.second} t=$t", it, s.draft?.source
                    )
                }
                org.junit.Assert.assertEquals(
                    "src=${init.first} inst=${init.second} t=$t",
                    effectiveSuggestedInstallment(t, init.second),
                    s.draft?.installmentOn
                )
            }
        }
    }

    @Test
    fun `suggested payMethod applies when no installment`() {
        val s = session()
        s.onLocalResult(local())
        s.onCloudResult(
            cloud().copy(
                ticket = cloud().ticket.copy(payMethod = TicketField.of("bizum"))
            )
        )
        s.onApplySuggestion()
        assertEquals("bizum", s.draft?.source)
        // effectiveSuggestedSource returns the same value the summary shows
        val t = cloud().ticket.copy(payMethod = TicketField.of("bizum"))
        assertEquals("bizum", effectiveSuggestedSource(t))
    }

    @Test
    fun `time-only suggestion cannot reset the date`() {
        val s = session()
        s.onLocalResult(local())
        val zone = java.time.ZoneId.systemDefault()
        // user picked a specific day in the review
        val picked = java.time.LocalDate.of(2026, 11, 20)
            .atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        s.draft?.selectedDateMillis = picked
        s.onCloudResult(
            cloud().copy(
                ticket = cloud().ticket.copy(
                    date = TicketField.unknown(),
                    time = TicketField.of("15:30")
                )
            )
        )
        s.onApplySuggestion()
        val dt = java.time.Instant.ofEpochMilli(s.draft!!.selectedDateMillis)
            .atZone(zone)
        assertEquals(java.time.LocalDate.of(2026, 11, 20), dt.toLocalDate())
        assertEquals(java.time.LocalTime.of(15, 30), dt.toLocalTime())
    }

    @Test
    fun `dismissing the suggestion keeps the edited draft`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.merchant = "KEEP ME"
        s.onCloudResult(cloud())

        s.onDismissSuggestion()
        assertNull(s.suggestion)
        assertEquals(TicketRoute.LOCAL_OCR, s.displayed?.route)
        assertEquals("KEEP ME", s.draft?.merchant)
    }

    @Test
    fun `cloud failure restores local review with edits`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.merchant = "EDITED"
        s.beginCloudReanalysis()
        s.onCloudFailure()
        assertEquals(TicketRoute.LOCAL_OCR, s.displayed?.route)
        assertEquals("EDITED", s.draft?.merchant)
    }

    @Test
    fun `consent revocation mid-cloud keeps the edited draft`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.merchant = "EDITED"
        s.beginCloudReanalysis()
        s.onConsentRevoked()
        assertNull(s.suggestion)
        assertEquals(TicketRoute.LOCAL_OCR, s.displayed?.route)
        assertEquals("EDITED", s.draft?.merchant)
    }

    @Test
    fun `revocation also drops a pending suggestion`() {
        val s = session()
        s.onLocalResult(local())
        s.onCloudResult(cloud())
        s.onConsentRevoked()
        assertNull(s.suggestion)
        assertEquals(TicketRoute.LOCAL_OCR, s.displayed?.route)
    }

    @Test
    fun `a new scanned item resets the draft`() {
        val s = session()
        s.onLocalResult(local())
        s.draft?.merchant = "STALE"
        s.onLocalResult(
            local().copy(
                ticket = local().ticket.copy(
                    merchant = TicketField.inferred("OTRO")
                )
            )
        )
        // A fresh extraction is a new item — the old draft must not leak.
        assertEquals("OTRO", s.draft?.merchant)
    }

    @Test
    fun `banking screen with unknown direction requires an explicit choice`() {
        // Conflicting direction evidence must not pre-pick EXPENSE:
        // the type stays unset so the dialog blocks saving until the
        // user chooses Gasto or Ingreso.
        val d = TicketDraft(
            local().copy(
                ticket = local().ticket.copy(
                    documentKind = DocumentKind.BANK_SCREEN,
                    direction = TicketField.unknown()
                )
            ),
            emptyList()
        )
        assertNull(d.type)
        d.type = ExpenseType.INCOME
        assertEquals(ExpenseType.INCOME, d.type)
    }

    @Test
    fun `receipt with unknown direction keeps the expense default`() {
        val d = TicketDraft(local(), emptyList())
        assertEquals(ExpenseType.EXPENSE, d.type)
    }

    @Test
    fun `banking screen with a known direction still prefills`() {
        val d = TicketDraft(
            local().copy(
                ticket = local().ticket.copy(
                    documentKind = DocumentKind.BANK_SCREEN,
                    direction = TicketField.of("INCOME")
                )
            ),
            emptyList()
        )
        assertEquals(ExpenseType.INCOME, d.type)
    }

    @Test
    fun `a suggested direction resolves a required choice`() {
        // Cloud suggestion applied on a choice-required draft: its
        // direction value fills the type like any other field.
        val s = session()
        s.onLocalResult(
            local().copy(
                ticket = local().ticket.copy(
                    documentKind = DocumentKind.BANK_SCREEN,
                    direction = TicketField.unknown()
                )
            )
        )
        assertNull(s.draft?.type)
        s.onCloudResult(
            cloud().copy(
                ticket = cloud().ticket.copy(direction = TicketField.of("EXPENSE"))
            )
        )
        s.onApplySuggestion()
        assertEquals(ExpenseType.EXPENSE, s.draft?.type)
    }

    @Test
    fun `dismiss and reset close the review`() {
        val s = session()
        s.onEncoded("b64")
        s.onLocalResult(local())
        s.onDismissReview()
        assertNull(s.displayed)
        assertNull(s.draft)
        s.onReset()
        assertNull(s.base64)
    }
}
