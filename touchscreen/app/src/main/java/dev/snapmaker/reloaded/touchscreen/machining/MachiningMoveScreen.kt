package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.touchscreen.*
import dev.snapmaker.reloaded.touchscreen.R
import java.util.Locale

private class MovePrompt(val title: String, val action: suspend (ControllerSession) -> Unit)
private val connector = Color(0xFF2E2E2E)
private val readout = Color(0xFF6E6E6E)

private val MovePromptShape = RoundedCornerShape(16.dp)
private val SINGLE_AXIS = MotionAxis.entries.associateWith { listOf(it) }

@Composable
private fun MoveOriginButton(
    selected: List<MotionAxis>,
    modifier: Modifier,
    enabled: Boolean,
    onRequest: (String) -> Unit,
) {
    val label = stringResource(R.string.mm_zero, selected.joinToString(""))
    val title = stringResource(R.string.mm_store, label)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val all = selected.size > 1
    val icon = when {
        all && !enabled -> R.drawable.ic_a400_set_all_origin_disable
        all && pressed -> R.drawable.ic_a400_set_all_origin_press
        all -> R.drawable.ic_a400_set_all_origin_normal
        !enabled -> R.drawable.ic_a400_set_origin_disable
        pressed -> R.drawable.ic_a400_set_origin_press
        else -> R.drawable.ic_a400_set_origin_normal
    }
    Image(painterResource(icon), label, modifier.size(if (all) 96.dp else 68.dp)
        .clickable(interaction, indication = null, enabled = enabled, onClick = stockClick({ onRequest(title) })))
}

/** A400 fragment_a400_control_move, with a separate sheet for axis homing and absolute targets. */
@Composable
internal fun MachiningMotion(machine: MachiningMachine) {
    val initial = machine.snapshot.coordinates
    val valid = initial.validFrame()
    val ready = machine.idle && valid && initial.homed
    val axes = if (machine.rotary == null) xyz else xyzb
    var step by rememberSaveable { mutableIntStateOf(1000) }
    var position by remember { mutableStateOf(false) }
    var prompt by remember(machine, initial, machine.idle) { mutableStateOf<MovePrompt?>(null) }
    val resources = LocalResources.current
    val values = rememberScrollState()
    var rotaryPage by remember { mutableStateOf(false) }
    LaunchedEffect(rotaryPage) { values.animateScrollTo(if (rotaryPage) values.maxValue else 0) }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 68.dp)) {
        Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.Center) {
            if (!initial.homed || !valid) Text(stringResource(R.string.mm_require_home), fontSize = 20.sp)
            else if (initial.coordinateSystem != 1) Text(stringResource(R.string.mm_require_work), fontSize = 20.sp)
        }
        Box(Modifier.size(794.dp, 328.dp).background(Color(0xFF090909), RoundedCornerShape(16.dp))) {
            Row(Modifier.offset(32.dp, 8.dp).size(523.dp, 68.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                val machineLabel = stringResource(R.string.mm_machine)
                val workLabel = stringResource(R.string.mm_work)
                StockCoordinateChooser(initial.coordinateSystem == 0, enabled = machine.idle && valid) { absolute ->
                    val system = if (absolute) CoordinateSystem.MACHINE else CoordinateSystem.WORK
                    if (system.wireValue != initial.coordinateSystem) {
                        prompt = MovePrompt(if (absolute) machineLabel else workLabel) {
                            machine.frameChecked(it, initial, system, idleMotion)
                        }
                    }
                }
                TextButton(stockClick({ position = true }), enabled = machine.idle) {
                    Text(stringResource(R.string.mm_position), color = Color(0xFFC9C9C9))
                    Image(painterResource(R.drawable.stock_settings_forward), null, Modifier.size(44.dp))
                }
            }
            Box(Modifier.offset(32.dp, 76.dp).size(523.dp, 1.dp).background(connector))
            Column(Modifier.offset(y = 91.dp).size(433.dp, 216.dp).verticalScroll(values),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (axis in axes) Row(Modifier.fillMaxWidth().height(68.dp).padding(start = 32.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    val value = if (valid) String.format(Locale.US, "%.2f", initial.logical(axis)) else "—"
                    Row(Modifier.weight(1f).padding(end = 32.dp)) {
                        Text(axis.name, Modifier.alignByBaseline(), color = readout, fontSize = 34.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.weight(1f))
                        Text(value, Modifier.alignByBaseline(), color = readout,
                            fontSize = if (value.length > 9) 26.sp else 34.sp, fontWeight = FontWeight.Bold)
                        Text(axis.unitLabel(), Modifier.alignByBaseline(), color = readout, fontSize = 20.sp)
                    }
                    MoveOriginButton(SINGLE_AXIS.getValue(axis), Modifier, ready && initial.coordinateSystem == 1) { title ->
                        prompt = MovePrompt(title) { wire ->
                            machine.originChecked(wire, initial, SINGLE_AXIS.getValue(axis).map { AxisPosition(it, FixedPoint(0)) }, idleMotion)
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.size(34.dp, 3.dp).background(connector))
                }
            }
            Box(Modifier.offset(433.dp, 91.dp).size(3.dp, 216.dp).background(connector))
            Box(Modifier.offset(436.dp, 198.dp).size(18.dp, 3.dp).background(connector))
            MoveOriginButton(axes, Modifier.offset(460.dp, 151.dp), ready && initial.coordinateSystem == 1) { title ->
                prompt = MovePrompt(title) { wire ->
                    machine.originChecked(wire, initial, axes.map { AxisPosition(it, FixedPoint(0)) }, idleMotion)
                }
            }
            val title = stringResource(R.string.mm_home)
            MachiningHome(machine.idle) {
                prompt = MovePrompt(title) { machine.homeChecked(it, HomeAxis.ALL, idleMotion) }
            }
        }
        Spacer(Modifier.height(24.dp))
        StockJogPad(initial, ready, step, { step = it }, rotary = machine.rotary != null, onRotaryPage = { rotaryPage = it }) {
                axis, _, target ->
            val targets = listOf(AxisPosition(axis, target))
            prompt = MovePrompt(resources.getString(R.string.mm_move_to, targets.description())) {
                machine.moveChecked(it, initial, targets, idleMotion)
            }
        }
        Spacer(Modifier.height(48.dp))
    }
    prompt?.let { request ->
        MotionConfirmation(request.title, { prompt = null }) { machine.perform(block = request.action) }
    }
    if (position) StockFullscreenDialog({ position = false }) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
            Surface(Modifier.width(900.dp), shape = RoundedCornerShape(16.dp)) {
                Column {
                    StockPageHeader(stringResource(R.string.mm_position), { position = false }, height = 100.dp)
                    AbsolutePosition(machine)
                }
            }
        }
    }
}

@Composable
private fun MachiningHome(enabled: Boolean, home: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val icon = when {
        !enabled -> R.drawable.pic_a400_control_home_bg_disable
        pressed -> R.drawable.pic_a400_control_home_bg_pressed
        else -> R.drawable.pic_a400_control_home_bg_normal
    }
    Box(Modifier.offset(614.dp, 16.dp).size(164.dp, 296.dp)
        .clickable(interaction, indication = null, enabled = enabled, onClick = stockClick(home)),
        contentAlignment = Alignment.Center) {
        Image(painterResource(icon), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        Text(stringResource(R.string.maintenance_home), Modifier.offset(y = 37.dp),
            color = if (enabled) Color(0xFFC9C9C9) else readout, fontSize = 26.sp)
    }
}
