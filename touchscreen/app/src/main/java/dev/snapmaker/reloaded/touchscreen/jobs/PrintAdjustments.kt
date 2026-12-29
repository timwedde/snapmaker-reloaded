package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.job.FilamentRefillGuidance
import dev.snapmaker.reloaded.job.FilamentRefillStep
import dev.snapmaker.reloaded.job.PrintAdjustment
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.collectProjectedWithLifecycle
import dev.snapmaker.reloaded.touchscreen.settings.StockSettingsSwitch
import dev.snapmaker.reloaded.touchscreen.stockClick
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt

private val ADJUSTMENT_TABS = listOf(
    R.string.stock_print_left_z, R.string.stock_print_right_z, R.string.stock_print_fan,
    R.string.stock_print_left_flow, R.string.stock_print_right_flow, R.string.stock_print_sensor,
    R.string.stock_print_speed, R.string.enclosure_status, R.string.open_filament_refill, R.string.stock_purifier,
)
private val ADJUSTMENT_ICONS = listOf(
    R.drawable.stock_print_setting_left_z_move, R.drawable.stock_print_setting_right_z_move,
    R.drawable.stock_print_setting_fan, R.drawable.stock_print_setting_left_extruder, R.drawable.stock_print_setting_right_extruder,
    R.drawable.stock_print_setting_extruder_filament, R.drawable.stock_print_setting_work_pacing, R.drawable.stock_print_setting_enclosure,
    R.drawable.stock_print_setting_extruder_filament, R.drawable.stock_print_setting_air_purifier,
)
private val ADJUSTMENT_IDLE_ICONS = listOf(
    R.drawable.stock_print_setting_left_z_move_idle,
    R.drawable.stock_print_setting_right_z_move_idle,
    R.drawable.stock_print_setting_fan_idle,
    R.drawable.stock_print_setting_left_extruder_idle,
    R.drawable.stock_print_setting_right_extruder_idle,
    R.drawable.stock_print_setting_extruder_filament_idle,
    R.drawable.stock_print_setting_work_pacing_idle,
    R.drawable.stock_print_setting_enclosure_idle,
    R.drawable.stock_print_setting_extruder_filament_idle,
    R.drawable.stock_print_setting_air_purifier_idle,
)
private val DUAL_ONLY_TABS = setOf(1, 4)
private val PURIFIER_GEARS = listOf(R.string.purifier_low, R.string.purifier_medium, R.string.purifier_high)
private val LIVE_Z_STEPS = listOf(20, 50, 100)
private val LIVE_Z_DIRECTIONS = listOf(1, -1)

@Composable
internal fun PrintAdjustments(values: PrintTuningState?, busy: Boolean, allowed: Boolean, error: String?,
    model: PrintOwner, refillFixtures: @Composable (FilamentRefillGuidance, Boolean, Boolean) -> Unit, tab: Int, selectTab: (Int) -> Unit, close: () -> Unit,
    reviewStart: () -> Unit = { model.reviewStart() }) {
    val accessory by model.accessories.collectAsStateWithLifecycle()
    val job by model.state.collectProjectedWithLifecycle { it.copy(servedThroughLine = null) }
    val filamentRefill by model.filamentRefill.collectAsStateWithLifecycle()
    val unavailableTelemetry by model.unavailableTelemetry.collectAsStateWithLifecycle()
    val selectedTab = tab.coerceIn(ADJUSTMENT_TABS.indices)
    val accessorySelected = selectedTab == 7 || selectedTab == 9
    LaunchedEffect(model, allowed, accessorySelected) {
        // A refresh racing the initial tuning read may be refused. Retry as soon as it settles.
        while (allowed) {
            if (model.refreshAccessories()) {
                if (!accessorySelected) break
                delay(PrintOwner.ACCESSORY_POLL_MS)
            } else if (model.busy.value) {
                model.busy.first { !it }
            } else {
                delay(PrintOwner.ACCESSORY_POLL_MS)
            }
        }
    }
    Row(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).fillMaxHeight().background(Color(0xFF0A0A0A))
            .verticalScroll(rememberScrollState()).padding(horizontal = 48.dp, vertical = 42.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
        Text(stringResource(ADJUSTMENT_TABS[selectedTab]), fontSize = 34.sp, lineHeight = 42.sp, fontWeight = FontWeight.Bold,
            color = Color(0xFF818181))
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (busy) Text(stringResource(R.string.adjustments_pending))
        if (unavailableTelemetry.isNotEmpty()) Text(stringResource(R.string.live_telemetry_unavailable))
        if (!allowed && !job.idleRunout) Text(stringResource(R.string.adjustments_unavailable))
        if (selectedTab == 8) {
            val enabled = !busy && job.canRefill && (job.idleRunout || values != null && PrintTelemetry.NOZZLES !in unavailableTelemetry)
            val active = values?.fdm?.extruders?.singleOrNull { it.activeStatus == 1 }
            if (!job.idleRunout && active == null && !busy) Text(stringResource(R.string.filament_load_no_active_nozzle))
            FilamentRefillControls(filamentRefill, enabled, job.canRefill, model::prepareFilamentRefill, model::loadFilament, refillFixtures)
            if (filamentRefill?.step == FilamentRefillStep.COMPLETE) {
                Text(stringResource(R.string.print_refill_check))
                StockPrimaryButton({
                    close()
                    when {
                        job.recoveryRefused -> model.recover()
                        job.startRunout -> reviewStart()
                        else -> model.resume()
                    }
                }, enabled = enabled && filamentRefill?.canLoad == true) {
                    Text(stringResource(if (job.recoveryRefused) R.string.retry_recovery else R.string.print_continue))
                }
            }
        } else if (values == null) {
            if (!busy && allowed) Text(stringResource(R.string.adjustments_not_read))
        } else {
            val enabled = !busy && allowed && unavailableTelemetry.isEmpty()
            when (selectedTab) {
                0, 1 -> if (selectedTab < values.extruders) LiveZControls(values, selectedTab, enabled, model::setLiveZOffset)
                2 -> {
                    // Stock converts the controller byte to percent using integer division.
                    val percent = values.fdm.fans.single { it.index == 0 }.speed * 100 / 255
                    AdjustmentEditor(null, listOf(percent), 0..100, "%", enabled, model::setPartCooling)
                }
                3, 4 -> {
                    val extruder = selectedTab - 3
                    if (extruder < values.extruders) key(extruder) {
                        AdjustmentEditor(null, listOf(values.flow[extruder]), PrintAdjustment.FLOW.operatorRange, "%", enabled) {
                            model.setFlow(extruder, it)
                        }
                    }
                }
                5 -> {
                    Spacer(Modifier.height(94.dp))
                    ReportedSwitch(stringResource(R.string.filament_detection), values.filamentDetectionEnabled,
                        enabled, model::setFilamentDetection)
                    Text(stringResource(if (values.filamentDetectionEnabled) R.string.filament_detection_enabled else R.string.filament_detection_disabled))
                }
                6 -> AdjustmentEditor(null, values.feedrate.take(values.extruders),
                    PrintAdjustment.FEEDRATE.operatorRange, "%", enabled, model::setWorkSpeed)
                7, 9 -> AccessoryControls(accessory, enabled, model, selectedTab == 7)
            }
        }
        }
        Column(Modifier.width(580.dp).fillMaxHeight().background(Color.Black)) {
            Row(Modifier.fillMaxWidth().height(132.dp).padding(start = 48.dp, end = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.stock_printing_settings), Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                IconButton(stockClick(close), Modifier.size(68.dp)) {
                    Image(painterResource(R.drawable.ic_white_close_128x128), stringResource(R.string.files_close), Modifier.size(68.dp))
                }
            }
            HorizontalDivider(color = Color(0xFF161616))
            Column(Modifier.verticalScroll(rememberScrollState()).padding(top = 24.dp)) {
                ADJUSTMENT_TABS.forEachIndexed { index, label ->
                    if (job.idleRunout && index != 8 || index == 7 && accessory.enclosure == null && accessory.error == null ||
                        index == 9 && accessory.purifier == null || index in DUAL_ONLY_TABS && values?.extruders == 1) return@forEachIndexed
                    Surface(onClick = stockClick({ selectTab(index) }), color = if (selectedTab == index) Color(0xFF081321) else Color.Black,
                        border = if (selectedTab == index) BorderStroke(4.dp, Color(0xFF1A41F5)) else null,
                        shape = RoundedCornerShape(50.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp).semantics { selected = selectedTab == index }) {
                        Row(Modifier.padding(horizontal = 24.dp, vertical = 16.dp).heightIn(min = 68.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            Image(painterResource(if (selectedTab == index) ADJUSTMENT_ICONS[index] else ADJUSTMENT_IDLE_ICONS[index]), null, Modifier.size(64.dp))
                            Text(stringResource(label), style = MaterialTheme.typography.titleLarge)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReportedSwitch(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 84.dp).padding(start = 4.dp, end = 20.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Text(label, Modifier.weight(1f), fontSize = 28.sp, lineHeight = 34.sp)
        StockSettingsSwitch(label, checked, enabled, change)
    }
}

@Composable
internal fun AccessoryControls(values: PrintAccessories, enabled: Boolean, model: PrintOwner, enclosurePage: Boolean) {
    values.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (values.enclosure == null && values.purifier == null && values.error == null)
        Text(stringResource(R.string.accessories_loading))
    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        if (enclosurePage) values.enclosure?.let { enclosure ->
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (enclosure.doorOpen) Text(stringResource(R.string.door_open), fontSize = 28.sp)
                Image(painterResource(R.drawable.stock_print_enclosure_cover), null, Modifier.size(434.dp, 384.dp))
                EnclosureActions(enclosure, enabled && enclosure.status == 2, model::setEnclosureLight,
                    model::setEnclosureFan, Modifier.padding(top = 32.dp))
            }
        }
        else values.purifier?.let { purifier ->
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (purifier.externalPower) R.string.purifier_power_available else R.string.purifier_power_missing))
                ReportedSwitch(stringResource(R.string.purifier_blower), purifier.fanWorking,
                    enabled && purifier.status == 2 && purifier.externalPower, model::setPurifierEnabled)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PURIFIER_GEARS.forEachIndexed { index, label ->
                        FilterChip(selected = purifier.fanGear == index + 1, onClick = { model.setPurifierGear(index + 1) },
                            enabled = enabled && purifier.status == 2 && purifier.externalPower, label = { Text(stringResource(label)) })
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveZControls(values: PrintTuningState, extruder: Int, enabled: Boolean, apply: (Int, Int) -> Unit) {
    var step by remember(extruder) { mutableIntStateOf(50) }
    val offset = values.liveZ.single { it.extruder == extruder }.millimeters
    val milliunits = (offset * 1000).roundToInt()
    Column(Modifier.fillMaxWidth().padding(top = 95.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val value = stringResource(R.string.print_z_value, offset)
        Text(buildAnnotatedString {
            append(value)
            value.indexOf(' ').takeIf { it >= 0 }?.let { addStyle(SpanStyle(fontSize = 34.sp), it, value.length) }
        }, fontSize = 72.sp, lineHeight = 90.sp, fontWeight = FontWeight.Bold)
        Row(Modifier.padding(top = 84.dp, start = 20.dp, end = 20.dp).fillMaxWidth().height(72.dp).background(Color.Black, RoundedCornerShape(36.dp)).padding(2.dp)) {
            LIVE_Z_STEPS.forEach { amount ->
                Surface(stockClick({ step = amount }), enabled = enabled, shape = RoundedCornerShape(34.dp),
                    modifier = Modifier.weight(1f).fillMaxHeight().semantics { selected = step == amount },
                    color = if (step == amount) Color(0xFF212121) else Color.Transparent) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.z_step, amount / 1000.0), fontSize = 26.sp,
                            color = if (step == amount) Color.White else Color(0xFF818181))
                    }
                }
            }
        }
        Row(Modifier.padding(top = 68.dp), horizontalArrangement = Arrangement.spacedBy(80.dp)) {
            for (direction in LIVE_Z_DIRECTIONS) {
                val target = milliunits + direction * step
                val allowed = enabled && target in -500..500
                val label = stringResource(if (direction > 0) R.string.z_increase else R.string.z_decrease, step / 1000.0)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    IconButton(onClick = stockClick({ apply(extruder, target) }), enabled = allowed, modifier = Modifier.size(120.dp)) {
                        Image(painterResource(when {
                            direction > 0 && allowed -> R.drawable.stock_control_btn_control_up_normal_88x88
                            direction > 0 -> R.drawable.stock_control_btn_control_up_disabled_88x88
                            allowed -> R.drawable.stock_control_btn_control_down_normal_88x88
                            else -> R.drawable.stock_control_btn_control_down_disabled_88x88
                        }), label, Modifier.fillMaxSize())
                    }
                    Text(stringResource(if (direction > 0) R.string.print_z_up else R.string.print_z_down), Modifier.padding(top = 8.dp), fontSize = 24.sp)
                }
            }
        }
    }
}
