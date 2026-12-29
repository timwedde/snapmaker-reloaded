package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.XyCalibrationPhase
import dev.snapmaker.reloaded.job.XyCalibrationSession
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/** Consume real simulator batches through EOF; never synthesize a completion notification. */
internal suspend fun advanceSimulatedXyPrint(controller: SimulatedJobController, core: XyCalibrationSession,
    ioDispatcher: CoroutineDispatcher) {
    check(core.state.value.phase in setOf(XyCalibrationPhase.PRINTING, XyCalibrationPhase.VERIFYING) &&
        core.state.value.job.phase == JobPhase.WORKING) { "A working simulated print is required" }
    val previousLine = controller.state.value.nextRequestedLine
    check(withContext(ioDispatcher) { controller.advance() }) { "Simulator could not request the next batch" }
    combine(controller.state, core.state) { simulated, reported -> simulated to reported }.first { (simulated, reported) ->
        (!simulated.awaitingBatch && (simulated.completed || simulated.nextRequestedLine > previousLine)) ||
            simulated.error != null || !reported.connected || reported.phase == XyCalibrationPhase.UNKNOWN ||
            reported.job.phase in setOf(JobPhase.FAILED, JobPhase.UNKNOWN)
    }.let { (simulated, reported) ->
        check(simulated.error == null && reported.connected && reported.phase != XyCalibrationPhase.UNKNOWN &&
            reported.job.phase !in setOf(JobPhase.FAILED, JobPhase.UNKNOWN)) {
            simulated.error ?: reported.error ?: "XY print interrupted"
        }
    }
    if (controller.state.value.completed) {
        val reported = core.state.first { it.job.phase in setOf(JobPhase.COMPLETED, JobPhase.FAILED, JobPhase.UNKNOWN) || !it.connected }
        check(reported.job.phase == JobPhase.COMPLETED) { reported.error ?: reported.job.error ?: "XY print did not complete" }
    }
}
