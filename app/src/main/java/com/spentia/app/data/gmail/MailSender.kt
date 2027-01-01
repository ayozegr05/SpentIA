package com.spentia.app.data.gmail

/**
 * GMAIL-01b: sender-consistency heuristic (GMAIL-01 §4.5).
 *
 * `From:` alone is spoofable text, so scope (`from:` in the query)
 * never proves provenance. The only signal available is the TOPMOST
 * `Authentication-Results` header — receivers prepend theirs, so the
 * first one is the one Google's MX wrote — and it must declare
 * `authserv-id` `mx.google.com` plus spf/dkim/dmarc `pass` aligned to
 * the exact From domain. A `pass` belonging to another identity does
 * not count.
 *
 * The verdict is deliberately named "consistent", never "verified":
 * the API returns headers as opaque text, so a message injected or
 * imported into the mailbox (no transit through Google's MX) can
 * still carry a forged AR on top. That residual risk is why the
 * design caps the consequence at review items — and why observation
 * mode only logs.
 */
object MailSender {

    /** Financial sender domains the bootstrap query and the sender
     *  filter share. Configurable later; PayPal only for now. */
    val KNOWN_DOMAINS = setOf("paypal.com", "paypal.es")

    private const val GOOGLE_AUTHSERV_ID = "mx.google.com"

    enum class Verdict {
        /** Full §4.5 rule satisfied. */
        CONSISTENT,
        /** From domain is not a known financial sender. */
        OUT_OF_SCOPE,
        /** Known sender but provenance not established — missing or
         *  non-Google topmost AR, or a pass chain not aligned to the
         *  exact From domain. */
        UNVERIFIED
    }

    /** Extracts the bare domain from a `From:` header value
     *  (`"Name" <a@b.c>` or `a@b.c`). */
    fun fromDomain(fromHeader: String?): String? {
        val raw = fromHeader ?: return null
        val addr = raw.substringAfterLast('<')
            .substringBefore('>')
            .substringAfterLast('<')
        val at = addr.lastIndexOf('@')
        if (at < 0 || at == addr.length - 1) return null
        return addr.substring(at + 1).trim().lowercase()
    }

    /** Whether [domain] is a known financial sender — exact match only. */
    fun isKnownSender(domain: String?): Boolean = domain in KNOWN_DOMAINS

    /**
     * The AR candidate: the FIRST `Authentication-Results` header in
     * the message (receivers prepend, so index 0 is Google's). All
     * deeper headers belong to the sender's hands and are ignored —
     * a forged `pass` seeded low in the chain never counts.
     */
    fun verdict(msg: GmailMessage): Verdict {
        val domain = fromDomain(msg.header("From").firstOrNull())
        if (!isKnownSender(domain)) return Verdict.OUT_OF_SCOPE
        val top = msg.header("Authentication-Results").firstOrNull()
            ?: return Verdict.UNVERIFIED
        return if (passes(top, domain!!)) Verdict.CONSISTENT
        else Verdict.UNVERIFIED
    }

    /**
     * Evaluates one AR header body: `authserv-id` must be Google's MX
     * and each of spf/dkim/dmarc must show `pass` with an identity
     * aligned to [domain] (exact or subdomain — `header.i=@x.paypal.com`
     * aligns to `paypal.com`). An absent or foreign identity fails.
     */
    internal fun passes(ar: String, domain: String): Boolean {
        val authserv = ar.substringBefore(';').trim().lowercase()
        if (authserv != GOOGLE_AUTHSERV_ID) return false
        val rest = ar.substringAfter(';', "")
        return spfAligned(rest, domain) &&
            dkimAligned(rest, domain) &&
            dmarcAligned(rest, domain)
    }

    private fun aligned(identity: String?, domain: String): Boolean {
        val d = identity?.trim()?.lowercase()
            ?.substringAfter('@') ?: return false
        return d == domain || d.endsWith(".$domain")
    }

    private fun method(ar: String, name: String): MatchResult? =
        Regex("""\b$name\s*=\s*(\w+)""").find(ar)

    private fun prop(ar: String, name: String): String? =
        Regex("""\b$name\s*=\s*([\w.@+-]+)""").find(ar)?.groupValues?.get(1)

    private fun spfAligned(ar: String, domain: String): Boolean {
        if (method(ar, "spf")?.groupValues?.get(1) != "pass") return false
        return aligned(prop(ar, "smtp.mailfrom"), domain)
    }

    private fun dkimAligned(ar: String, domain: String): Boolean {
        if (method(ar, "dkim")?.groupValues?.get(1) != "pass") return false
        val identity = prop(ar, "header.i") ?: prop(ar, "header.d")
        return aligned(identity, domain)
    }

    private fun dmarcAligned(ar: String, domain: String): Boolean {
        if (method(ar, "dmarc")?.groupValues?.get(1) != "pass") return false
        return aligned(prop(ar, "header.from"), domain)
    }
}
