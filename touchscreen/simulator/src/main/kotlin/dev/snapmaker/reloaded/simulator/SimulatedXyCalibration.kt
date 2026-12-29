package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.protocol.AxisValue
import dev.snapmaker.reloaded.protocol.SacpFrame

internal fun calibrationEnterGuard(idle: Boolean, levelingAllowed: Boolean): Int = when {
    !idle -> 11
    !levelingAllowed -> 14
    else -> 0
}

internal fun bedCalibrationStartGuard(
    active: Boolean,
    grid: Int?,
    homed: Boolean,
    levelingAllowed: Boolean,
): Int = when {
    !active -> 11
    grid == null || grid !in 2..11 -> 6
    !homed -> 10
    !levelingAllowed -> 14
    else -> 0
}

internal fun SimulatedController.raiseZForCalibrationExit() {
    moveXYZ(listOf(AxisValue(2, minOf(position(2) + 100, 400.0))))
}

private val XY_COMPLETE_ISSUES = setOf(0, 4, 12, 20)
private val XY_PAUSE_ISSUES = setOf(1, 3, 16, 17, 18, 19)
private val XY_PRINT_ORIGIN_STATES = setOf(1, 2, 3, 4, 10)
private val XY_BUSY_STATES = setOf(3, 10, 32)
private val XY_STOP_ALLOWED_STATES = setOf(2, 4, 7, 10, 32, 68)

/** Native mode101 owns a real job; this models statuses, never calibration motion or storage. */
internal class SimulatedXyCalibration {
    // bed_level.cpp mode101 and job_ctrl.cpp's status_before_start are distinct lifetimes.
    var controllerState: Int? = null
        private set
    private var printOrigin = false

    fun handles(frame: SacpFrame, otherCalibrationActive: Boolean): Boolean =
        (frame.commandId == 0 && frame.payload.singleOrNull()?.toInt()?.and(255) == 101) ||
            (frame.commandId == 6 && controllerState != null && !otherCalibrationActive)

    fun enter(value: Int?, idle: Boolean, levelingAllowed: Boolean): Int {
        if (value != 101) return 6
        val guard = calibrationEnterGuard(idle, levelingAllowed)
        if (guard != 0) return guard
        controllerState = 31
        return 0
    }

    fun exit(value: Int?, currentState: Int, levelingAllowed: Boolean): Int = when {
        value == null -> 6
        currentState == 0 -> 0
        currentState !in 31..37 && !(printOrigin && currentState in XY_PRINT_ORIGIN_STATES) -> 13
        currentState in XY_BUSY_STATES -> 10
        else -> {
            // Neither save nor cancel rolls back the already-written module/RAM offsets.
            controllerState = 0
            // Native exit does not clear JobCtrl's saved start origin, even when paused.
            if (value != 0 && !levelingAllowed) 12 else 0
        }
    }

    fun canStart(currentState: Int, hasReplacementPowerDomains: Boolean): Boolean =
        (controllerState == null && !hasReplacementPowerDomains) || currentState == 0 || currentState == 31

    fun canStartWhileJobActive(): Boolean = controllerState == 0 || controllerState == 31

    fun onJobStart(currentState: Int) {
        printOrigin = currentState == 31
        controllerState = if (printOrigin) 32 else null
    }

    fun onJobPause() {
        if (printOrigin) controllerState = 4
    }

    fun canResume(currentState: Int): Boolean =
        controllerState == null || currentState == 4 || currentState == 9

    fun onJobResume() {
        if (printOrigin) controllerState = 32
    }

    fun canStop(currentState: Int): Boolean =
        controllerState == null || currentState in XY_STOP_ALLOWED_STATES

    fun onJobStop() {
        if (printOrigin) {
            controllerState = 31
            printOrigin = false
        }
    }

    fun onIssue(code: Int) {
        if (!printOrigin) return
        when (code) {
            in XY_COMPLETE_ISSUES -> { controllerState = 31; printOrigin = false }
            in XY_PAUSE_ISSUES -> controllerState = 4
            21 -> controllerState = 32
        }
    }
}
