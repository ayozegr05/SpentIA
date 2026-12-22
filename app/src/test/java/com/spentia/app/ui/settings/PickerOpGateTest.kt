package com.spentia.app.ui.settings

import com.spentia.app.ui.settings.PickerOpGate.Picker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ownership rules for the single-operation gate used by the backup
 * buttons: one owner at a time across the whole cycle (start, picker,
 * read/write, result/cancel), and stale tokens or callbacks can never
 * touch a later operation.
 */
class PickerOpGateTest {

    @Test
    fun `second arm is rejected while the gate is busy`() {
        val gate = PickerOpGate()
        val a = gate.arm()
        assertNotNull(a)
        assertNull(gate.arm())
        // Still rejected while A waits on its picker.
        gate.handOff(a!!, Picker.EXPORT)
        gate.settle(a)
        assertNull(gate.arm())
        assertTrue(gate.busy)
    }

    @Test
    fun `codex probe - release A cannot free B`() {
        val gate = PickerOpGate()
        val a = gate.arm()!!
        gate.handOff(a, Picker.EXPORT)
        gate.settle(a)
        // arm B while A's picker is open: rejected, A keeps ownership.
        assertNull(gate.arm())
        gate.release(a)
        assertFalse(gate.busy)

        val b = gate.arm()!!
        // A late duplicate release of A must not free B.
        gate.release(a)
        assertTrue(gate.busy)
        gate.settle(b)
        assertFalse(gate.busy)
    }

    @Test
    fun `stale picker callback does not release a new operation`() {
        val gate = PickerOpGate()
        val a = gate.arm()!!
        gate.handOff(a, Picker.EXPORT)
        assertEquals(a, gate.pickerOwner(Picker.EXPORT))
        gate.release(a)

        val b = gate.arm()!!
        gate.handOff(b, Picker.IMPORT)
        // An old export callback finds no owner for its picker.
        assertNull(gate.pickerOwner(Picker.EXPORT))
        // B's own picker resolves to B only.
        assertEquals(b, gate.pickerOwner(Picker.IMPORT))
        assertTrue(gate.busy)

        // Before any handoff, no picker callback owns anything.
        gate.release(b)
        val c = gate.arm()!!
        assertNull(gate.pickerOwner(Picker.EXPORT))
        assertNull(gate.pickerOwner(Picker.IMPORT))
        gate.settle(c)
    }

    @Test
    fun `stale handOff and settle do not alter the current owner`() {
        val gate = PickerOpGate()
        val a = gate.arm()!!
        gate.settle(a)
        val b = gate.arm()!!
        assertNotEquals(a, b)

        gate.handOff(a, Picker.EXPORT)
        assertNull(gate.pickerOwner(Picker.EXPORT))
        gate.settle(a)
        assertTrue(gate.busy)

        // B handed to its picker: a stale settle(A) still cannot end it,
        // and B's own settle keeps it held for the callback.
        gate.handOff(b, Picker.EXPORT)
        gate.settle(a)
        gate.settle(b)
        assertTrue(gate.busy)
        assertEquals(b, gate.pickerOwner(Picker.EXPORT))
        gate.release(b)
        assertFalse(gate.busy)
    }

    @Test
    fun `normal cycle, picker cancel and failure all release`() {
        val gate = PickerOpGate()

        // Normal: start -> picker -> write -> callback release.
        val ok = gate.arm()!!
        gate.handOff(ok, Picker.EXPORT)
        gate.settle(ok)
        assertTrue(gate.busy)
        gate.release(gate.pickerOwner(Picker.EXPORT)!!)
        assertFalse(gate.busy)

        // Picker cancelled (uri == null): same callback release.
        val cancel = gate.arm()!!
        gate.handOff(cancel, Picker.IMPORT)
        gate.release(gate.pickerOwner(Picker.IMPORT)!!)
        assertFalse(gate.busy)

        // Failure or cancellation before the picker opened.
        val fail = gate.arm()!!
        gate.settle(fail)
        assertFalse(gate.busy)
    }

    @Test
    fun `after A completes a new operation B can start`() {
        val gate = PickerOpGate()
        val a = gate.arm()!!
        gate.handOff(a, Picker.IMPORT)
        gate.release(a)

        val b = gate.arm()
        assertNotNull(b)
        assertNotEquals(a, b)
        assertTrue(gate.busy)
        gate.settle(b!!)
        assertFalse(gate.busy)
    }

    @Test
    fun `SAF callback after recreation resumes a recoverable export`() {
        // The ViewModel-scoped gate survives the recreation: the
        // picker result still resolves to its owner token.
        val gate = PickerOpGate()
        val a = gate.arm()!!
        gate.handOff(a, Picker.EXPORT)

        // "New composition" — same gate instance.
        val op = gate.pickerOwner(Picker.EXPORT)
        assertEquals(SafPickerOutcome.PROCEED, safPickerOutcome(op, awaiting = true))

        // The callback resumes worker ownership, writes, releases.
        gate.resume(op!!)
        assertNull(gate.pickerOwner(Picker.EXPORT))
        assertTrue(gate.busy)
        gate.release(op)
        assertFalse(gate.busy)
    }

    @Test
    fun `SAF callback without a recoverable op reports and frees nothing`() {
        // Process death: fresh gate (ViewModel gone) but the saveable
        // flag says a picker was awaiting its result.
        val gate = PickerOpGate()
        val op = gate.pickerOwner(Picker.EXPORT)
        assertEquals(
            SafPickerOutcome.REPORT_LOST,
            safPickerOutcome(op, awaiting = true)
        )
        // Zero writes, zero state changes: the gate stays free and a
        // later operation works normally.
        assertFalse(gate.busy)
        val b = gate.arm()!!
        gate.settle(b)
        assertFalse(gate.busy)
    }

    @Test
    fun `stale callback without pending op is ignored`() {
        val gate = PickerOpGate()
        assertEquals(
            SafPickerOutcome.IGNORE,
            safPickerOutcome(gate.pickerOwner(Picker.EXPORT), awaiting = false)
        )
        // It cannot touch a newer operation either.
        val b = gate.arm()!!
        gate.release(gate.pickerOwner(Picker.IMPORT) ?: -1L)
        assertTrue(gate.busy)
        gate.settle(b)
        assertFalse(gate.busy)
    }

    @Test
    fun `orphaned worker is abandoned but a pending picker is not`() {
        val gate = PickerOpGate()

        // Dead worker before the picker opened (job cancelled by the
        // destroyed composition): reconcile frees the gate.
        val a = gate.arm()!!
        assertTrue(gate.abandonIfOrphaned(workerAlive = false))
        assertFalse(gate.busy)

        // Still running worker: not orphaned.
        val b = gate.arm()!!
        assertFalse(gate.abandonIfOrphaned(workerAlive = true))
        assertTrue(gate.busy)

        // Handed to the SAF picker: the callback may still arrive —
        // never abandoned even with no live worker.
        gate.handOff(b, Picker.EXPORT)
        assertFalse(gate.abandonIfOrphaned(workerAlive = false))
        assertTrue(gate.busy)
        gate.release(b)
        assertFalse(gate.busy)
    }
}
