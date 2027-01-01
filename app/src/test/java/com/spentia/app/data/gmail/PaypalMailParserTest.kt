package com.spentia.app.data.gmail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GMAIL-01c: synthetic-fixture parser regressions. No real mail is
 * ever used — every fixture is invented text in the documented
 * PayPal shapes.
 */
class PaypalMailParserTest {

    private fun full(id: String, bodyText: String): GmailMessage {
        val data = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(bodyText.toByteArray(Charsets.UTF_8))
        return GmailMessage(
            id = id,
            internalDate = "1700000000000",
            payload = GmailPayload(
                headers = listOf(GmailHeader("From", "PayPal <service@paypal.com>")),
                mimeType = "text/plain",
                body = GmailPartBody(data = data)
            )
        )
    }

    private fun parse(text: String) = PaypalMailParser.parse(text, 1700000000000L)

    @Test
    fun `direct payment extracts amount currency merchant and reference`() {
        val snap = parse(
            "Has realizado un pago de 115,88 EUR a COMERCIO EJEMPLO.\n" +
                "ID de transacción: 8AB12345CD678901E"
        )
        assertEquals(PaypalMailParser.MailKind.PERFORMED, snap.kind)
        assertEquals(11588L, snap.amountCents)
        assertEquals("EUR", snap.currency)
        assertTrue(snap.merchant.orEmpty().contains("COMERCIO", ignoreCase = true))
        assertTrue(snap.references.contains("8AB12345CD678901E"))
    }

    @Test
    fun `installment payment carries explicit N of M`() {
        val snap = parse(
            "Has realizado un pago de 38,63 EUR correspondiente a tu plan. " +
                "Cuota 2 de 3."
        )
        assertEquals(PaypalMailParser.MailKind.PERFORMED, snap.kind)
        assertEquals(3863L, snap.amountCents)
        assertEquals(2, snap.installmentNo)
        assertEquals(3, snap.installmentTotal)
    }

    @Test
    fun `plan with full breakdown yields total count and schedule`() {
        val snap = parse(
            "Tu plan de pago a plazos se ha completado.\n" +
                "Total: 115,89 EUR en 3 cuotas.\n" +
                "Cuota 1: 38,63 EUR el 15/02/2027\n" +
                "Cuota 2: 38,63 EUR el 15/03/2027\n" +
                "Cuota 3: 38,63 EUR el 15/04/2027"
        )
        assertEquals(PaypalMailParser.MailKind.PLAN_TOTAL_AMBIGUOUS, snap.kind)
        assertEquals(11589L, snap.totalCents)
        assertEquals(3, snap.installmentsNo)
        assertEquals(3863L, snap.installmentCents)
        assertEquals(3, snap.schedule.size)
        assertEquals("2027-02-15", snap.schedule.first().date)
    }

    @Test
    fun `plan without reliable breakdown keeps null fields - nothing invented`() {
        val snap = parse("El pago de 133,81 EUR se ha completado. Paga en 3 plazos.")
        assertEquals(PaypalMailParser.MailKind.PLAN_TOTAL_AMBIGUOUS, snap.kind)
        // No schedule lines, no count evidence beyond vocabulary: the
        // per-installment amount is NEVER derived from the total.
        assertNull(snap.installmentCents)
        assertTrue(snap.schedule.isEmpty())
    }

    @Test
    fun `plan total inconsistent with its own schedule is unreliable`() {
        val snap = parse(
            "Paga en 3 plazos.\n" +
                "Total: 200,00 EUR en 3 cuotas.\n" +
                "Cuota 1: 38,63 EUR el 15/02/2027\n" +
                "Cuota 2: 38,63 EUR el 15/03/2027\n" +
                "Cuota 3: 38,63 EUR el 15/04/2027"
        )
        // 3×3863 = 11589 ≠ 20000 — contradictory evidence never
        // produces a total.
        assertNull(snap.totalCents)
    }

    @Test
    fun `loan approval is its own kind - never a payment`() {
        val snap = parse(
            "Tu solicitud de crédito ha sido aprobada por 500,00 EUR. " +
                "Revisa las condiciones."
        )
        assertEquals(PaypalMailParser.MailKind.LOAN_APPROVAL, snap.kind)
    }

    @Test
    fun `upcoming reminder is never a performed payment`() {
        val snap = parse(
            "Tu próximo pago de 18,82 EUR está en camino. Se cargará el día 15."
        )
        assertEquals(PaypalMailParser.MailKind.UPCOMING, snap.kind)
    }

    @Test
    fun `several distinct amounts make attribution unreliable`() {
        val snap = parse(
            "Has realizado un pago de 10,00 EUR a UNO. Total: 25,00 EUR."
        )
        // Two different amounts — which one is the payment is never
        // guessed.
        assertNull(snap.amountCents)
    }

    @Test
    fun `html body strips to text`() {
        val html = "<html><body><p>Has realizado un pago de 10,00 EUR " +
            "a&nbsp;COMERCIO.</p><br><div>ID de transacción: 8AB12345CD678901E</div>" +
            "</body></html>"
        val msg = GmailMessage(
            id = "h1",
            payload = GmailPayload(
                mimeType = "text/html",
                body = GmailPartBody(
                    data = java.util.Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(html.toByteArray(Charsets.UTF_8))
                )
            )
        )
        val text = PaypalMailParser.plainText(msg)!!
        val snap = PaypalMailParser.parse(text)
        assertEquals(PaypalMailParser.MailKind.PERFORMED, snap.kind)
        assertEquals(1000L, snap.amountCents)
    }

    @Test
    fun `mime multipart prefers text plain`() {
        val plain = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("Has realizado un pago de 5,00 EUR a X.".toByteArray())
        val html = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("<b>ruido</b>".toByteArray())
        val msg = GmailMessage(
            id = "mp1",
            payload = GmailPayload(
                mimeType = "multipart/alternative",
                parts = listOf(
                    GmailPayload(
                        mimeType = "text/html",
                        body = GmailPartBody(data = html)
                    ),
                    GmailPayload(
                        mimeType = "text/plain",
                        body = GmailPartBody(data = plain)
                    )
                )
            )
        )
        val text = PaypalMailParser.plainText(msg)!!
        assertTrue(text.contains("5,00 EUR"))
    }

    @Test
    fun `amount parser formats`() {
        assertEquals(11588L, PaypalMailParser.parseAmountToCents("115,88"))
        assertEquals(11588L, PaypalMailParser.parseAmountToCents("115.88"))
        assertEquals(123456L, PaypalMailParser.parseAmountToCents("1.234,56"))
        assertEquals(123456L, PaypalMailParser.parseAmountToCents("1,234.56"))
        // MON-01 semantics: a bare integer is valid whole units (same
        // as the notification pipeline); malformed tokens are unknown.
        assertEquals(11500L, PaypalMailParser.parseAmountToCents("115"))
        assertNull(PaypalMailParser.parseAmountToCents("abc"))
    }

    @Test
    fun `date normalization`() {
        assertEquals("2027-02-15", PaypalMailParser.normalizeDate("15/02/2027"))
        assertEquals("2027-02-15", PaypalMailParser.normalizeDate("15-02-27"))
        assertNull(PaypalMailParser.normalizeDate("32/13/2027"))
    }
}
