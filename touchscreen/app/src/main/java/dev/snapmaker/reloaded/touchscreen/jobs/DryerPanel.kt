package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.controller.DryerTemperature
import dev.snapmaker.reloaded.touchscreen.ControllerFaults
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.touchscreen.stockClick
import dev.snapmaker.reloaded.control.DryerState
import dev.snapmaker.reloaded.touchscreen.LocalManagedConnection
import dev.snapmaker.reloaded.touchscreen.StockConfirmDialog
import dev.snapmaker.reloaded.touchscreen.WorkflowPanelScaffold
import dev.snapmaker.reloaded.touchscreen.R

@Composable
fun DryerPanel(owner: DryerOwner, connect: (action: () -> Unit) -> Unit, back: () -> Unit,
    connectionsAllowed: Boolean = true, banner: @Composable () -> Unit = {},
    fixtures: @Composable (Boolean) -> Unit = {}) {
    val state by owner.state.collectAsStateWithLifecycle()
    val hasSession by owner.hasSession.collectAsStateWithLifecycle()
    val readings = state.dryer?.readings
    val managed = LocalManagedConnection.current
    var closing by rememberSaveable { mutableStateOf(false) }
    if (closing) StockConfirmDialog(stringResource(R.string.dryer_close), stringResource(R.string.dryer_close_help),
        stringResource(R.string.dryer_close), { closing = false; owner.close() }, { closing = false })
    WorkflowPanelScaffold(
        title = R.string.dryer_title,
        back = back,
        hasSession = hasSession,
        busy = state.busy,
        connectLabel = R.string.dryer_connect,
        closeLabel = R.string.dryer_close,
        connectionsAllowed = connectionsAllowed,
        onConnect = { connect(owner::connect) },
        onClose = { closing = true },
        banner = banner,
        bodyVerticalPadding = if (managed) 0.dp else 24.dp,
    ) {
            ControllerFaults(state.faults)
            state.error?.let { Text(stringResource(R.string.dryer_last_issue, it), color = MaterialTheme.colorScheme.error) }
            if (readings?.heaterPower == 0) {
                Box(Modifier.fillMaxWidth().height(656.dp)) { PowerWarning(stringResource(R.string.dryer_no_power)) }
            } else if (readings != null) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceEvenly) {
                    Column(Modifier.width(500.dp).background(Color(0xFF090909), RoundedCornerShape(16.dp)).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(stringResource(R.string.dryer_readings), fontSize = 28.sp)
                        HorizontalDivider()
                        Text(stringResource(R.string.dryer_temperatures, readings.chamberTemperature, readings.heaterTemperature))
                        Text(stringResource(R.string.dryer_humidity, readings.humidity))
                        Text(stringResource(R.string.dryer_accumulated, dryerDuration(readings.accumulatedSeconds)))
                        Text(stringResource(if (readings.cover == 0) R.string.dryer_cover_open else R.string.dryer_cover_closed))
                        HorizontalDivider()
                        Text(stringResource(when (readings.heating) {
                            0 -> R.string.dryer_stopped
                            1 -> R.string.dryer_heating
                            else -> R.string.dryer_unconfirmed
                        }))
                        Text(stringResource(R.string.dryer_target_duration, dryerDuration(readings.targetSeconds)))
                        Text(stringResource(R.string.dryer_remaining, dryerDuration(readings.remainingSeconds)))
                        state.requestedHeating?.let { requested ->
                            Text(stringResource(if (requested) R.string.dryer_start_pending else R.string.dryer_stop_pending),
                                color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        DryerTemperatureMenu(readings.targetTemperature, state.canSetTargets, owner::setTemperature)
                        DryerTimeDial(owner, state)
                    }
                }
            } else Text(stringResource(R.string.dryer_unconfirmed))
            if (hasSession) fixtures(state.connected && !state.busy)
            if (!managed) Text(stringResource(R.string.dryer_close_help))
    }
}

@Composable
private fun DryerTemperatureMenu(target: Int, enabled: Boolean, select: (DryerTemperature) -> Unit) {
    var expanded by remember(enabled) { mutableStateOf(false) }
    Box {
        Row(Modifier.background(Color(0xFF090909), RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = stockClick({ expanded = true })).padding(start = 24.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.dryer_target_temperature, target.toString()),
                color = if (enabled) Color.White else Color.Gray, fontSize = 28.sp)
            Image(painterResource(R.drawable.stock_coordinate_arrow), null, Modifier.size(68.dp))
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DryerTemperature.entries.forEach { preset ->
                DropdownMenuItem(text = { Text("${preset.celsius} °C", fontSize = 28.sp) },
                    modifier = Modifier.width(240.dp).height(78.dp), onClick = stockClick({
                        expanded = false
                        select(preset)
                    }))
            }
        }
    }
}

@Composable
private fun DryerTimeDial(owner: DryerOwner, state: DryerState) {
    val readings = state.dryer?.readings ?: return
    val enabled = state.canSetTargets
    val target = readings.targetSeconds.takeIf { it in 1800L..86400L && it % 1800L == 0L }?.div(1800)?.toInt()
    var preview by remember(enabled, target) { mutableStateOf<Int?>(null) }
    val running = readings.heating == 1
    val stopping = running || state.requestedHeating == true
    val seconds = if (running) readings.remainingSeconds else preview?.times(1800L) ?: readings.targetSeconds
    val label = stringResource(R.string.idle_control_time)
    Box(Modifier.size(570.dp), contentAlignment = Alignment.Center) {
        ControlDial(label, 1, 48, 1, 48, preview ?: target ?: 1, preview ?: target, null, enabled,
            "0.5 h", "24 h", change = { preview = it }, commit = {
                preview = null
                owner.setDuration(it * 1800)
            })
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, fontSize = 24.sp, color = Color(0xFF818181))
            Text("${seconds / 3600} h ${seconds / 60 % 60} min", fontSize = 60.sp, lineHeight = 80.sp)
        }
        val canToggle = if (stopping) state.canControl && state.requestedHeating != false else state.canStart
        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp).size(228.dp, 117.dp)
            .clickable(enabled = canToggle, onClick = stockClick({ owner.setHeating(!stopping) })),
            contentAlignment = Alignment.Center) {
            Image(painterResource(if (running) R.drawable.stock_control_pic_a400_cnc_on_bg
                else R.drawable.stock_control_pic_a400_cnc_off_bg), null, Modifier.fillMaxSize())
            Text(stringResource(if (stopping) R.string.dryer_stop else R.string.dryer_start),
                color = if (canToggle) Color.White else Color.Gray, fontSize = 24.sp)
        }
    }
}

@Composable
private fun dryerDuration(seconds: Long): String = stringResource(R.string.dryer_duration, seconds / 3600, seconds / 60 % 60, seconds % 60)
