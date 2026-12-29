package dev.snapmaker.reloaded.job

import org.junit.Assert.*
import org.junit.Test

class ObservedJobClockTest {
    @Test fun confirmedTransitionsAccumulateTimeWithoutCountingPausedOrResumePendingIntervals() {
        var now = 1000L
        val clock = ObservedJobClock { now }
        clock.update(JobPhase.WORKING)
        now += 100
        clock.update(JobPhase.WORKING) // A repeated telemetry update must not reset the start.
        now += 100
        clock.update(JobPhase.PAUSING)
        now += 50
        clock.update(JobPhase.PAUSED)
        now += 500
        clock.update(JobPhase.RESUMING)
        now += 100
        assertEquals(250L, clock.elapsedMillis())
        clock.update(JobPhase.STOPPING) // Stop from paused must not start a clock.
        now += 100
        assertFalse(clock.running)
        assertEquals(250L, clock.elapsedMillis())
        clock.update(JobPhase.WORKING)
        now += 100
        clock.update(JobPhase.STOPPING)
        now += 50
        clock.update(JobPhase.STOPPED)
        now += 1000
        assertEquals(400L, clock.elapsedMillis())
    }

    @Test fun completionFailureAndDisconnectFreezeTheObservedInterval() {
        for (phase in listOf(JobPhase.COMPLETED, JobPhase.FAILED, JobPhase.UNKNOWN)) {
            var now = 0L
            val clock = ObservedJobClock { now }
            clock.update(JobPhase.WORKING)
            now = 100
            clock.update(phase)
            now = 10000
            assertFalse(clock.running)
            assertEquals(100L, clock.elapsedMillis())
        }
    }

    @Test fun restoreReplacesActiveTimeWithoutCountingTheOfflineGap() {
        var now = 0L
        val clock = ObservedJobClock { now }
        clock.update(JobPhase.WORKING)
        now = 100
        clock.restore(250)
        now += 10000
        clock.update(JobPhase.RECOVERING)
        assertEquals(250L, clock.elapsedMillis())
        clock.update(JobPhase.WORKING)
        now += 50
        assertEquals(300L, clock.elapsedMillis())
        assertThrows(IllegalArgumentException::class.java) { clock.restore(-1) }
    }
}
