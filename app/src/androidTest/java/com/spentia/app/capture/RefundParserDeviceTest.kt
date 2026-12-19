package com.spentia.app.capture

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.spentia.app.data.parser.NotificationParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * FX-01 audit r4c — device-side regression.
 *
 * Android implements java.util.regex via ICU, which requires
 * lookbehinds with a bounded maximum length. The r4b fix used an
 * unbounded "(?<!\bno\s+)" lookbehind that compiled on the JVM (and
 * therefore in Robolectric/CI) but could fail on device; the r4c
 * rewrite removes lookbehinds entirely and vetoes negations by match
 * position.
 *
 * CI limitation: the GitHub workflow runs JVM unit tests only (no
 * emulator), so this test exercises the real ICU path only when run
 * on a device/emulator (`connectedDebugAndroidTest`). Its presence
 * here proves the patterns are device-verifiable; the same cases are
 * also covered end-to-end by Fx01IntegrityTest on the JVM.
 */
@RunWith(AndroidJUnit4::class)
class RefundParserDeviceTest {

    @Test
    fun refundPatternsCompileAndClassifyOnDevice() {
        // Compiling the object alone exercises every regex under ICU —
        // any PatternSyntaxException fails here, not in production.
        assertTrue(
            NotificationParser.hasCompletedRefundEvidence(
                "Te hemos devuelto 30,00 €"
            )
        )
        assertFalse(
            NotificationParser.hasCompletedRefundEvidence(
                "No  te hemos devuelto 30,00 €"
            )
        )
        assertTrue(
            NotificationParser.detectMovementClass("No  te hemos devuelto 30,00 €")
                is NotificationParser.MovementClass.PendingRefund
        )
        assertEquals(
            NotificationParser.MovementClass.Classified("REFUND"),
            NotificationParser.detectMovementClass(
                "Aún no procesada tu reclamación, pero te hemos devuelto 30,00 €"
            )
        )
        assertEquals(
            NotificationParser.MovementClass.Classified("EXPENSE"),
            NotificationParser.detectMovementClass(
                "Has pagado 5,00 € por la devolución realizada"
            )
        )
    }
}
