package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockConfirmDialog
import dev.snapmaker.reloaded.touchscreen.settings.NumberInput
import dev.snapmaker.reloaded.touchscreen.stockClick

internal fun MotionAxis.unitLabel() = if (this == MotionAxis.B) "°" else " mm"
internal fun List<AxisPosition>.description() = joinToString("   ") { "${it.axis} ${it.position.units}${it.axis.unitLabel()}" }

@Composable
internal fun MotionAction(machine: MachiningMachine, label: String, description: String,
    enabled: Boolean, modifier: Modifier = Modifier, modes: Set<ControllerMode> = idleMotion,
    action: suspend (ControllerSession) -> Unit) {
    var confirming by remember(machine.head, machine.rotary, machine.snapshot.coordinates, description, enabled) {
        mutableStateOf(false)
    }
    val ready = enabled && !machine.busy && machine.mode in modes
    OutlinedButton(stockClick({ confirming = true }), modifier.heightIn(min = 60.dp), enabled = ready,
        contentPadding = PaddingValues(10.dp)) { Text(label, style = MaterialTheme.typography.titleMedium) }
    if (confirming && ready) MotionConfirmation(description, { confirming = false }) {
        machine.perform(modes = modes) { action(it) }
    }
}

@Composable
internal fun MotionConfirmation(description: String, dismiss: () -> Unit, confirm: () -> Unit) {
    StockConfirmDialog(description, stringResource(R.string.mm_check), stringResource(R.string.confirm_adjustment),
        { dismiss(); confirm() }, dismiss, useStockButtons = true)
}

@Composable
internal fun MotionSetup(machine: MachiningMachine, compact: Boolean = false, modes: Set<ControllerMode> = idleMotion) {
    val initial = machine.snapshot.coordinates
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
        for (axis in HomeAxis.entries) {
            if (compact && axis != HomeAxis.ALL) continue
            val label = if (axis == HomeAxis.ALL) stringResource(R.string.mm_home)
                else stringResource(R.string.mm_home_axis, axis.name)
            MotionAction(machine, label, label, true, Modifier.weight(1f), modes) { machine.homeChecked(it, axis, modes) }
        }
        for (system in CoordinateSystem.entries) {
            if (compact && system == CoordinateSystem.MACHINE) continue
            val label = stringResource(if (system == CoordinateSystem.WORK) R.string.mm_work else R.string.mm_machine)
            val active = initial.coordinateSystem == system.wireValue
            MotionAction(machine, if (active) "● $label" else label, label, !active && initial.validFrame(),
                Modifier.weight(1.4f), modes) { machine.frameChecked(it, initial, system, modes) }
        }
    }
}

@Composable
internal fun AbsolutePosition(machine: MachiningMachine) {
    val axes = if (machine.rotary != null) xyzb else xyz
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)) {
        val frame = stringResource(if (machine.snapshot.coordinates.coordinateSystem == 1) R.string.mm_work else R.string.mm_machine)
        Text(frame, style = MaterialTheme.typography.headlineMedium)
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp)) {
            for (home in listOf(HomeAxis.X, HomeAxis.Y, HomeAxis.Z)) {
                val label = stringResource(R.string.mm_home_axis, home.name)
                MotionAction(machine, label, label, machine.idle, Modifier.weight(1f)) {
                    machine.homeChecked(it, home, idleMotion)
                }
            }
        }
        HorizontalDivider()
        val initial = machine.snapshot.coordinates
        var axis by remember(axes) { mutableStateOf(MotionAxis.X) }
        var target by remember(axis, initial.coordinateSystem) { mutableStateOf("") }
        if (machine.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        machine.errorText()?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text(stringResource(R.string.mm_absolute), style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            for (choice in axes) FilterChip(choice == axis, stockClick({ axis = choice }), { Text(choice.name) },
                Modifier.height(60.dp))
            NumberInput(target, { target = it }, axis.name + axis.unitLabel(), Modifier.weight(1f))
            val position = target.toBigDecimalOrNull()?.let { value ->
                runCatching { FixedPoint(value.movePointRight(3).intValueExact()) }.getOrNull()
            }
            val targets = position?.let { listOf(AxisPosition(axis, it)) }.orEmpty()
            MotionAction(machine, stringResource(R.string.mm_move), stringResource(R.string.mm_move_to, targets.description()),
                initial.homed && initial.validFrame() && targets.isNotEmpty(), Modifier.weight(1f)) {
                machine.moveChecked(it, initial, targets, idleMotion)
            }
        }
    }
}

private val LINEAR_JOG_STEPS = listOf(0.1, 1.0, 10.0, 100.0)
private val ROTARY_JOG_STEPS = listOf(0.2, 1.0, 10.0, 90.0)
private val JOG_DIRECTIONS = listOf(-1, 1)
private val AXIS_B_ONLY = listOf(MotionAxis.B)

@Composable
private fun JogOriginButton(
    machine: MachiningMachine,
    initial: dev.snapmaker.reloaded.protocol.CoordinateInfo,
    modes: Set<ControllerMode>,
    enabled: Boolean,
    selected: List<MotionAxis>,
    modifier: Modifier,
) {
    val label = stringResource(R.string.mm_zero, selected.joinToString(""))
    MotionAction(machine, label, stringResource(R.string.mm_store, label), enabled, modifier, modes) { wire ->
        machine.originChecked(wire, initial, selected.map { AxisPosition(it, FixedPoint(0)) }, modes)
    }
}

@Composable
internal fun MachiningJog(machine: MachiningMachine, modes: Set<ControllerMode>,
    originAxes: List<MotionAxis> = emptyList(), allOrigin: Boolean = false,
    onlyAxis: MotionAxis? = null, allowRotary: Boolean = true) {
    val axes = remember(machine.rotary, onlyAxis, allowRotary) {
        (if (allowRotary && machine.rotary != null) xyzb else xyz).filter { onlyAxis == null || it == onlyAxis }
    }
    val initial = machine.snapshot.coordinates
    val valid = initial.validFrame()
    val ready = valid && initial.homed
    val work = initial.coordinateSystem == 1
    var step by remember { mutableIntStateOf(0) }
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
            for (index in LINEAR_JOG_STEPS.indices) {
                val label = when {
                    axes == AXIS_B_ONLY -> "${ROTARY_JOG_STEPS[index]}°"
                    MotionAxis.B in axes -> "${LINEAR_JOG_STEPS[index]} mm / ${ROTARY_JOG_STEPS[index]}°"
                    else -> "${LINEAR_JOG_STEPS[index]} mm"
                }
                FilterChip(step == index, stockClick({ step = index }), { Text(label) }, Modifier.weight(1f).height(60.dp))
            }
        }
        for (axis in axes) Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            val value = if (valid) initial.logical(axis).toString() else "—"
            Text("$axis  $value${axis.unitLabel()}", Modifier.weight(1.6f), style = MaterialTheme.typography.titleLarge)
            for (direction in JOG_DIRECTIONS) {
                val delta = direction * (if (axis == MotionAxis.B) ROTARY_JOG_STEPS else LINEAR_JOG_STEPS)[step]
                val targets = if (ready) runCatching {
                    listOf(AxisPosition(axis, FixedPoint.fromUnits(initial.logical(axis) + delta)))
                }.getOrNull().orEmpty() else emptyList()
                MotionAction(machine, axis.name + if (direction < 0) " −" else " +",
                    stringResource(R.string.mm_move_to, targets.description()), targets.isNotEmpty(),
                    Modifier.weight(1f), modes) { machine.moveChecked(it, initial, targets, modes) }
            }
            if (axis in originAxes) JogOriginButton(machine, initial, modes, ready && work && axis in axes, listOf(axis), Modifier.weight(1.2f))
        }
        if (modes != idleMotion && (!ready || !work) && onlyAxis == null) MotionSetup(machine, compact = true, modes = modes)
        if (!ready) Text(stringResource(R.string.mm_require_home))
        else if (!work && originAxes.isNotEmpty()) Text(stringResource(R.string.mm_require_work))
        if (allOrigin && originAxes.isNotEmpty()) JogOriginButton(machine, initial, modes, ready && work && axes.containsAll(originAxes), originAxes, Modifier.fillMaxWidth())
    }
}
