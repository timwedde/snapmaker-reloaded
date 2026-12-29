package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.stockClick
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.withTimeout

// A400LaserCalibrationViewModel raises the module from material contact by
// max(focal length, 5 mm) + 1 mm. The selected correction is relative to the
// stored focal length, not to that extra clearance.
internal fun sweepLift(focus: Int) = FixedPoint(focus.coerceAtLeast(5000) + 1000)

internal fun lineFocus(focus: Int, line: Int): FixedPoint? {
    if (line !in 1..21 || focus !in 1..65000) return null
    return (focus + (line - 11) * 500).takeIf { it in 1..65000 }?.let(::FixedPoint)
}

internal fun sweepFits(center: CoordinateInfo, dimensions: MachineDimensions): Boolean {
    if (!center.homed || !center.validFrame()) return false
    val x = center.machinePosition(MotionAxis.X)
    val y = center.machinePosition(MotionAxis.Y)
    val z = center.machinePosition(MotionAxis.Z)
    // hmi_cb_do_auto_focusing uses native positions. It acknowledges before
    // rejecting start Z <= 10 mm, so check the entire envelope before dispatch.
    return x >= 20 && x + 20 <= dimensions.length(MotionAxis.X) &&
        y >= 0 && y + 10 <= dimensions.length(MotionAxis.Y) &&
        z - 5 > 10 && z + 5 <= dimensions.length(MotionAxis.Z)
}

private data class Sweep(val center: CoordinateInfo, val focus: Int)

private suspend fun MachiningMachine.runSweep(wire: ControllerSession, sweep: Sweep, operator: AtomicBoolean) {
    check(guardedLaserOutput && head.deviceId == 2 && modules.none { it.deviceId == 6 })
    machiningCheck(sweepFits(sweep.center, wire.query(ReadOnlyCommands.machineDimensions())), R.string.lsr_out_of_range)
    val checked = System.nanoTime()
    checkLaser(wire, operator, locked = false)
    machiningCheck(wire.laserOffStatus(head.key).focalLengthWord == sweep.focus, R.string.lsr_setting_changed)
    machiningCheck(wire.query(ReadOnlyCommands.coordinates()) == sweep.center, R.string.mc_position)
    val command = laserFocusSweep()
    wire.registerCompletion(checkNotNull(command.completion))
    val reply = withTimeout(90_000) {
        wire.completedCommand(command, guard = {
            guard()
            laserGuard(wire, operator)
            machiningCheck(System.nanoTime() - checked in 0..2_000_000_000L, R.string.mc_wait)
        })
    }
    machiningCheck(reply.result == 0, R.string.mc_command, reply.result)
    wire.laserOffStatus(head.key)
    verifyMotion(sweep.center, wire.query(ReadOnlyCommands.coordinates()), emptyList(), origin = false)
    withTimeout(3000) { wire.nextControllerState() }
    guard()
    laserGuard(wire, operator)
}

@Composable
internal fun ManualFocusSweep(machine: MachiningMachine, verified: (() -> Unit)? = null) {
    check(machine.head.deviceId == 2 && machine.rotary == null)
    val operator = rememberLaserOperator(machine)
    val position = machine.snapshot.coordinates
    val focus = machine.laser()?.focalLengthWord
    val ready = operator != null && machine.canAdjustLaser()
    var prepared by remember(machine, operator) { mutableStateOf<Sweep?>(null) }
    var finished by remember(machine, operator) { mutableStateOf(false) }
    var line by remember(prepared) { mutableIntStateOf(0) }
    var saved by remember(machine) { mutableStateOf<FixedPoint?>(null) }
    val sweep = prepared
    Text(stringResource(R.string.manual_no_sensor))
    if (sweep == null) {
        Text(stringResource(R.string.sweep_touch))
        val lift = sweepLift(focus ?: 0)
        LaserAction(machine, stringResource(R.string.sweep_raise), stringResource(R.string.sweep_lift, lift.units),
            ready && focus != null && focus in 1..65000 && position.validFrame() && position.homed) { wire ->
            saved = null
            machine.checkLaser(wire, checkNotNull(operator), locked = false)
            val baseline = wire.laserOffStatus(machine.head.key).focalLengthWord
            machiningCheck(baseline == focus, R.string.lsr_setting_changed)
            val target = FixedPoint.fromUnits(position.logical(MotionAxis.Z) + lift.units)
            val center = machine.moveChecked(wire, position, listOf(AxisPosition(MotionAxis.Z, target)), idleMotion)
            prepared = Sweep(center, baseline)
        }
    } else {
        if (!finished) {
            Text(stringResource(R.string.sweep_area))
            LaserAction(machine, stringResource(R.string.sweep_burn), stringResource(R.string.sweep_warning),
                ready && position == sweep.center && focus == sweep.focus) { wire ->
                machine.runSweep(wire, sweep, checkNotNull(operator))
                finished = true
            }
        } else {
            Text(stringResource(R.string.sweep_choose))
            for (row in 0..2) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (number in row * 7 + 1..row * 7 + 7) {
                    FilterChip(line == number, stockClick({ line = number }), { Text(number.toString()) },
                        Modifier.weight(1f).heightIn(min = 52.dp), enabled = !machine.busy && lineFocus(sweep.focus, number) != null)
                }
            }
            val value = lineFocus(sweep.focus, line)
            if (value != null) {
                val expected = listOf(FixedPoint(sweep.focus))
                Text(stringResource(R.string.sweep_choice, line, value.units))
                LaserAction(machine, stringResource(R.string.lsr_save), stringResource(R.string.lsr_replace,
                    stringResource(R.string.lsr_focus), "${expected.single().units} mm", "${value.units} mm"),
                    ready && focus == sweep.focus) { wire ->
                    machine.writeLaserSetting(wire, LaserField.FOCUS, expected, listOf(value))
                    machine.guard()
                    saved = value
                    prepared = null
                    finished = false
                    verified?.invoke()
                }
            }
        }
        StockSecondaryButton({ prepared = null; finished = false }, enabled = !machine.busy) {
            Text(stringResource(R.string.sweep_reset))
        }
    }
    LaserResult(machine, saved?.let { stringResource(R.string.lsr_verified, "${it.units} mm") })
}
