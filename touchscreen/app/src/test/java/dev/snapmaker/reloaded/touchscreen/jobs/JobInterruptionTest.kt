package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobState
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.R
import org.junit.Assert.*
import org.junit.Test

class JobInterruptionTest {
    private val job = JobState(true, JobPhase.PAUSED,
        JobIdentity("part.gcode", WorkType.FDM, "", "", 1, 1), issueCode = 3)

    @Test fun resultOverridesThePreviousPauseReasonAndKeepsBothCodes() {
        val door = checkNotNull(job.copy(resultCode = 227).interruption())
        assertFalse(door.refill)
        assertEquals(R.string.issue_door_open, door.title)
        assertEquals(227, door.result)
        assertEquals(3, door.issue)
        // 16 in an action result is NON_HOME. Issue 16 means the door opened.
        assertEquals(R.string.fr_home, job.copy(resultCode = 16).interruption()?.title)
        assertEquals(R.string.issue_door_open, job.copy(issueCode = 16).interruption()?.title)
    }

    @Test fun runoutRequiresRefillOwnershipAndStableJobPhase() {
        val rejected = job.copy(phase = JobPhase.READY, issueCode = null, resultCode = 222)
        assertFalse(checkNotNull(rejected.interruption()).refill)
        assertTrue(checkNotNull(rejected.copy(startRunout = true).interruption()).refill)
        assertTrue(checkNotNull(job.interruption()).refill)
        assertFalse(checkNotNull(job.copy(connected = false).interruption()).refill)
        assertNull(job.copy(phase = JobPhase.RESUMING).interruption())
        assertNull(job.copy(emergencyStopReported = true).interruption())
        assertNull(job.copy(phase = JobPhase.COMPLETED, resultCode = 227).interruption())
    }

    @Test fun rejectedPauseAndResumeRemainVisibleAfterTheControllerRestoresThePreviousPhase() {
        val working = job.copy(phase = JobPhase.WORKING, issueCode = null)
        assertEquals(9, working.copy(resultCode = 9).interruption()?.result)
        assertEquals(R.string.issue_pause_failed, working.copy(issueCode = 15).interruption()?.title)
        val rejected = checkNotNull(job.copy(resultCode = 9).interruption())
        assertFalse(rejected.refill)
        assertEquals(9, rejected.result)
        assertTrue(checkNotNull(job.copy(resultCode = 222).interruption()).refill)
    }

    @Test fun laserActionAndCncStopUseTheCorrectHeadSpecificGuidance() {
        val laser = job.copy(identity = job.identity!!.copy(workType = WorkType.LASER), issueCode = 16)
        assertEquals(R.string.a400_error_tool_head_laser_slanting_toolhead_title,
            laser.copy(resultCode = 230).interruption()?.title)
        assertEquals(R.string.a400_error_tool_head_laser_visible_flames_detected_title,
            laser.copy(resultCode = 236).interruption()?.title)
        val stall = job.copy(identity = job.identity!!.copy(workType = WorkType.CNC), issueCode = 4)
        assertEquals(R.string.machining_job_stall, stall.interruption()?.guidance)
        val stopped = checkNotNull(stall.copy(phase = JobPhase.STOPPED, resultCode = 211).interruption())
        assertNull(stopped.result)
        assertEquals(R.string.issue_stopped_detail, stopped.detail)
    }
}
