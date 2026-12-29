package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.touchscreen.motion.Guide
import dev.snapmaker.reloaded.touchscreen.motion.TechnicalGuide
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.*
import dev.snapmaker.reloaded.touchscreen.R
import kotlinx.coroutines.withTimeout

private val calibration = setOf(ControllerMode.CNC_CALIBRATION)

private enum class CncStep(val title: Int, val hint: Int) {
    BASIC(R.string.cnc_basic, R.string.cnc_basic_hint),
    ADVANCED(R.string.cnc_advanced, R.string.cnc_advanced_hint),
    FIRST(R.string.cnc_change, R.string.cnc_first),
    REPLACE(R.string.cnc_change, R.string.cnc_replace),
    SECOND(R.string.cnc_change, R.string.cnc_second),
    SAVED(R.string.cnc_saved, R.string.cnc_saved_hint),
}

@Composable
private fun CncGuide(machine: MachiningMachine, step: CncStep, controls: @Composable () -> Unit) {
    val rotary = machine.rotary != null
    val highPower = machine.head.deviceId == 15
    val media = Modifier.fillMaxWidth().height(260.dp)
    if (step == CncStep.ADVANCED || step == CncStep.SAVED) {
        Text(stringResource(step.hint), style = MaterialTheme.typography.titleLarge)
        controls()
        return
    }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(24.dp), Alignment.CenterVertically) {
        Column(Modifier.width(400.dp), Arrangement.spacedBy(16.dp)) {
            if (step == CncStep.BASIC) {
                TechnicalGuide(if (highPower) Guide.CNC_200W else Guide.CNC_50W, media)
            } else {
                val illustration = when {
                    step != CncStep.REPLACE -> if (rotary) R.drawable.stock_cnc_four_axis_bit_assistant_touch_material
                        else R.drawable.stock_cnc_bit_assistant_touch_material
                    highPower && rotary -> R.drawable.stock_cnc_200w_four_axis_bit_assistant_tchange_bit
                    highPower -> R.drawable.stock_cnc_200w_bit_assistant_tchange_bit
                    rotary -> R.drawable.stock_cnc_50w_four_axis_bit_assistant_tchange_bit
                    else -> R.drawable.stock_cnc_50w_bit_assistant_tchange_bit
                }
                Image(painterResource(illustration), null, media)
            }
            Text(stringResource(step.hint), style = MaterialTheme.typography.titleMedium)
        }
        Column(Modifier.weight(1f), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) { controls() }
    }
}

private suspend fun ControllerSession.verifyCncMode(expected: ControllerMode) {
    val report = withTimeout(3_000) { nextControllerState() }
    machiningCheck(report.mode == expected && !report.motionQueued, R.string.mc_mode)
}

@Composable
internal fun CncCalibration(machine: MachiningMachine) {
    key(machine.head, machine.rotary) { CncAssistant(machine) }
}

@Composable
private fun CncAssistant(machine: MachiningMachine) {
    val originMode = rememberOriginMode()
    var step by remember { mutableStateOf<CncStep?>(null) }
    var change by remember { mutableStateOf<CncToolChange?>(null) }
    var lifted by remember { mutableStateOf<CoordinateInfo?>(null) }
    var finished by remember { mutableStateOf(false) }
    val initial = machine.snapshot.coordinates
    val current = step
    val stopped = machine.snapshot.cnc.singleOrNull { it.key == machine.head.key }?.stopped() == true
    val ready = stopped && initial.validFrame() && initial.homed && initial.coordinateSystem == 1
    val active = machine.mode == ControllerMode.CNC_CALIBRATION
    // A4 has no readable submode. Never infer a previous tool contact after navigation or a mode change.
    LaunchedEffect(active, machine.busy) {
        if (!active && !machine.busy) { step = null; change = null; lifted = null }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 32.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (machine.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        machine.errorText()?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (!active) {
            if (finished) Text(stringResource(R.string.cnc_finished), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.cnc_prepare), style = MaterialTheme.typography.titleLarge)
            if (stopped) MotionSetup(machine, compact = true)
            val choices = when {
                machine.rotary != null -> listOf(CncStep.ADVANCED, CncStep.FIRST)
                originMode.advanced -> listOf(CncStep.ADVANCED, CncStep.BASIC, CncStep.FIRST)
                else -> listOf(CncStep.BASIC, CncStep.ADVANCED, CncStep.FIRST)
            }
            for (choice in choices) {
                val label = stringResource(choice.title)
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(24.dp), Alignment.CenterVertically) {
                    MotionAction(machine, label, label, ready && machine.idle, Modifier.width(340.dp)) { wire ->
                        check(wire.query(ReadOnlyCommands.coordinates()) == initial)
                        check(wire.query(ReadOnlyCommands.cncStatus(machine.head.key)).stopped())
                        val mode = if (choice == CncStep.FIRST) CncCalibrationMode.TOOL_CHANGE
                            else CncCalibrationMode.MANUAL_TOOL_SETTING
                        finished = false
                        machine.send(wire, CncCommands.enterCalibration(mode))
                        wire.verifyCncMode(ControllerMode.CNC_CALIBRATION)
                        if (machine.rotary == null && choice != CncStep.FIRST) {
                            originMode.select(choice == CncStep.ADVANCED)
                        }
                        step = choice
                    }
                    Text(stringResource(choice.hint), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                Text(stringResource(current?.title ?: R.string.controller_mode_cnc_calibration),
                    Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                val exit = stringResource(R.string.cnc_exit)
                MotionAction(machine, exit, stringResource(R.string.cnc_exit_hint), true, modes = calibration) { wire ->
                    machine.send(wire, CncCommands.exitCalibration(), calibration)
                    wire.verifyCncMode(ControllerMode.IDLE)
                    finished = true
                    step = null
                }
            }
            if (!ready || current == null) {
                Text(stringResource(R.string.cnc_recover))
            } else CncGuide(machine, current) {
                val reference = change
                when (current) {
                    CncStep.BASIC -> {
                        MachiningJog(machine, calibration)
                        val label = stringResource(R.string.mm_zero, "XYZ")
                        MotionAction(machine, label, stringResource(R.string.mm_store, label), true,
                            Modifier.fillMaxWidth(), calibration) { wire ->
                            machine.originChecked(wire, initial, xyz.map { AxisPosition(it, FixedPoint(0)) }, calibration)
                            step = CncStep.SAVED
                        }
                    }
                    CncStep.ADVANCED -> MachiningJog(machine, calibration, if (machine.rotary == null) xyz else xyzb,
                        allOrigin = true)
                    CncStep.FIRST -> {
                        MachiningJog(machine, calibration)
                        MotionAction(machine, stringResource(R.string.cnc_retract), stringResource(R.string.cnc_lift_hint),
                            true, Modifier.fillMaxWidth(), calibration) { wire ->
                            val contact = CncToolChange(initial)
                            val maximum = wire.query(ReadOnlyCommands.machineDimensions()).length(MotionAxis.Z)
                            lifted = machine.moveChecked(wire, initial, listOf(contact.retract(maximum)), calibration)
                            change = contact
                            step = CncStep.REPLACE
                        }
                    }
                    CncStep.REPLACE -> StockPrimaryButton({ step = CncStep.SECOND },
                        enabled = !machine.busy && initial == lifted && reference?.sameReference(initial) == true) {
                        Text(stringResource(R.string.cnc_replaced))
                    }
                    CncStep.SECOND -> {
                        if (reference != null && reference.sameReference(initial)) {
                            MachiningJog(machine, calibration, onlyAxis = MotionAxis.Z)
                            val target = reference.restore(initial)
                            val label = stringResource(R.string.cnc_apply, target.position.units.toString())
                            MotionAction(machine, label, stringResource(R.string.mm_store, label),
                                initial.logical(MotionAxis.Z) < checkNotNull(lifted).logical(MotionAxis.Z),
                                Modifier.fillMaxWidth(), calibration) { wire ->
                                machine.originChecked(wire, initial, listOf(target), calibration)
                                step = CncStep.SAVED
                            }
                        } else Text(stringResource(R.string.cnc_recover))
                    }
                    CncStep.SAVED -> Unit
                }
            }
        }
    }
}
