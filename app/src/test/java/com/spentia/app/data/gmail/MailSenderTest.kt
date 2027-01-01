package com.spentia.app.data.gmail

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * GMAIL-01b: sender-consistency heuristic (§4.5) — pure unit tests,
 * synthetic headers only.
 */
class MailSenderTest {

    private val goodAr =
        "mx.google.com; " +
            "spf=pass (google.com: domain of service@paypal.com " +
            "designates 66.211.170.87 as permitted sender) " +
            "smtp.mailfrom=paypal.com; " +
            "dkim=pass header.i=@paypal.com; " +
            "dmarc=pass (p=QUARANTINE sp=QUARANTINE dis=NONE) " +
            "header.from=paypal.com"

    private fun msg(from: String, vararg ars: String) = GmailMessage(
        id = "m1",
        labelIds = listOf("INBOX"),
        payload = GmailPayload(
            buildList {
                ars.forEach { add(GmailHeader("Authentication-Results", it)) }
                add(GmailHeader("From", from))
            }
        )
    )

    @Test
    fun `consistent when top AR is google MX and all pass aligned`() {
        assertEquals(
            MailSender.Verdict.CONSISTENT,
            MailSender.verdict(msg("PayPal <service@paypal.com>", goodAr))
        )
    }

    @Test
    fun `from without display name still parses`() {
        assertEquals(
            MailSender.Verdict.CONSISTENT,
            MailSender.verdict(msg("service@paypal.com", goodAr))
        )
    }

    @Test
    fun `unknown sender domain is out of scope`() {
        assertEquals(
            MailSender.Verdict.OUT_OF_SCOPE,
            MailSender.verdict(msg("a@bank.example", goodAr))
        )
    }

    @Test
    fun `missing authentication results is unverified`() {
        assertEquals(
            MailSender.Verdict.UNVERIFIED,
            MailSender.verdict(msg("service@paypal.com"))
        )
    }

    @Test
    fun `non google authserv id is unverified`() {
        val ar = "mail.other-mx.net; spf=pass smtp.mailfrom=paypal.com; " +
            "dkim=pass header.i=@paypal.com; dmarc=pass header.from=paypal.com"
        assertEquals(
            MailSender.Verdict.UNVERIFIED,
            MailSender.verdict(msg("service@paypal.com", ar))
        )
    }

    @Test
    fun `forged pass buried below a failing google AR is ignored`() {
        // Only the TOPMOST AR counts — a sender-seeded pass at depth
        // must never rescue a failing Google result.
        val forged = "mx.google.com; spf=pass smtp.mailfrom=paypal.com; " +
            "dkim=pass header.i=@paypal.com; dmarc=pass header.from=paypal.com"
        val real = "mx.google.com; spf=fail smtp.mailfrom=phish.ru; " +
            "dkim=fail; dmarc=fail header.from=paypal.com"
        assertEquals(
            MailSender.Verdict.UNVERIFIED,
            MailSender.verdict(msg("service@paypal.com", real, forged))
        )
    }

    @Test
    fun `dmarc aligned to another domain is unverified`() {
        val ar = "mx.google.com; spf=pass smtp.mailfrom=paypal.com; " +
            "dkim=pass header.i=@paypal.com; " +
            "dmarc=pass header.from=phish.example"
        assertEquals(
            MailSender.Verdict.UNVERIFIED,
            MailSender.verdict(msg("service@paypal.com", ar))
        )
    }

    @Test
    fun `spf identity of another domain is unverified`() {
        val ar = "mx.google.com; spf=pass smtp.mailfrom=mail.phish.example; " +
            "dkim=pass header.i=@paypal.com; dmarc=pass header.from=paypal.com"
        assertEquals(
            MailSender.Verdict.UNVERIFIED,
            MailSender.verdict(msg("service@paypal.com", ar))
        )
    }

    @Test
    fun `subdomain dkim identity still aligns to sender domain`() {
        val ar = "mx.google.com; spf=pass smtp.mailfrom=paypal.com; " +
            "dkim=pass header.i=@mail.paypal.com; " +
            "dmarc=pass header.from=paypal.com"
        assertEquals(
            MailSender.Verdict.CONSISTENT,
            MailSender.verdict(msg("service@paypal.com", ar))
        )
    }

    @Test
    fun `spf fail inside google AR is unverified`() {
        val ar = "mx.google.com; spf=fail smtp.mailfrom=paypal.com; " +
            "dkim=pass header.i=@paypal.com; dmarc=pass header.from=paypal.com"
        assertEquals(
            MailSender.Verdict.UNVERIFIED,
            MailSender.verdict(msg("service@paypal.com", ar))
        )
    }
}
