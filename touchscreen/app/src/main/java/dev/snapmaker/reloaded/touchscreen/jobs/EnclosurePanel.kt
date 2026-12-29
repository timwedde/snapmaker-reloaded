package dev.snapmaker.reloaded.touchscreen.jobs

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import dev.snapmaker.reloaded.touchscreen.stockSwitch
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.controller.AccessoryWorkType
import dev.snapmaker.reloaded.touchscreen.stockClick
import dev.snapmaker.reloaded.protocol.EnclosureStatus
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockFullscreenDialog
import dev.snapmaker.reloaded.touchscreen.StockPageHeader
import dev.snapmaker.reloaded.touchscreen.settings.StockSettingsSwitch

/** Restore the mandatory laser setting once when opening settings on an older controller. */
@Composable
fun EnclosurePanel(owner: AccessoryControls, enclosure: EnclosureStatus?, idle: Boolean, error: String?) {
    var settings by rememberSaveable { mutableStateOf(false) }
    val available = idle && enclosure?.status == 2
    Box(Modifier.fillMaxSize()) {
        val context = LocalContext.current
        val doorStatus = enclosure?.let { stringResource(if (it.doorOpen) R.string.door_open else R.string.door_closed) }
        Image(painterResource(R.drawable.stock_enclosure_pic_enclosure_1064x944), doorStatus,
            Modifier.align(Alignment.TopCenter).padding(top = 64.dp).size(532.dp, 472.dp)
                .clickable(enabled = doorStatus != null) {
                    doorStatus?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
                })
        if (enclosure == null) Text(stringResource(R.string.maintenance_accessories_enclosure_absent), Modifier.align(Alignment.TopCenter).padding(top = 68.dp))
        IconButton(stockClick({ settings = true }), Modifier.align(Alignment.TopEnd).padding(top = 32.dp, end = 48.dp).size(68.dp), enabled = enclosure != null) {
            Image(painterResource(R.drawable.stock_enclosure_ic_a400_control_setting_136x136), stringResource(R.string.stock_enclosure_settings), Modifier.fillMaxSize())
        }
        EnclosureActions(enclosure, available, owner::setEnclosureLight, owner::setEnclosureFan,
            Modifier.align(Alignment.BottomCenter).padding(bottom = 75.dp), fanLabelAlignment = Alignment.Start)
    }
    if (settings) StockFullscreenDialog({ settings = false }) {
        var requested by remember(enclosure?.key) { mutableStateOf(false) }
        val laserCheck = enclosure?.doorChecks?.singleOrNull { it.workType == AccessoryWorkType.LASER.wireValue }
        LaunchedEffect(available, laserCheck, enclosure?.key) {
            if (available && laserCheck?.enabled == false && !requested) {
                requested = true
                owner.setEnclosureDoorDetection(AccessoryWorkType.LASER, true)
            }
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column {
                StockPageHeader(stringResource(R.string.stock_enclosure_settings), { settings = false })
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Column(Modifier.padding(start = 48.dp, end = 48.dp, top = 24.dp)) {
                    listOf(AccessoryWorkType.LASER to R.string.stock_enclosure_laser_job,
                        AccessoryWorkType.FDM to R.string.stock_enclosure_fdm_job,
                        AccessoryWorkType.CNC to R.string.stock_enclosure_cnc_job).forEach { (type, title) ->
                        Column(Modifier.height(175.dp)) {
                            Text(stringResource(title), fontSize = 24.sp, color = Color(0xFF6E6E6E))
                            Spacer(Modifier.height(24.dp))
                            HorizontalDivider(color = Color(0xFF2E2E2E))
                            Row(Modifier.fillMaxWidth().height(102.dp).padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.stock_enclosure_detection), Modifier.weight(1f), fontSize = 28.sp,
                                    color = if (type == AccessoryWorkType.CNC) Color(0xFFC9C9C9) else Color.White)
                                val detection = enclosure?.doorChecks?.singleOrNull { it.workType == type.wireValue }?.enabled
                                if (detection == null) Text("—")
                                else StockSettingsSwitch(if (type == AccessoryWorkType.FDM) stringResource(R.string.maintenance_accessories_door_detection) else stringResource(title),
                                    detection, available && type != AccessoryWorkType.LASER) { owner.setEnclosureDoorDetection(type, it) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun EnclosureActions(enclosure: EnclosureStatus?, enabled: Boolean, light: (Boolean) -> Unit,
    fan: (Boolean) -> Unit, modifier: Modifier = Modifier, fanLabelAlignment: Alignment.Horizontal = Alignment.CenterHorizontally) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(80.dp)) {
        EnclosureAction(stringResource(R.string.stock_enclosure_led), stringResource(R.string.print_enclosure_light),
            (enclosure?.lightLevel ?: 0) > 0, enabled, R.drawable.stock_enclosure_pic_led_select,
            R.drawable.stock_enclosure_pic_led_normal, R.drawable.stock_enclosure_pic_led_disable, light)
        EnclosureAction(stringResource(R.string.stock_enclosure_fan), stringResource(R.string.enclosure_fan),
            (enclosure?.fanSpeed ?: 0) > 0, enabled, R.drawable.stock_enclosure_pic_fan_select,
            R.drawable.stock_enclosure_pic_fan_normal, R.drawable.stock_enclosure_pic_fan_disable, fan, fanLabelAlignment)
    }
}

@Composable
private fun EnclosureAction(label: String, description: String, on: Boolean, enabled: Boolean, selected: Int,
    normal: Int, disabled: Int, action: (Boolean) -> Unit, labelAlignment: Alignment.Horizontal = Alignment.CenterHorizontally) {
    Column(Modifier.width(120.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Image(painterResource(if (on) selected else if (enabled) normal else disabled), description,
            Modifier.size(120.dp).toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = stockSwitch(action)))
        Text(label, Modifier.padding(top = 12.dp).wrapContentWidth(labelAlignment, unbounded = true).widthIn(120.dp, 180.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            fontSize = 24.sp, color = if (on) Color.White else Color(0xFF6E6E6E))
    }
}
