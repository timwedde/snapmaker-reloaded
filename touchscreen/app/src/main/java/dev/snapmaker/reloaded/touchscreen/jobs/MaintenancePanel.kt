@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.touchscreen.StockCoordinateChooser
import dev.snapmaker.reloaded.touchscreen.StockJogPad
import dev.snapmaker.reloaded.touchscreen.stockClick
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import dev.snapmaker.reloaded.controller.BedHeatMode
import dev.snapmaker.reloaded.protocol.BedStatus
import dev.snapmaker.reloaded.controller.IdleFilamentControls
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.control.hasMachineXyz
import dev.snapmaker.reloaded.control.controlDisplayPosition
import dev.snapmaker.reloaded.touchscreen.LocalManagedConnection
import dev.snapmaker.reloaded.touchscreen.StockBlueGradient
import dev.snapmaker.reloaded.touchscreen.StockSectionLayout
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.ControllerFaults
import kotlinx.coroutines.delay
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

private enum class ControlSection(val tab: Int, val title: Int, val icon: Int) {
    MOVE(2, R.string.maintenance_motion_tab, R.drawable.stock_move),
    FILAMENT(0, R.string.file_detail_filament, R.drawable.stock_filament),
    BED(1, R.string.maintenance_bed_tab, R.drawable.stock_bed),
    ENCLOSURE(3, R.string.enclosure_status, R.drawable.stock_enclosure),
    PURIFIER(6, R.string.stock_purifier, R.drawable.stock_idle_ic_control_air_purifier_normal),
    DRYER(5, R.string.dryer_title, R.drawable.stock_idle_ic_control_filament_dryer_normal),
}

@Composable
fun MaintenancePanel(owner: MaintenanceOwner, connect: (action: () -> Unit) -> Unit, back: () -> Unit,
    connectionsAllowed: Boolean = true, banner: @Composable () -> Unit = {}, connectionOptions: @Composable () -> Unit = {},
    nozzleTemperatureFixture: @Composable (Boolean) -> Unit = {},
    bedTemperatureFixture: @Composable (Boolean) -> Unit = {},
    initialTab: Int = 0, openDryer: (() -> Unit)? = null) {
    val state by owner.state.collectAsStateWithLifecycle()
    val hasSession by owner.hasSession.collectAsStateWithLifecycle()
    val filamentTemperature = rememberSaveable { mutableIntStateOf(IdleFilamentControls.DEFAULT_TEMPERATURE) }
    val bedTemperature = rememberSaveable { mutableIntStateOf(60) }
    var selectedTab by rememberSaveable { mutableIntStateOf(initialTab) }
    var jogStep by rememberSaveable { mutableIntStateOf(1000) }
    val managed = LocalManagedConnection.current
    val exiting by owner.exiting.collectAsStateWithLifecycle()
    fun exit(destination: () -> Unit) {
        owner.exitControl()
        destination()
    }
    BackHandler { exit(back) }
    val online = state.modules.filter { it.status == 2 }
    val sections = ControlSection.entries.filter { section ->
        when (section) {
            ControlSection.MOVE -> true
            ControlSection.FILAMENT -> (!managed && !hasSession) || online.count { it.deviceId == 0 || it.deviceId == 13 } == 1
            ControlSection.BED -> online.count { it.deviceId == 515 } == 1
            ControlSection.ENCLOSURE -> online.count { it.deviceId == 16 } == 1
            ControlSection.PURIFIER -> online.count { it.deviceId == 7 } == 1
            ControlSection.DRYER -> openDryer != null && (!managed || online.count { it.deviceId == 17 } == 1)
        }
    }
    val current = sections.firstOrNull { it.tab == selectedTab } ?: ControlSection.MOVE
    LaunchedEffect(current, state.modules, state.busy) {
        if (state.modules.isNotEmpty() && !state.busy) selectedTab = current.tab
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(owner, lifecycle, current, state.connected) {
        if (state.connected) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val accessory = when (current) {
                ControlSection.ENCLOSURE -> 16
                ControlSection.PURIFIER -> 7
                else -> null
            }
            if (accessory != null) owner.pollControl(accessory)
            while (true) {
                delay(if (accessory == null) 3000L else 1000L)
                owner.pollControl(accessory)
            }
        }
    }
    val idle = state.connected && !state.busy && state.head != null && state.fdm != null &&
        state.coordinates != null && state.controller?.mode == ControllerMode.IDLE &&
        state.controller?.motionQueued == false
    val active = state.fdm?.extruders?.singleOrNull { it.activeStatus == 1 }
    val selected = active?.index?.let { index -> Extruder.entries.singleOrNull { it.wireValue == index } }
    val dual = state.head?.deviceId == 13
    val maximum = if (dual) 300 else 275
    val recognized = active != null && IdleFilamentControls.recognized(active)
    val canExtrude = idle && selected != null && state.fdm?.let { IdleFilamentControls.canExtrude(it, selected) } == true
    Column(Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Top) {
        Column(Modifier.weight(1f).fillMaxWidth()) {
        banner()
        if (!hasSession) connectionOptions()
        if (!LocalManagedConnection.current) FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!hasSession && !LocalManagedConnection.current) StockPrimaryButton(onClick = { connect(owner::connect) }, enabled = !state.busy && connectionsAllowed) {
                Text(stringResource(R.string.maintenance_connect))
            }
            else if (hasSession) {
                if (!LocalManagedConnection.current) StockSecondaryButton({ exit(back) }) { Text(stringResource(R.string.maintenance_close)) }
            }
        }
        if (!exiting && state.busy && !managed) LinearProgressIndicator(Modifier.fillMaxWidth())
        ControllerFaults(state.faults)
        StockSectionLayout(sections.map { stringResource(it.title) }, sections.indexOf(current), { index ->
            val next = sections[index]
            if (next == ControlSection.DRYER) openDryer?.let { exit(it) } else selectedTab = next.tab
        }, title = stringResource(R.string.stock_home_control), back = { exit(back) },
            icons = sections.map { it.icon }, contentPadding = PaddingValues(0.dp)) {
        Box(if (managed) Modifier.fillMaxSize() else Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Box(if (managed) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(800.dp)) {
        if (current == ControlSection.ENCLOSURE) EnclosurePanel(owner, state.accessories?.enclosure, idle, state.error)
        else if (current == ControlSection.PURIFIER) PurifierPanel(owner, state.accessories, idle, state.error)
        else if (current == ControlSection.MOVE) JogControls(owner, state.coordinates, idle, jogStep) { jogStep = it }
        else if (current == ControlSection.BED) BedMaintenanceControls(owner, state.bed, idle, bedTemperature, bedTemperatureFixture)
        else FilamentMaintenanceControls(owner, state, selected, active, dual, maximum, recognized, canExtrude, idle, filamentTemperature, nozzleTemperatureFixture)
        if (!exiting && managed && state.busy) Box(Modifier.fillMaxSize().background(Color(0x66000000)),
            contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(80.dp)) }
        Column(Modifier.align(Alignment.BottomStart).padding(16.dp)) {
        if (!LocalManagedConnection.current) Text(stringResource(R.string.maintenance_close_help))
        state.error?.let { Text(it, Modifier.background(MaterialTheme.colorScheme.surface).padding(12.dp),
            color = MaterialTheme.colorScheme.error) }
        }
        }
        }
        }
    }
        }
}

private val CONTROL_DIVIDER_SHADES = listOf(10, 25, 47, 35)
private val CONTROL_TAB_SHAPE = RoundedCornerShape(16.dp)
private val JOG_AXES = listOf(MotionAxis.X, MotionAxis.Y, MotionAxis.Z)

@Composable
private fun ControlDivider() {
    // Four rows of the stock line_a400_drop_shadow on the control surface.
    Column(Modifier.offset(y = 132.dp).fillMaxWidth()) {
        for (shade in CONTROL_DIVIDER_SHADES) {
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(Color(shade, shade, shade)))
        }
    }
}

@Composable
private fun StockControlTabs(labels: List<String>, selected: Int, enabled: Boolean,
    modifier: Modifier = Modifier, select: (Int) -> Unit) {
    Row(modifier.requiredSize(424.dp, 80.dp).background(Color(0xFF090909), CONTROL_TAB_SHAPE).padding(6.dp)) {
        labels.forEachIndexed { index, label ->
            Box(Modifier.size(206.dp, 68.dp).background(
                if (index == selected) StockBlueGradient
                else androidx.compose.ui.graphics.SolidColor(Color.Transparent), CONTROL_TAB_SHAPE)
                .selectable(selected = index == selected, enabled = enabled, role = Role.Tab, onClick = stockClick({ select(index) })), contentAlignment = Alignment.Center) {
                Text(label, color = Color.White, fontSize = 28.sp, lineHeight = 34.sp)
            }
        }
    }
}

@Composable
private fun FilamentAction(icon: Int, disabledIcon: Int, label: String, enabled: Boolean,
    coldHint: String?, action: () -> Unit) {
    val context = LocalContext.current
    val interaction = if (coldHint == null) {
        Modifier.clickable(enabled = enabled, onClick = stockClick(action))
    } else {
        Modifier.semantics { disabled(); stateDescription = coldHint }.pointerInput(coldHint) {
            detectTapGestures { Toast.makeText(context, coldHint, Toast.LENGTH_LONG).show() }
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Image(painterResource(if (enabled) icon else disabledIcon), label,
            Modifier.size(120.dp).then(interaction))
        Text(label, color = if (enabled) Color(0xFFC9C9C9) else Color(0xFF6E6E6E), fontSize = 24.sp)
    }
}

@Composable
private fun FilamentMaintenanceControls(owner: MaintenanceOwner, state: dev.snapmaker.reloaded.control.MaintenanceState,
    selected: Extruder?, active: dev.snapmaker.reloaded.protocol.ExtruderInfo?, dual: Boolean, maximum: Int,
    recognized: Boolean, canExtrude: Boolean, idle: Boolean, draftTemperature: MutableIntState,
    nozzleTemperatureFixture: @Composable (Boolean) -> Unit) {
    var temperature by draftTemperature
    Box(Modifier.fillMaxSize()) {
        if (dual) StockControlTabs(listOf(stringResource(R.string.stock_nozzle_l), stringResource(R.string.stock_nozzle_r)),
            if (selected == Extruder.RIGHT) 1 else 0, idle && state.coordinates?.homed == true,
            Modifier.offset(48.dp, 26.dp)) { if (selected != Extruder.entries[it]) owner.selectNozzle(Extruder.entries[it]) }
        Box(Modifier.align(Alignment.TopEnd).offset(y = 14.dp).size(260.dp, 100.dp)
            .clickable(enabled = idle, onClick = stockClick(owner::parkToolheadAndBed)).padding(10.dp),
            contentAlignment = Alignment.CenterStart) {
            Text(stringResource(R.string.maintenance_park), color = Color(0xFF1A41F5),
                fontSize = 28.sp, lineHeight = 33.sp)
        }
        ControlDivider()
        Box(Modifier.offset(60.dp, 176.dp)) {
            TemperatureGauge(stringResource(if (selected == Extruder.RIGHT) R.string.stock_right_temp else R.string.stock_left_temp),
                active?.currentTemperature, active?.targetTemperature?.toInt(), 160, maximum, temperature.coerceAtMost(maximum),
                { temperature = it }, idle && selected != null && active != null && (recognized || active.targetTemperature > 0), stop = { selected?.let { owner.setTemperature(it, 0) } }) {
                selected?.let { owner.setTemperature(it, temperature.coerceAtMost(maximum)) }
            }
        }
        val coldHint = if (idle && recognized && !canExtrude) stringResource(R.string.idle_control_cold) else null
        Box(Modifier.offset(730.dp, 272.dp)) {
            FilamentAction(R.drawable.stock_control_a400_filament_unload_normal,
                R.drawable.stock_control_a400_filament_unload_disable,
                stringResource(R.string.maintenance_unload), canExtrude, coldHint) { selected?.let(owner::unload) }
        }
        Box(Modifier.offset(730.dp, 485.dp)) {
            FilamentAction(R.drawable.stock_control_a400_filament_load_normal,
                R.drawable.stock_control_a400_filament_load_disable,
                stringResource(R.string.filament_load_action), canExtrude, coldHint) { selected?.let(owner::load) }
        }
        val hint = when {
            !state.connected || state.busy -> null
            !recognized -> R.string.idle_control_nozzle
            dual && state.coordinates?.homed != true -> R.string.idle_control_switch
            else -> null
        }
        if (hint != null) Text(stringResource(hint), Modifier.align(Alignment.BottomCenter).padding(16.dp),
            fontSize = 20.sp, color = Color(0xFFC9C9C9))
        Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) { nozzleTemperatureFixture(idle && active != null) }
    }
}

@Composable
private fun BedMaintenanceControls(owner: MaintenanceOwner, bed: BedStatus?, idle: Boolean,
    draftTemperature: MutableIntState, temperatureFixture: @Composable (Boolean) -> Unit) {
    var temperature by draftTemperature
    val enabled = idle && bed != null
    val maximum = if (bed?.workMode == BedHeatMode.CENTER.wireValue) 110 else 80
    val inner = bed?.zones?.singleOrNull { it.index == 0 }
    Box(Modifier.fillMaxSize()) {
        StockControlTabs(listOf(stringResource(R.string.maintenance_bed_whole), stringResource(R.string.maintenance_bed_inner)),
            if (bed?.workMode == BedHeatMode.CENTER.wireValue) 1 else 0, enabled,
            Modifier.align(Alignment.TopCenter).padding(top = 26.dp)) {
            owner.setBedMode(if (it == 0) BedHeatMode.GLOBAL else BedHeatMode.CENTER)
        }
        ControlDivider()
        Box(Modifier.align(Alignment.TopCenter).padding(top = 136.dp)) {
            TemperatureGauge(stringResource(R.string.stock_bed_temp), inner?.currentTemperature, inner?.targetTemperature,
                0, maximum, temperature.coerceAtMost(maximum), { temperature = it }, enabled, stop = { owner.setBedTemperature(0) }) {
                owner.setBedTemperature(temperature.coerceAtMost(maximum))
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (inner == null) Text(stringResource(R.string.idle_control_bed))
            if (!LocalManagedConnection.current) bed?.zones?.sortedBy { it.index }?.forEach { zone ->
                Text(stringResource(if (zone.index == 0) R.string.maintenance_bed_inner_readout else R.string.maintenance_bed_outer_readout,
                    "%.1f".format(zone.currentTemperature), zone.targetTemperature), fontSize = 20.sp, lineHeight = 26.sp, color = Color(0xFFC9C9C9))
            }
            temperatureFixture(enabled)
        }
    }
}

@Composable
private fun JogControls(owner: MaintenanceOwner, coordinates: CoordinateInfo?, idle: Boolean,
    step: Int, selectStep: (Int) -> Unit) {
    var machineDisplay by rememberSaveable { mutableStateOf(false) }
    val validFrame = coordinates?.homed == true && coordinates.hasMachineXyz()
    Box(Modifier.fillMaxSize().padding(horizontal = 68.dp, vertical = 48.dp)) {
        if (idle && !validFrame) Text(stringResource(R.string.idle_control_home),
            Modifier.align(Alignment.TopCenter).offset(y = (-36).dp), fontSize = 20.sp)
        Box(Modifier.size(794.dp, 328.dp).background(Color(0xFF090909), CONTROL_TAB_SHAPE)) {
            StockCoordinateChooser(machineDisplay, Modifier.offset(32.dp, 8.dp)) { machineDisplay = it }
            Box(Modifier.offset(32.dp, 76.dp).size(260.dp, 1.dp).background(Color(0xFF2E2E2E)))
            JOG_AXES.forEachIndexed { index, axis ->
                val value = coordinates?.controlDisplayPosition(axis, machineDisplay)
                Row(Modifier.offset(32.dp, (99 + index * 74).dp).width(259.dp)) {
                    Text(axis.name, Modifier.alignByBaseline(), color = Color(0xFF6E6E6E), fontSize = 34.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    Text(value?.let { "%.2f".format(it) } ?: "—", Modifier.alignByBaseline(), color = Color(0xFF6E6E6E),
                        fontSize = 34.sp, fontWeight = FontWeight.Bold)
                    Text("\u00a0mm", Modifier.padding(start = 8.dp).alignByBaseline(), color = Color(0xFF6E6E6E), fontSize = 20.sp)
                }
            }
            Box(Modifier.offset(327.dp, 16.dp).size(451.dp, 296.dp)
                .clickable(enabled = idle, onClick = stockClick(owner::home)), contentAlignment = Alignment.Center) {
                Image(painterResource(if (idle) R.drawable.stock_control_home else R.drawable.stock_control_home_disabled),
                    null, Modifier.fillMaxSize())
                Text(stringResource(R.string.maintenance_home), Modifier.offset(y = 36.dp),
                    color = if (idle) Color.White else Color(0xFF6E6E6E), fontSize = 28.sp)
            }
        }
        StockJogPad(coordinates, idle && validFrame, step, selectStep, Modifier.offset(y = 352.dp)) { axis, distance, _ ->
            owner.jog(axis, distance)
        }
    }
}
