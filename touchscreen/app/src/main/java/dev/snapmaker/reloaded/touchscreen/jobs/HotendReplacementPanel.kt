package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.touchscreen.motion.Guide
import dev.snapmaker.reloaded.touchscreen.motion.TechnicalGuide
import dev.snapmaker.reloaded.control.HotendReplacementState
import dev.snapmaker.reloaded.control.HotendReplacementPhase
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.touchscreen.ControllerFaults
import dev.snapmaker.reloaded.touchscreen.LocalManagedConnection
import dev.snapmaker.reloaded.touchscreen.Panel
import dev.snapmaker.reloaded.touchscreen.StockConfirmDialog
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.WorkflowPanelScaffold
import dev.snapmaker.reloaded.touchscreen.R

@Composable
fun HotendReplacementPanel(owner: HotendReplacementOwner, connect: (action: () -> Unit) -> Unit,
    back: () -> Unit, openZCalibration: () -> Unit, connectionsAllowed: Boolean = true,
    banner: @Composable () -> Unit = {}, fixtures: @Composable (HotendReplacementState) -> Unit = {}) {
    val state by owner.state.collectAsStateWithLifecycle()
    val hasSession by owner.hasSession.collectAsStateWithLifecycle()
    var left by rememberSaveable { mutableIntStateOf(200) }
    var right by rememberSaveable { mutableIntStateOf(200) }
    var confirmClose by remember { mutableStateOf(false) }
    var confirmRestart by remember { mutableStateOf(false) }
    val available = state.connected && !state.busy
    val phase = state.phase
    if (confirmClose) StockConfirmDialog(stringResource(R.string.hotend_close_title),
        stringResource(R.string.hotend_close_help), stringResource(R.string.hotend_close),
        { confirmClose = false; owner.close() }, { confirmClose = false })
    if (confirmRestart) StockConfirmDialog(stringResource(R.string.hotend_restart_title),
        stringResource(R.string.hotend_restart_help), stringResource(R.string.hotend_restart),
        { confirmRestart = false; owner.confirmReplacementAndRestart() }, { confirmRestart = false },
        confirmEnabled = available && phase == HotendReplacementPhase.REPLACE_HOTEND)
    if (phase == HotendReplacementPhase.READY && LocalManagedConnection.current) {
        HotendReplacementIntro(available, back, owner::prepare, banner)
        return
    }
    WorkflowPanelScaffold(
        title = R.string.hotend_title,
        back = back,
        hasSession = hasSession,
        busy = state.busy,
        connectLabel = R.string.hotend_connect,
        closeLabel = R.string.hotend_close,
        connectionsAllowed = connectionsAllowed,
        onConnect = { connect(owner::connect) },
        onClose = { confirmClose = true },
        banner = banner,
        headerActionsInHeader = true,
    ) {
        Panel(stringResource(phaseLabel(phase))) {
            when (phase) {
                HotendReplacementPhase.DISCONNECTED -> Text(stringResource(R.string.hotend_disconnected))
                HotendReplacementPhase.READY -> {
                    Image(painterResource(R.drawable.hotend_replacement_intro), contentDescription = null,
                        modifier = Modifier.fillMaxWidth().height(220.dp))
                    Text(stringResource(R.string.hotend_intro))
                    StockPrimaryButton(owner::prepare, enabled = available) { Text(stringResource(R.string.stock_start)) }
                }
                HotendReplacementPhase.SET_TEMPERATURES -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        ReplacementTemperature(R.string.hotend_left, left, available) { left = it }
                        ReplacementTemperature(R.string.hotend_right, right, available) { right = it }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.hotend_temperature_range))
                        StockPrimaryButton(onClick = { owner.heat(left, right) }, enabled = available) { Text(stringResource(R.string.hotend_heat)) }
                    }
                }
                HotendReplacementPhase.HEATING -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                        Image(painterResource(R.drawable.precision_bed_heating), null, Modifier.size(112.dp))
                        Column {
                            Text(stringResource(R.string.hotend_heating_help))
                            state.fdm?.extruders?.sortedBy { it.index }?.forEach { nozzle ->
                                Text(stringResource(R.string.hotend_report,
                                    stringResource(if (nozzle.index == 0) R.string.hotend_left else R.string.hotend_right),
                                    nozzle.nozzleDiameter.toString(), nozzle.currentTemperature.toString(), nozzle.targetTemperature.toString()))
                            }
                        }
                    }
                    StockPrimaryButton(owner::confirmHeated, enabled = available && state.heatingReady) { Text(stringResource(R.string.stock_next)) }
                }
                HotendReplacementPhase.FILAMENT_REMOVAL -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        TechnicalGuide(Guide.UNLOAD, Modifier.size(578.dp, 434.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                            Text(stringResource(R.string.hotend_pull_filament), style = MaterialTheme.typography.titleLarge)
                            Text(stringResource(R.string.hotend_assisted_help))
                            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                for (extruder in Extruder.entries) {
                                    val nozzle = state.fdm?.extruders?.singleOrNull { it.index == extruder.wireValue }
                                    val target = if (extruder == Extruder.LEFT) state.leftTemperature else state.rightTemperature
                                    val enabled = available && nozzle != null && nozzle.targetTemperature == target.toDouble() &&
                                        nozzle.currentTemperature >= maxOf(170.0, target - 5.0)
                                    Surface(onClick = dev.snapmaker.reloaded.touchscreen.stockClick({ owner.unload(extruder) }),
                                        enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 200.dp)) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center) {
                                            Image(painterResource(if (enabled) R.drawable.stock_control_a400_filament_unload_normal
                                                else R.drawable.stock_control_a400_filament_unload_disable), null, Modifier.size(112.dp))
                                            Text(stringResource(if (extruder == Extruder.LEFT)
                                                R.string.hotend_unload_left else R.string.hotend_unload_right))
                                        }
                                    }
                                }
                            }
                            StockPrimaryButton(owner::confirmFilamentCleared, enabled = available) { Text(stringResource(R.string.hotend_filament_cleared)) }
                        }
                    }
                }
                HotendReplacementPhase.COOLING -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        for (extruder in Extruder.entries) {
                            val reading = state.fdm?.extruders?.singleOrNull { it.index == extruder.wireValue }?.currentTemperature?.toInt()
                            ReplacementTemperature(if (extruder == Extruder.LEFT) R.string.hotend_left else R.string.hotend_right,
                                reading, enabled = false)
                        }
                    }
                    Text(stringResource(R.string.hotend_cooling_help))
                    StockPrimaryButton(owner::enterReplacement, enabled = available && state.coolingReady) { Text(stringResource(R.string.hotend_enter)) }
                }
                HotendReplacementPhase.REPLACE_HOTEND -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.CenterVertically) {
                        TechnicalGuide(Guide.EXCHANGE, Modifier.size(578.dp, 434.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(32.dp)) {
                            Text(stringResource(R.string.hotend_replace_help), style = MaterialTheme.typography.titleLarge)
                            StockPrimaryButton(onClick = { confirmRestart = true }, enabled = available) { Text(stringResource(R.string.hotend_restart)) }
                        }
                    }
                }
                HotendReplacementPhase.RECONNECT_REQUIRED -> {
                    Text(stringResource(R.string.hotend_reconnect_help))
                    if (!LocalManagedConnection.current) StockPrimaryButton(onClick = { connect(owner::reconnectAndVerify) }, enabled = !state.busy && connectionsAllowed) { Text(stringResource(R.string.hotend_reconnect)) }
                }
                HotendReplacementPhase.COMPLETE -> {
                    Image(painterResource(R.drawable.precision_pic_a400_complete_clap), null,
                        Modifier.align(Alignment.CenterHorizontally).size(148.dp))
                    Text(stringResource(R.string.hotend_complete_help))
                    StockPrimaryButton(onClick = { owner.close(openZCalibration) }, enabled = !state.busy) { Text(stringResource(R.string.hotend_z_calibration)) }
                    StockSecondaryButton(onClick = { owner.close(back) }, enabled = !state.busy) { Text(stringResource(R.string.hotend_skip_calibration)) }
                }
                HotendReplacementPhase.CANCELLED -> Text(stringResource(R.string.hotend_cancelled))
                HotendReplacementPhase.UNKNOWN -> Text(stringResource(R.string.hotend_unknown))
                else -> Unit
            }
            if (hasSession && !state.powerCutAttempted && phase !in setOf(HotendReplacementPhase.CANCELLED, HotendReplacementPhase.COMPLETE))
                StockSecondaryButton(owner::cancel, enabled = available) { Text(stringResource(R.string.hotend_cancel)) }
        }
        fixtures(state)
        Panel(stringResource(R.string.hotend_observations)) {
            if (phase != HotendReplacementPhase.HEATING) state.fdm?.extruders?.forEach { nozzle ->
                val label = stringResource(if (nozzle.index == 0) R.string.hotend_left else R.string.hotend_right)
                if (state.fdm?.status == 2) Text(stringResource(R.string.hotend_report, label,
                    nozzle.nozzleDiameter.toString(), nozzle.currentTemperature.toString(), nozzle.targetTemperature.toString()))
                else Text(stringResource(R.string.hotend_offline_report, label, nozzle.nozzleDiameter.toString()))
            }
            state.coordinates?.coordinates?.filter { it.axis in 0..2 }?.forEach { coordinate ->
                Text(stringResource(R.string.maintenance_axis_position, MotionAxis.entries.single { it.wireValue == coordinate.axis }.name, coordinate.value.toString()))
            }
            ControllerFaults(state.faults)
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        Text(stringResource(R.string.hotend_retained))
    }
}

@Composable
private fun ReplacementTemperature(nozzle: Int, celsius: Int?, enabled: Boolean, change: ((Int) -> Unit)? = null) {
    val label = stringResource(nozzle)
    val minimum = if (change == null) 0 else 160
    Box(Modifier.size(525.dp), contentAlignment = Alignment.Center) {
        ControlDial(label, minimum, 300, 5, 29, (celsius ?: minimum).coerceIn(minimum, 300),
            if (change != null) celsius else null, if (change == null) celsius?.toDouble() else null,
            enabled && change != null, "$minimum°C", "300°C", change = { change?.invoke(it) })
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, fontSize = 24.sp)
            Text("${celsius ?: "—"}℃", fontSize = 72.sp, lineHeight = 90.sp, fontWeight = FontWeight.Bold)
        }
    }
}

private fun phaseLabel(phase: HotendReplacementPhase): Int = when (phase) {
    HotendReplacementPhase.DISCONNECTED -> R.string.hotend_disconnected
    HotendReplacementPhase.READY -> R.string.hotend_ready
    HotendReplacementPhase.POSITIONING -> R.string.hotend_positioning
    HotendReplacementPhase.SET_TEMPERATURES -> R.string.hotend_set_temperature
    HotendReplacementPhase.HEATING -> R.string.hotend_heating
    HotendReplacementPhase.FILAMENT_REMOVAL -> R.string.hotend_unloading
    HotendReplacementPhase.COOLING -> R.string.hotend_cooling
    HotendReplacementPhase.ENTERING_REPLACEMENT -> R.string.hotend_entering
    HotendReplacementPhase.REPLACE_HOTEND -> R.string.hotend_replace
    HotendReplacementPhase.RESTARTING -> R.string.hotend_restarting
    HotendReplacementPhase.RECONNECT_REQUIRED -> R.string.hotend_reconnect_help
    HotendReplacementPhase.COMPLETE -> R.string.hotend_complete
    HotendReplacementPhase.CANCELLED -> R.string.hotend_cancelled
    HotendReplacementPhase.UNKNOWN -> R.string.hotend_unknown
}
