package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobState
import dev.snapmaker.reloaded.job.MachiningTelemetry
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.stockClick
import kotlinx.coroutines.delay

internal enum class MachiningTab { OUTPUT, SPEED, ENCLOSURE, PURIFIER }

private fun MachiningTab.label(laser: Boolean) = when (this) {
    MachiningTab.OUTPUT -> if (laser) R.string.info_a400_machine_info_laser_power_title else R.string.info_a400_machine_info_spindle_speed_title
    MachiningTab.SPEED -> R.string.stock_print_speed
    MachiningTab.ENCLOSURE -> R.string.enclosure_status
    MachiningTab.PURIFIER -> R.string.stock_purifier
}

private fun MachiningTab.icon(laser: Boolean) = when (this) {
    MachiningTab.OUTPUT -> if (laser) R.drawable.stock_job_icon_laser_gray_128x128 else R.drawable.stock_job_icon_spindle_speed_gray_64x64
    MachiningTab.SPEED -> R.drawable.stock_job_icon_work_speed_gray_64x64
    MachiningTab.ENCLOSURE -> R.drawable.stock_print_setting_enclosure
    MachiningTab.PURIFIER -> R.drawable.stock_print_setting_air_purifier
}

@Composable
internal fun MachiningCards(laser: Boolean, telemetry: MachiningTelemetry?, elapsed: kotlinx.coroutines.flow.StateFlow<Long?>, job: JobState,
    enabled: Boolean, select: (MachiningTab) -> Unit) {
    val rpm = telemetry?.head?.deviceId == 15
    val current = when {
        laser -> telemetry?.laser?.currentPower
        rpm -> telemetry.cnc?.currentRpm
        else -> telemetry?.cnc?.currentPower
    }
    Row(Modifier.width(600.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f).height(309.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(when (job.phase) {
                JobPhase.STARTING -> R.string.controller_mode_starting
                JobPhase.WORKING -> R.string.machining_job_working
                JobPhase.PAUSING -> R.string.controller_mode_pausing
                JobPhase.PAUSED -> R.string.controller_mode_paused
                JobPhase.RESUMING -> R.string.controller_mode_resuming
                JobPhase.STOPPING -> R.string.controller_mode_stopping
                JobPhase.FAILED -> R.string.machining_job_failure
                else -> R.string.machining_job_unknown
            }), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.stock_print_elapsed), color = Color.LightGray)
            MachiningElapsedText(elapsed)
            job.consumedLines?.let { Text(stringResource(R.string.machining_job_progress, it)) }
        }
        MachiningGauge(MachiningTab.OUTPUT, laser, current, if (rpm) 18000 else 100,
            if (rpm) " rpm" else "%", enabled && telemetry != null, select)
        MachiningGauge(MachiningTab.SPEED, laser, telemetry?.workSpeed, 500, "%", enabled && telemetry != null, select)
    }
}

@Composable
private fun MachiningElapsedText(elapsedFlow: kotlinx.coroutines.flow.StateFlow<Long?>) {
    val elapsed by elapsedFlow.collectAsStateWithLifecycle()
    Text(elapsed?.let { duration(it) } ?: "—", fontSize = 26.sp)
}

@Composable
private fun MachiningGauge(tab: MachiningTab, laser: Boolean, reading: Number?, maximum: Int,
    unit: String, enabled: Boolean, select: (MachiningTab) -> Unit) {
    PrintGaugeCard(stringResource(tab.label(laser)), tab.icon(laser), reading, maximum, Color.LightGray, enabled, { select(tab) }) {
        Text(reading?.let { "$it$unit" } ?: "—", fontSize = 23.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
internal fun MachiningAdjustments(model: PrintOwner, telemetry: MachiningTelemetry?, laser: Boolean,
    tab: MachiningTab, select: (MachiningTab) -> Unit, busy: Boolean, error: String?, close: () -> Unit,
    stop: (() -> Unit)?) {
    val accessories by model.accessories.collectAsStateWithLifecycle()
    val accessoryPage = tab == MachiningTab.ENCLOSURE || tab == MachiningTab.PURIFIER
    LaunchedEffect(model, accessoryPage) {
        while (true) {
            if (model.refreshAccessories() && !accessoryPage) break
            delay(PrintOwner.ACCESSORY_POLL_MS)
        }
    }
    Row(Modifier.fillMaxSize().background(Color.Black)) {
        Column(Modifier.weight(1f).fillMaxHeight().background(Color(0xFF0A0A0A))
            .verticalScroll(rememberScrollState()).padding(48.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            val label = stringResource(tab.label(laser))
            Text(label, style = MaterialTheme.typography.headlineMedium)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (busy) Text(stringResource(R.string.adjustments_pending))
            if (telemetry == null) Text(stringResource(R.string.live_telemetry_unavailable))
            if (accessoryPage) {
                AccessoryControls(accessories, !busy && telemetry != null && accessories.error == null, model,
                    tab == MachiningTab.ENCLOSURE)
            } else if (telemetry != null) {
                if (tab == MachiningTab.SPEED) {
                    AdjustmentEditor(label, listOf(telemetry.workSpeed), 10..500, "%", !busy, model::setMachiningSpeed)
                } else {
                    Text(stringResource(R.string.mj_reported))
                    telemetry.laser?.let {
                        Text("${it.currentPower}% / ${it.targetPower}%", style = MaterialTheme.typography.headlineMedium)
                        Text(stringResource(R.string.mj_readonly))
                    }
                    telemetry.laserSafety?.let { Text(stringResource(R.string.mj_sensor, it.temperature, it.state)) }
                    telemetry.cnc?.let {
                        Text("${it.currentRpm} / ${it.targetRpm} rpm   ·   ${it.currentPower}% / ${it.targetPower}%")
                        val range = telemetry.targetRange
                        if (range == null) Text(stringResource(R.string.adjustments_unavailable))
                        else {
                            val rpm = telemetry.head.deviceId == 15
                            AdjustmentEditor(label, listOf(if (rpm) it.targetRpm.toInt() else it.targetPower),
                                range, if (rpm) " rpm" else "%", !busy, model::setMachiningTarget)
                        }
                    }
                }
                HorizontalDivider()
                Text(telemetry.coordinates.coordinates.sortedBy { it.axis }.filter { it.axis != 3 }.joinToString("   ") {
                    "${"XYZAB"[it.axis]} ${it.value}" + if (it.axis == 4) "°" else " mm"
                })
            }
        }
        Column(Modifier.width(580.dp).fillMaxHeight().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.mj_settings), Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                StockSecondaryButton(close) { Text(stringResource(R.string.maintenance_back)) }
            }
            HorizontalDivider()
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                for (page in MachiningTab.entries) {
                    if (page == MachiningTab.PURIFIER && accessories.purifier == null) continue
                    Surface(stockClick({ select(page) }), color = if (tab == page) Color(0xFF081321) else Color.Black,
                        border = if (tab == page) BorderStroke(4.dp, Color(0xFF1A41F5)) else null,
                        shape = RoundedCornerShape(50.dp), modifier = Modifier.fillMaxWidth().semantics { selected = tab == page }) {
                        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            Image(painterResource(page.icon(laser)), null, Modifier.size(64.dp))
                            Text(stringResource(page.label(laser)), style = MaterialTheme.typography.titleLarge)
                        }
                    }
                }
            }
            if (stop != null) StockSecondaryButton(stop) { Text(stringResource(R.string.stock_stop), color = MaterialTheme.colorScheme.error) }
        }
    }
}
