package dev.snapmaker.reloaded.touchscreen.machining

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockPageHeader
import dev.snapmaker.reloaded.touchscreen.StockSectionLayout
import dev.snapmaker.reloaded.touchscreen.jobs.EnclosurePanel
import dev.snapmaker.reloaded.touchscreen.jobs.PurifierPanel

private enum class Page(val label: Int, val icon: Int) {
    MOVE(R.string.maintenance_motion_tab, R.drawable.stock_move),
    CNC(R.string.cnc_status, R.drawable.ic_control_spindle_normal),
    LASER(R.string.machining_laser, R.drawable.ic_control_laser_normal),
    ENCLOSURE(R.string.enclosure_status, R.drawable.stock_enclosure),
    PURIFIER(R.string.stock_purifier, R.drawable.stock_idle_ic_control_air_purifier_normal),
    DRYER(R.string.dryer_title, R.drawable.stock_idle_ic_control_filament_dryer_normal)
}

@Composable
internal fun MachiningWorkspace(machine: MachiningMachine?, route: String, back: () -> Unit, dryer: () -> Unit) {
    if (machine == null) {
        Column {
            StockPageHeader(stringResource(R.string.machining_unavailable), back)
        }
        return
    }
    var blocked by remember(machine) { mutableStateOf(false) }
    fun leave() {
        machine.stopSpindleOnExit()
        if (machine.canLeave) back() else blocked = true
    }
    BackHandler { leave() }
    if (blocked && !machine.canLeave) {
        dev.snapmaker.reloaded.touchscreen.StockAlertDialog(onDismissRequest = { blocked = false },
            text = { Text(stringResource(R.string.machining_busy)) },
            confirmButton = { TextButton({ blocked = false }) { Text(stringResource(R.string.settings_dismiss)) } })
    }
    LaunchedEffect(machine.canLeave) { if (machine.canLeave) blocked = false }
    if (route == "maintenance") {
        MachiningControl(machine, ::leave, dryer)
        return
    }
    val cnc = machine.head.deviceId in cncHeads
    val parameters = route == "laserParameters"
    var rotary by rememberSaveable(machine.head.serialNumber) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth()) {
            StockPageHeader(stringResource(when {
                parameters -> R.string.machining_laser_parameters
                cnc -> R.string.machining_tools
                else -> R.string.stock_home_calibration
            }), ::leave, height = 100.dp)
            if (cnc && machine.rotary != null) {
                FilterChip(rotary, { rotary = !rotary }, { Text(stringResource(R.string.machining_rotary)) },
                    Modifier.align(Alignment.CenterEnd).padding(end = 48.dp).height(68.dp),
                    enabled = machine.idle && machine.mode != ControllerMode.CNC_CALIBRATION)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                parameters && !cnc -> LaserParameters(machine)
                cnc && rotary -> RotaryOrigin(machine)
                cnc -> CncCalibration(machine)
                else -> LaserCalibration(machine)
            }
        }
    }
}

@Composable
private fun MachiningControl(machine: MachiningMachine, back: () -> Unit, dryer: () -> Unit) {
    val pages = remember(machine) {
        val online = machine.modules.filter { it.status == 2 }
        buildList {
            add(Page.MOVE)
            if (machine.head.deviceId in cncHeads) add(Page.CNC)
            else if (machine.head.deviceId != 23) add(Page.LASER)
            if (online.count { it.deviceId in setOf(5, 16) } == 1) add(Page.ENCLOSURE)
            if (online.count { it.deviceId == 7 } == 1) add(Page.PURIFIER)
            if (online.count { it.deviceId == 17 } == 1) add(Page.DRYER)
        }
    }
    var selected by rememberSaveable(machine.head.serialNumber) { mutableStateOf(Page.MOVE) }
    val page = selected.takeIf { it in pages } ?: Page.MOVE
    val accessories = remember(machine) { MachiningAccessories(machine) }
    StockSectionLayout(pages.map { stringResource(it.label) }, pages.indexOf(page), { index ->
        if (machine.canLeave) {
            if (pages[index] == Page.DRYER) dryer() else selected = pages[index]
        }
    }, title = stringResource(R.string.stock_home_control), back = back,
        icons = pages.map { it.icon }, contentPadding = PaddingValues(0.dp)) {
        Column(Modifier.fillMaxSize()) {
            if (machine.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (page != Page.CNC && page != Page.LASER)
                machine.errorText()?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp)) }
            when (page) {
                Page.MOVE -> MachiningMotion(machine)
                Page.CNC -> CncControls(machine)
                Page.LASER -> LaserControls(machine)
                Page.ENCLOSURE -> EnclosurePanel(accessories, accessories.settings.enclosure, machine.idle, machine.errorText())
                Page.PURIFIER -> {
                    LaunchedEffect(machine) { accessories.load() }
                    PurifierPanel(accessories, accessories.settings, machine.idle, machine.errorText())
                }
                Page.DRYER -> Unit
            }
        }
    }
}
