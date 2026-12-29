package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.jobs.ExecutableLines
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JobProgressTest {
    @get:Rule val folder = TemporaryFolder()

    private fun executableLines(text: String): ExecutableLines =
        ExecutableLines.read(folder.newFile().apply { writeText(text) }.toPath())

    @Test fun fdmUsesConsumedCommandsAcrossPausesAndRecoveryRewinds() {
        val lines = executableLines("; header\nG28\n\nG1 X1\n; layer\nG1 X2\nM400\n; thumbnail\n; data\n")
        val state = JobState(phase = JobPhase.WORKING, servedThroughLine = 9, consumedLines = 5)
        assertEquals(0.0, JobProgress.fdmFraction(state.copy(consumedLines = 1), lines)!!, 0.0)
        assertEquals(0.5, JobProgress.fdmFraction(state, lines)!!, 0.0)
        assertEquals(0.5, JobProgress.fdmFraction(state.copy(phase = JobPhase.PAUSED), lines)!!, 0.0)
        val rewind = state.copy(phase = JobPhase.RECOVERING, consumedLines = 2)
        assertEquals(0.25, JobProgress.fdmFraction(rewind, lines)!!, 0.0)
        for (count in listOf(7L, 9L, 100L)) {
            assertEquals(0.99, JobProgress.fdmFraction(state.copy(consumedLines = count), lines)!!, 0.0)
        }
    }

    @Test fun fdmNeedsCountsAndCommandsUntilCompletion() {
        val state = JobState(phase = JobPhase.WORKING, consumedLines = 1)
        assertNull(JobProgress.fdmFraction(state, null))
        assertNull(JobProgress.fdmFraction(state, executableLines("; metadata\n")))
        assertNull(JobProgress.fdmFraction(state.copy(consumedLines = null), executableLines("G28\n")))
        assertEquals(1.0, JobProgress.fdmFraction(JobState(phase = JobPhase.COMPLETED), null)!!, 0.0)
    }

    @Test fun fdmScalesPositiveEstimatesAndReservesZeroForCompletion() {
        assertEquals(400L, JobProgress.fdmRemainingSeconds(400, 0.0))
        assertEquals(100L, JobProgress.fdmRemainingSeconds(400, 0.75))
        assertEquals(1L, JobProgress.fdmRemainingSeconds(10, 0.99))
        assertEquals(0L, JobProgress.fdmRemainingSeconds(10, 1.0))
        for (estimate in listOf(null, 0L, -1L)) {
            assertNull(JobProgress.fdmRemainingSeconds(estimate, 0.5))
        }
        for (fraction in listOf(null, -0.1, 1.1, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertNull(JobProgress.fdmRemainingSeconds(400, fraction))
        }
    }

    @Test fun consumedCountsAndStockEstimateKeepTheirUnitsAndUnknownBoundaries() {
        assertEquals(0.75, JobProgress.fraction(3, 4)!!, 0.0)
        assertEquals(1.0, JobProgress.fraction(4, 4)!!, 0.0)
        assertNull(JobProgress.fraction(0, 0))
        assertNull(JobProgress.fraction(null, 4))
        assertNull(JobProgress.fraction(3, null))
        // Native consumption counts physical lines and can exceed the slicer's declaration.
        assertEquals(1.0, JobProgress.fraction(5, 4)!!, 0.0)
        assertEquals(0.0, JobProgress.fraction(-1, 4)!!, 0.0)
        assertEquals(150L, JobProgress.estimatedRemainingSeconds(100, 400, 0.5))
        assertEquals(500L, JobProgress.estimatedRemainingSeconds(100, 400, 0.0))
        assertEquals(0L, JobProgress.estimatedRemainingSeconds(100, 400, 1.0))
        assertNull(JobProgress.estimatedRemainingSeconds(100, null, 0.5))
        assertNull(JobProgress.estimatedRemainingSeconds(100, 400, Double.NaN))
    }
}
