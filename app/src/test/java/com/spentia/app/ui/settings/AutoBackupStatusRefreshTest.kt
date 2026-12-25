package com.spentia.app.ui.settings

import androidx.work.WorkInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which WorkInfo transitions mean the periodic auto-backup worker
 * finished a run. PeriodicWorkRequest never reaches SUCCEEDED — a
 * completed run cycles RUNNING -> ENQUEUED (re-queued for the next
 * period), so observing SUCCEEDED alone would never refresh the
 * "Copia automatica" status line.
 */
class AutoBackupStatusRefreshTest {

    @Test
    fun `periodic run completion triggers refresh`() {
        assertTrue(
            autoBackupRunFinished(
                WorkInfo.State.RUNNING,
                WorkInfo.State.ENQUEUED
            )
        )
    }

    @Test
    fun `a failed or terminal run also wrote its status`() {
        assertTrue(
            autoBackupRunFinished(
                WorkInfo.State.RUNNING,
                WorkInfo.State.FAILED
            )
        )
        assertTrue(
            autoBackupRunFinished(
                WorkInfo.State.RUNNING,
                WorkInfo.State.SUCCEEDED
            )
        )
    }

    @Test
    fun `initial enqueued observation does not refresh`() {
        assertFalse(
            autoBackupRunFinished(null, WorkInfo.State.ENQUEUED)
        )
        assertFalse(autoBackupRunFinished(null, null))
    }

    @Test
    fun `a run starting does not refresh`() {
        assertFalse(
            autoBackupRunFinished(
                WorkInfo.State.ENQUEUED,
                WorkInfo.State.RUNNING
            )
        )
        assertFalse(
            autoBackupRunFinished(
                WorkInfo.State.RUNNING,
                WorkInfo.State.RUNNING
            )
        )
    }

    @Test
    fun `idle steady state does not refresh`() {
        assertFalse(
            autoBackupRunFinished(
                WorkInfo.State.ENQUEUED,
                WorkInfo.State.ENQUEUED
            )
        )
        assertFalse(autoBackupRunFinished(WorkInfo.State.RUNNING, null))
    }
}
