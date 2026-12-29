package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.job.JobPhase

/** One cue for a live print's terminal transition, never for restored records or UI entry. */
internal class PrintCompletionCue {
    private var active = false

    fun observe(phase: JobPhase): Boolean {
        when (phase) {
            JobPhase.WORKING, JobPhase.PAUSED -> active = true
            JobPhase.COMPLETED, JobPhase.STOPPED -> {
                val play = active && phase == JobPhase.COMPLETED
                active = false
                return play
            }
            JobPhase.EMPTY, JobPhase.READY -> active = false
            else -> Unit // A reconnect can confirm the outcome of an already observed print.
        }
        return false
    }
}
