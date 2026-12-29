package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.protocol.AxisValue
import dev.snapmaker.reloaded.controller.BedCalibrationGrid

/** Synthetic accepted samples, before compensation/interpolation; no flash durability claim. */
data class SimulatedManualBedCalibrationState(
    val active: Boolean,
    val grid: Int,
    val currentPoint: Int?,
    val visitCount: Int,
    val lastAcceptedSamples: List<Double>?,
)

/** bed_level.cpp manual mode only. Retains the source's duplicate-count and stale-sample behavior. */
internal class SimulatedManualBedCalibration(private val telemetry: SimulatedController, private val toolheadId: Int) {
    var active = false
        private set
    private var layout = BedCalibrationGrid.forSize(3) // Synthetic default mesh.
    private val grid get() = layout.grid
    private var currentPoint: Int? = null
    private var visitCount = 0
    private val samples = DoubleArray(121) { 20.0 }
    private var saved: List<Double>? = null

    fun snapshot() = SimulatedManualBedCalibrationState(active, grid, currentPoint, visitCount, saved?.toList())

    fun enter(mode: Int?, idle: Boolean, levelingAllowed: Boolean): Int {
        // Native M204 S1000 precedes these guards; acceleration is outside this synthetic model.
        if (!idle) return 11
        if (!levelingAllowed) return 14
        if (mode != 3) return 6
        active = true
        return 0
    }

    fun startResult(dimension: Int?, levelingAllowed: Boolean): Int = when {
        !active -> 11
        dimension == null || dimension !in 2..11 -> 6
        !telemetry.isHomed() -> 10
        !levelingAllowed -> 14
        else -> 0
    }

    fun start(dimension: Int) {
        layout = BedCalibrationGrid.forSize(dimension)
        currentPoint = null
        visitCount = 0
        // Native clear also saves settings; cancellation does not restore these offsets.
        telemetry.clearLiveZ()
    }

    fun point(id: Int?): Int {
        if (!active) return 11
        if (id == null) return 6
        val zLimit = if (toolheadId == 13) 20.0 else 34.0
        // Source executes the point-1 reset on EVERY request, before previous-point capture.
        if (id == 1) {
            telemetry.simulateActiveNozzle(0)
            telemetry.moveXYZ(listOf(AxisValue(2, zLimit)))
        }
        if (id !in 1..grid * grid) return 0
        currentPoint?.let {
            samples[it - 1] = telemetry.position(2)
            telemetry.moveXYZ(listOf(AxisValue(2, minOf(telemetry.position(2) + 3, zLimit))))
        }
        visitCount = (visitCount + 1) and 255 // Native manual_leveling_point_sum is uint8.
        currentPoint = id
        val (x, y) = layout.nominalPosition(id, toolheadId)
        telemetry.moveXYZ(listOf(AxisValue(0, x), AxisValue(1, y)))
        return 0
    }

    fun exit(save: Boolean, idle: Boolean, levelingAllowed: Boolean): Int {
        if (idle) return 0
        if (!active) return 13 // E_INVALID_STATE; other calibration modes are outside this model.
        var result = 0
        if (save && levelingAllowed) {
            // Safely reject the source's out-of-bounds write when no point was selected.
            val point = currentPoint
            if (point == null) result = 10
            else {
                samples[point - 1] = telemetry.position(2)
                if (visitCount != grid * grid) result = 10
                else saved = samples.take(grid * grid)
            }
        }
        telemetry.moveXYZ(listOf(AxisValue(2, minOf(telemetry.position(2) + 100, 400.0))))
        active = false
        if (save && !levelingAllowed) result = 12
        return result
    }
}
