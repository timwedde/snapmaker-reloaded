package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.controller.AutoBedProbeProgress
import dev.snapmaker.reloaded.controller.BedCalibrationGrid
import dev.snapmaker.reloaded.controller.BedProbeProgress
import dev.snapmaker.reloaded.protocol.AxisValue

/** Raw fixture samples only: acceptance is not compensation, a valid mesh or flash durability. */
data class SimulatedAutoBedCalibrationState(
    val active: Boolean,
    val grid: Int,
    val running: Boolean,
    /** Native ended flag is also set after a failed probe. */
    val ended: Boolean,
    val abortRequested: Boolean,
    val aborted: Boolean,
    val failed: Boolean,
    val reportedPoints: Int,
    val successfulSamples: Map<Int, Double>,
    val lastAcceptedSamples: List<Double>?,
)

/** Deterministic bed_level.cpp auto-mode state; caller owns wire reports and explicit steps. */
internal class SimulatedAutoBedCalibration(private val telemetry: SimulatedController) {
    var active = false
        private set
    var running = false
        private set
    var abortRequested = false
        private set
    private var ended = false
    private var aborted = false
    private var failed = false
    private var layout = BedCalibrationGrid.forSize(3)
    private var progress = AutoBedProbeProgress(3)
    private val samples = linkedMapOf<Int, Double>()
    private var accepted: List<Double>? = null

    fun snapshot() = SimulatedAutoBedCalibrationState(active, layout.grid, running, ended,
        abortRequested, aborted, failed, progress.reportedPoints, samples.toMap(), accepted?.toList())

    fun enter(idle: Boolean, levelingAllowed: Boolean): Int {
        val guard = calibrationEnterGuard(idle, levelingAllowed)
        if (guard != 0) return guard
        active = true
        return 0
    }

    fun startResult(grid: Int?, levelingAllowed: Boolean): Int =
        bedCalibrationStartGuard(active, grid, telemetry.isHomed(), levelingAllowed)

    fun start(grid: Int) {
        layout = BedCalibrationGrid.forSize(grid)
        progress = AutoBedProbeProgress(grid)
        samples.clear()
        ended = false
        aborted = false
        failed = false
        abortRequested = false
        running = true
        telemetry.clearLiveZ()
        telemetry.simulateActiveNozzle(0)
        telemetry.moveXYZ(listOf(AxisValue(2, 20.0)))
    }

    fun abort(): Int = when {
        !active -> 13
        abortRequested -> 11
        !running -> 10
        else -> { abortRequested = true; 0 }
    }

    fun finishAbort() {
        check(running && abortRequested)
        running = false
        abortRequested = false
        aborted = true
        ended = false
    }

    /** NaN reproduces native failure without a terminal A0:A1 report. */
    fun advance(sampleZ: Double): Int? {
        check(running && !abortRequested)
        require(!sampleZ.isInfinite())
        if (sampleZ.isNaN()) {
            running = false
            failed = true
            ended = true // Outer native callback sets this even after reset_bed_level().
            return null
        }
        val point = layout.pointsInOrder[progress.reportedPoints]
        samples[point] = sampleZ
        progress.observe(BedProbeProgress(0, point, 0))
        if (progress.allPointsReported) {
            running = false
            ended = true
        }
        // Probe travel, offsets and PROBE_PT_RAISE cannot be inferred from measured Z alone.
        return point
    }

    fun exit(save: Boolean, idle: Boolean, levelingAllowed: Boolean): Int {
        if (idle) return 0
        if (!active) return 13
        check(!running)
        // Native may save reset/default data after failure. Never label that accepted samples.
        if (save && levelingAllowed && ended && !failed && progress.allPointsReported)
            accepted = (1..layout.totalPoints).map { samples.getValue(it) }
        telemetry.raiseZForCalibrationExit()
        ended = false
        active = false
        return if (save && !levelingAllowed) 12 else 0
    }
}
