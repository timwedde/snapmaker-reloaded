package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.job.JobPhase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrintCompletionCueTest {
    @Test fun restoredTerminalAndRepeatedObservationsStaySilent() {
        val cue = PrintCompletionCue()
        assertFalse(cue.observe(JobPhase.COMPLETED))
        assertFalse(cue.observe(JobPhase.STOPPED))
        assertFalse(cue.observe(JobPhase.WORKING))
        assertTrue(cue.observe(JobPhase.COMPLETED))
        assertFalse(cue.observe(JobPhase.COMPLETED))
        assertFalse(cue.observe(JobPhase.UNKNOWN))
        assertFalse(cue.observe(JobPhase.COMPLETED))
        assertFalse(cue.observe(JobPhase.READY))
        assertFalse(cue.observe(JobPhase.STOPPED))
        assertFalse(cue.observe(JobPhase.WORKING))
        assertFalse(cue.observe(JobPhase.EMPTY))
        assertFalse(cue.observe(JobPhase.COMPLETED))
    }

    @Test fun reconnectCanConfirmCompletionAndNextPrintGetsItsOwnCue() {
        val cue = PrintCompletionCue()
        assertFalse(cue.observe(JobPhase.WORKING))
        assertFalse(cue.observe(JobPhase.PAUSED))
        assertFalse(cue.observe(JobPhase.UNKNOWN))
        assertTrue(cue.observe(JobPhase.COMPLETED))
        assertFalse(cue.observe(JobPhase.READY))
        assertFalse(cue.observe(JobPhase.WORKING))
        assertFalse(cue.observe(JobPhase.STOPPED))
        assertFalse(cue.observe(JobPhase.STOPPED))
    }
}
