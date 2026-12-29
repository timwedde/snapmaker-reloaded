package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.controller.BedCalibrationGrid
import dev.snapmaker.reloaded.protocol.AxisValue

/** Requested synthetic settings, not flash persistence or calibration-quality evidence. */
data class SimulatedZCalibrationSettings(val nozzleOffset: Double, val compensation: List<Double>, val meshAdjustment: Double)
data class SimulatedZCalibrationState(
    val mode: Int?, val ended: Boolean, val probeEnabled: Boolean, val levelingEnabled: Boolean,
    val downwardCheck: Boolean, val detected: List<Double>,
    val touched: List<Double>, val lastSaveRequest: SimulatedZCalibrationSettings?,
)

/** Native dual-nozzle modes52/53/54. Probe returns are injected; no contact/motion physics. */
internal class SimulatedZCalibration(private val telemetry: SimulatedController, private val toolheadId: Int) {
    var mode: Int? = null
        private set
    val controllerState: Int? get() = when (mode) { 52 -> 35; 53 -> 36; 54 -> 37; else -> null }
    private var ended = false
    private var probeEnabled = false
    private var levelingEnabled = true
    private var downwardCheck = false
    private val detected = FloatArray(2) // Declared synthetic baseline, not measured data.
    private val triggered = FloatArray(2) { 20f }
    private val touched = FloatArray(2) { 20f }
    private val compensation = FloatArray(2)
    private val probeReturns = FloatArray(2) { 20f }
    private var centerMesh = 20f
    private var saved: SimulatedZCalibrationSettings? = null

    fun snapshot() = SimulatedZCalibrationState(mode, ended, probeEnabled, levelingEnabled, downwardCheck,
        detected.map { it.toDouble() }, touched.map { it.toDouble() }, saved)

    fun configureProbe(extruder: Int, z: Double) {
        require(extruder in 0..1 && (z.isNaN() || z.toFloat().isFinite()))
        probeReturns[extruder] = z.toFloat()
    }

    fun configureCenter(z: Double) { require(z.toFloat().isFinite()); centerMesh = z.toFloat() }

    fun enter(requested: Int?, idle: Boolean, levelingAllowed: Boolean): Int {
        val guard = calibrationEnterGuard(idle, levelingAllowed)
        if (guard != 0) return guard
        if (requested !in 52..54 || toolheadId != 13) return 6 // Model boundary: dual only.
        mode = requested
        downwardCheck = false
        return 0 // Native does not clear captures or require homing here.
    }

    private fun clearLiveZ() = telemetry.clearLiveZ()
    private fun z() = telemetry.position(2).toFloat()
    private fun raiseTo(z: Double) = telemetry.moveXYZ(listOf(AxisValue(2, z)))
    private fun center() {
        val (x, y) = BedCalibrationGrid.forSize(3).nominalPosition(5, toolheadId)
        telemetry.moveXYZ(listOf(AxisValue(0, x), AxisValue(1, y), AxisValue(2, 20.0)))
    }
    private fun select(extruder: Int) {
        if (telemetry.isHomed()) telemetry.simulateActiveNozzle(extruder) // Native ignores an unhomed tool-change failure.
    }

    fun detect(extruder: Int?): Int {
        if (mode != 52 && mode != 53) return 10
        if (extruder !in 0..1) return 6 // Native auto indexing is unsafe; manual invalid indices no-op.
        val e = checkNotNull(extruder)
        if (mode == 53) downwardCheck = true
        if (e == 0) {
            clearLiveZ()
            if (!telemetry.isHomed()) return 10
            select(0)
            levelingEnabled = false
            probeEnabled = true
            center()
        } else {
            if (mode == 52 && !telemetry.isHomed()) return 10
            levelingEnabled = false
            probeEnabled = true
            if (mode == 53) touched[0] = z()
            raiseTo(z().toDouble() + 5)
            select(1)
            ended = true
        }
        if (mode == 52) detected[e] = probeReturns[e] // NaN still returns native success.
        return 0
    }

    fun sensor(action: Int?): Int {
        if (mode != 54) return 10
        if (action == null) return 6
        downwardCheck = action in 2..3
        when (action) {
            0 -> {
                clearLiveZ()
                if (!telemetry.isHomed()) return 10
                select(0)
                ended = false
                levelingEnabled = false
                center()
                probeEnabled = true
                triggered[0] = probeReturns[0]
            }
            1 -> {
                probeEnabled = true
                if (triggered[0] < 20) raiseTo(20.0)
                select(1)
                triggered[1] = probeReturns[1]
                if (z() < 20) raiseTo(20.0)
            }
            2 -> probeEnabled = true
            3 -> {
                touched[1] = z()
                probeEnabled = true
                if (touched[1] < 20) raiseTo(20.0)
                select(0)
            }
            else -> return 10
        }
        return 0
    }

    fun exit(save: Boolean, idle: Boolean, levelingAllowed: Boolean): Int {
        if (idle) return 0
        val current = mode ?: return 13
        var result = 0
        if (save && levelingAllowed) {
            if (current == 53) touched[1] = z()
            if (current == 54) touched[0] = z()
            val offset = if (current == 52) (detected[0] + compensation[0]) - (detected[1] + compensation[1])
                else touched[0] - touched[1]
            // Float offset versus double macro constants, including native NaN comparison behavior.
            if (current == 54 && (offset.toDouble() < -1.5 - 1.2 || offset.toDouble() > -1.5 + 1.2)) result = 6
            else {
                if (current == 54) for (e in 0..1) compensation[e] = (touched[e] - 0.1 - triggered[e]).toFloat()
                val adjustment = when (current) {
                    52 -> detected[0] + compensation[0] - centerMesh
                    53 -> touched[0] - centerMesh
                    else -> (touched[0] - 0.1 - centerMesh).toFloat()
                }
                telemetry.applyNozzleOffset(2, offset)
                saved = SimulatedZCalibrationSettings(offset.toDouble(), compensation.map { it.toDouble() }, adjustment.toDouble())
            }
        }
        probeEnabled = false
        levelingEnabled = true
        downwardCheck = false
        telemetry.raiseZForCalibrationExit()
        select(0)
        ended = false
        mode = null
        return if (save && !levelingAllowed) 12 else result
    }
}
