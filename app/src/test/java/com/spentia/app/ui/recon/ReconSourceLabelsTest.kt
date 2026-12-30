package com.spentia.app.ui.recon

import com.spentia.app.core.PaymentCapture
import com.spentia.app.core.TrCsvImport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * DEDUP-04c audit fix: source identification must come from each
 * side's real `sourcePackage` — never from its position in the pair
 * and never from a generic last package segment ("app", "mobile").
 */
class ReconSourceLabelsTest {

    private val trPkg = "de.traderepublic.app"
    private val walletPkg = PaymentCapture.WALLET_PKG

    // ---------- pkgLabel ----------

    @Test
    fun `known sources get readable names`() {
        assertEquals("Trade Republic", pkgLabel(trPkg))
        assertEquals("Revolut", pkgLabel("com.revolut.revolut"))
        assertEquals("BBVA", pkgLabel("com.bbva.bbvacontigo"))
        assertEquals("Wallet", pkgLabel(walletPkg))
        assertEquals("PayPal", pkgLabel(PaymentCapture.PAYPAL_PKG))
        assertEquals("Gmail", pkgLabel(PaymentCapture.GMAIL_PKG))
        assertEquals(
            "Extracto Trade Republic",
            pkgLabel(TrCsvImport.SOURCE_PACKAGE)
        )
    }

    @Test
    fun `trade republic never renders as app`() {
        val label = pkgLabel(trPkg)
        assertFalse(label == "app")
        assertFalse(label == trPkg.substringAfterLast('.'))
        assertEquals("Trade Republic", label)
    }

    @Test
    fun `unknown package falls back to its full name`() {
        val unknown = "com.example.somebank"
        // Identifiable: the whole package id, never a generic segment.
        assertEquals(unknown, pkgLabel(unknown))
        assertEquals("com.acme.mobile", pkgLabel("com.acme.mobile"))
        assertEquals("com.acme.app", pkgLabel("com.acme.app"))
    }

    // ---------- sideLabel: orientation independence ----------

    @Test
    fun `bank source labels as Banco on either side`() {
        // Canonical side (usual orientation).
        assertEquals("Banco", sideLabel(trPkg))
        // Absorbed side (reversed orientation): same label — the tag
        // follows the source, not the slot.
        assertEquals("Banco", sideLabel(trPkg))
    }

    @Test
    fun `wallet source labels as Tarjeta on either side`() {
        assertEquals("Tarjeta", sideLabel(walletPkg))
    }

    @Test
    fun `pair labels follow each side's own source`() {
        // Bank <- Wallet orientation.
        assertEquals(
            "Banco" to "Tarjeta",
            sideLabel(trPkg) to sideLabel(walletPkg)
        )
        // Reversed orientation — labels swap with the sources, they
        // are not pinned to canonical/absorbed.
        assertEquals(
            "Tarjeta" to "Banco",
            sideLabel(walletPkg) to sideLabel(trPkg)
        )
    }

    @Test
    fun `unknown package sides resolve via the engine role`() {
        // roleOf treats an unknown package as a financial institution.
        assertEquals("Banco", sideLabel("com.example.somebank"))
        assertEquals("PayPal", sideLabel(PaymentCapture.PAYPAL_PKG))
        assertEquals("Gmail", sideLabel(PaymentCapture.GMAIL_PKG))
    }
}
