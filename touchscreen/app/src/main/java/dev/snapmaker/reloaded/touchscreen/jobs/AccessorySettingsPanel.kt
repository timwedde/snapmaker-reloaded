package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.control.FdmAccessorySettings
import dev.snapmaker.reloaded.controller.AccessoryWorkType
import dev.snapmaker.reloaded.controller.PurifierGear
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockFullscreenDialog
import dev.snapmaker.reloaded.touchscreen.StockPageHeader
import dev.snapmaker.reloaded.touchscreen.stockClick
import dev.snapmaker.reloaded.touchscreen.settings.StockSettingsSwitch

@Composable
fun PurifierPanel(owner: AccessoryControls, settings: FdmAccessorySettings?, idle: Boolean, error: String?) {
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val purifier = settings?.purifier
    val enabled = idle && purifier?.externalPower == true
    val title = stringResource(R.string.idle_control_settings)
    Box(Modifier.fillMaxSize()) {
        if (purifier == null) {
            Text(stringResource(if (settings == null) R.string.maintenance_accessories_unknown
                else R.string.maintenance_accessories_purifier_absent), Modifier.align(Alignment.Center))
        } else {
            Row(Modifier.align(Alignment.Center).offset(y = (-64).dp).fillMaxWidth()) {
                Image(painterResource(R.drawable.stock_idle_pic_air_purifier_772x582), null, Modifier.size(387.dp, 291.dp))
                Column(Modifier.width(471.dp)) {
                    Text(stringResource(R.string.idle_control_speed), fontSize = 28.sp)
                    Row(Modifier.padding(top = 12.dp).fillMaxWidth().height(72.dp)
                        .background(Color(0xFF090909), RoundedCornerShape(16.dp)).padding(5.dp)) {
                        listOf(PurifierGear.LOW to R.string.purifier_low, PurifierGear.MEDIUM to R.string.purifier_medium,
                            PurifierGear.HIGH to R.string.purifier_high).forEach { (gear, label) ->
                            val selected = purifier.fanGear == gear.wireValue || purifier.fanGear == 0 && gear == PurifierGear.MEDIUM
                            Box(Modifier.weight(1f).fillMaxHeight().background(if (selected) Color(0xFF1A41F5) else Color.Transparent,
                                RoundedCornerShape(12.dp)).selectable(selected, enabled = enabled, role = Role.Tab,
                                onClick = stockClick({ owner.setPurifierGear(gear) })), contentAlignment = Alignment.Center) {
                                Text(stringResource(label), fontSize = 24.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(48.dp))
                    Text(stringResource(R.string.idle_control_life), fontSize = 28.sp)
                    val life = if (purifier.filterPresent) ((purifier.filterLifetimeLevel + 1) / 3f).coerceAtMost(1f) else 0f
                    Box(Modifier.padding(top = 12.dp).fillMaxWidth().height(68.dp).progressSemantics(life)
                        .background(Color(0xFF090909), RoundedCornerShape(16.dp)).padding(4.dp)) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(life).background(Color(0xFF1A8CF5), RoundedCornerShape(12.dp)))
                        if (!purifier.filterPresent) Text(stringResource(R.string.filter_absent), Modifier.align(Alignment.Center))
                    }
                }
            }
            Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val label = stringResource(if (purifier.fanWorking) R.string.idle_control_off else R.string.idle_control_on)
                Image(painterResource(when {
                    !enabled -> R.drawable.stock_idle_ic_round_switch_disable_240x240
                    purifier.fanWorking -> R.drawable.stock_idle_ic_round_switch_on_240x240
                    else -> R.drawable.stock_idle_ic_round_switch_off_240x240
                }), label, Modifier.size(120.dp).clickable(enabled = enabled, onClick = stockClick({ owner.setPurifierEnabled(!purifier.fanWorking) })))
                Text(label, Modifier.padding(top = 12.dp), fontSize = 24.sp)
            }
            if (!purifier.externalPower) PowerWarning(stringResource(R.string.purifier_power_missing))
        }
        IconButton(stockClick({ showSettings = true }), Modifier.align(Alignment.TopEnd).padding(top = 32.dp, end = 48.dp).size(68.dp),
            enabled = purifier != null) {
            Image(painterResource(R.drawable.stock_enclosure_ic_a400_control_setting_136x136), title, Modifier.fillMaxSize())
        }
    }
    if (showSettings) StockFullscreenDialog({ showSettings = false }) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column {
                StockPageHeader(title, { showSettings = false })
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 48.dp)) {
                    listOf(AccessoryWorkType.LASER to R.string.stock_enclosure_laser_job,
                        AccessoryWorkType.FDM to R.string.stock_enclosure_fdm_job,
                        AccessoryWorkType.CNC to R.string.stock_enclosure_cnc_job).forEach { (type, name) ->
                        val values = settings?.automation?.get(type)
                        val job = stringResource(name)
                        val start = stringResource(if (type == AccessoryWorkType.FDM) R.string.maintenance_accessories_start else R.string.idle_control_start)
                        val stop = stringResource(if (type == AccessoryWorkType.FDM) R.string.maintenance_accessories_stop else R.string.idle_control_stop)
                        Text(job, Modifier.padding(vertical = 12.dp), color = Color(0xFF818181), fontSize = 24.sp)
                        HorizontalDivider()
                        Row(Modifier.fillMaxWidth().height(80.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(start, Modifier.weight(1f), fontSize = 26.sp)
                            StockSettingsSwitch(if (type == AccessoryWorkType.FDM) start else "$job · $start",
                                values?.autoStart == true, idle && values != null) { owner.setPurifierAutoStart(it, type) }
                        }
                        Row(Modifier.fillMaxWidth().height(80.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(stop, Modifier.weight(1f), fontSize = 26.sp)
                            PurifierStopSelector(if (type == AccessoryWorkType.FDM) stop else "$job · $stop",
                                values?.stopDelaySeconds, idle) { owner.setPurifierStopDelay(it, type) }
                        }
                    }
                    Text(stringResource(R.string.maintenance_accessories_purifier_help), Modifier.padding(vertical = 16.dp))
                }
            }
        }
    }
}

@Composable
internal fun PowerWarning(message: String) {
    Column(Modifier.fillMaxSize().background(Color(0xED212121)), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        Image(painterResource(R.drawable.stock_idle_ic_yellow_warn), null, Modifier.size(112.dp))
        Text(message, Modifier.padding(top = 24.dp), fontSize = 28.sp)
    }
}

@Composable
private fun PurifierStopSelector(label: String, seconds: Int?, enabled: Boolean, select: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled && seconds != null,
            modifier = Modifier.semantics { contentDescription = label }) {
            Text(stopDelayLabel(seconds))
        }
        DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            listOf(65535, 0, 180, 300, 480).forEach { delay ->
                DropdownMenuItem(text = { Text(stopDelayLabel(delay)) }, onClick = {
                    expanded = false
                    if (delay != seconds) select(delay)
                })
            }
        }
    }
}

@Composable
private fun stopDelayLabel(seconds: Int?): String = when (seconds) {
    null -> stringResource(R.string.maintenance_accessories_unknown)
    65535 -> stringResource(R.string.maintenance_accessories_disabled)
    0 -> stringResource(R.string.maintenance_accessories_immediately)
    180 -> stringResource(R.string.maintenance_accessories_minutes, 3)
    300 -> stringResource(R.string.maintenance_accessories_minutes, 5)
    480 -> stringResource(R.string.maintenance_accessories_minutes, 8)
    else -> pluralStringResource(R.plurals.maintenance_accessories_seconds, seconds, seconds)
}
