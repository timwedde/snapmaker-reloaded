package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.jobs.ExecutableLines
import kotlin.math.roundToLong

/** AC:a0 counts lines consumed into the command queue, not completed motion. */
object JobProgress {
    /** Recovery can rewind the physical count. Only controller completion confirms motion has finished. */
    fun fdmFraction(state: JobState, lines: ExecutableLines?): Double? {
        if (state.phase == JobPhase.COMPLETED) return 1.0
        val physicalCount = state.consumedLines ?: return null
        if (lines == null || lines.total == 0L) return null
        return (lines.consumed(physicalCount).toDouble() / lines.total).coerceIn(0.0, 0.99)
    }

    /** Scale the slicer estimate by commands remaining, independent of warmup and pause time. */
    fun fdmRemainingSeconds(estimatedSeconds: Long?, fraction: Double?): Long? {
        if (estimatedSeconds == null || estimatedSeconds <= 0 || fraction == null || fraction !in 0.0..1.0)
            return null
        if (fraction == 1.0) return 0L
        return (estimatedSeconds * (1.0 - fraction)).roundToLong().coerceAtLeast(1L)
    }

    /** Stock uses the slicer's declared Lines count and clamps reports to 0–100%. */
    fun fraction(consumedLines: Long?, declaredLines: Long?): Double? =
        if (declaredLines != null && declaredLines > 0 && consumedLines != null)
            (consumedLines.toDouble() / declaredLines).coerceIn(0.0, 1.0) else null

    /** Stock A400 heuristic in seconds, not a planner ETA. Requires a slicer estimate. */
    fun estimatedRemainingSeconds(elapsedSeconds: Long, estimatedSeconds: Long?, fraction: Double?): Long? {
        if (elapsedSeconds < 0 || estimatedSeconds == null || estimatedSeconds < 0 ||
            fraction == null || !fraction.isFinite() || fraction !in 0.0..1.0) return null
        val remaining = 1 - fraction
        return (elapsedSeconds * remaining + estimatedSeconds * remaining * remaining).toLong()
    }
}
