package com.spentia.app.ui.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Release rules for the single-operation gate used by the backup
 * buttons: the busy flag must survive the SAF picker and be freed on
 * every exit — success, error, launch failure and cancellation.
 */
class PickerOpGateTest {

    @Test
    fun `failure before the picker releases the gate`() {
        val gate = PickerOpGate()
        gate.arm()
        // exportBackup() threw or returned null before launch() —
        // the finally's settle() must free the gate.
        gate.settle()
        assertFalse(gate.busy)
    }

    @Test
    fun `launch failure without handoff releases the gate`() {
        val gate = PickerOpGate()
        gate.arm()
        // launch() threw before handOff() — settle() releases.
        gate.settle()
        assertFalse(gate.busy)
    }

    @Test
    fun `an open picker keeps the gate busy until the callback`() {
        val gate = PickerOpGate()
        gate.arm()
        gate.handOff()
        // The coroutine body finished but the picker is still
        // pending — settle() must NOT release here.
        gate.settle()
        assertTrue(gate.busy)
        // The launcher callback owns the release: SAF write done
        // or the user cancelled — both free the gate.
        gate.release()
        assertFalse(gate.busy)
    }

    @Test
    fun `picker cancellation frees the gate`() {
        val gate = PickerOpGate()
        gate.arm()
        gate.handOff()
        gate.settle()
        gate.release() // uri == null in the callback
        assertFalse(gate.busy)
    }

    @Test
    fun `a new operation works after failure or cancel`() {
        val gate = PickerOpGate()
        gate.arm()
        gate.settle()
        assertFalse(gate.busy)

        // Reuse after a failure: arm() must reset the handoff state
        // or a later settle() would wrongly keep the gate held.
        gate.arm()
        gate.settle()
        assertFalse(gate.busy)

        gate.arm()
        gate.handOff()
        gate.settle()
        gate.release()
        assertFalse(gate.busy)
    }
}
