package dev.snapmaker.reloaded.touchscreen

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import kotlinx.coroutines.launch

private val COORDINATE_SYSTEM_MODES = listOf(false, true)

@Composable
internal fun StockCoordinateChooser(machineDisplay: Boolean, modifier: Modifier = Modifier,
    enabled: Boolean = true, select: (Boolean) -> Unit) {
    var chooseCoordinates by remember { mutableStateOf(false) }
    val popupOffset = with(LocalDensity.current) { 68.dp.roundToPx() }
    Box(modifier) {
        Row(Modifier.height(68.dp).clickable(enabled = enabled, onClick = stockClick({ chooseCoordinates = true })),
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(if (machineDisplay) R.string.stock_machine_coordinates else R.string.maintenance_coordinates),
                Modifier.offset(y = (-1).dp), color = Color.White, fontSize = 24.sp)
            Box(Modifier.size(68.dp), contentAlignment = Alignment.Center) {
                Image(painterResource(R.drawable.stock_coordinate_arrow), null, Modifier.size(68.dp))
            }
        }
        if (chooseCoordinates) StockPopupSurface({ chooseCoordinates = false },
            Modifier.size(360.dp, 218.dp), Alignment.TopStart, IntOffset(0, popupOffset), shadowElevation = 8.dp) {
            COORDINATE_SYSTEM_MODES.forEach { machine ->
                Box(Modifier.fillMaxWidth().height(109.dp)
                    .background(if (machineDisplay == machine) Color(0xFF212121) else Color.Transparent)
                    .selectable(selected = machineDisplay == machine, role = Role.RadioButton,
                        onClick = stockClick({ chooseCoordinates = false; select(machine) })), contentAlignment = Alignment.CenterStart) {
                    if (machineDisplay == machine) Image(painterResource(R.drawable.stock_settings_blue_tick),
                        null, Modifier.padding(start = 5.dp).offset(y = (-1).dp).size(68.dp))
                    Text(stringResource(if (machine) R.string.stock_machine_coordinates else R.string.maintenance_coordinates),
                        Modifier.padding(start = 73.dp).offset(y = (-1).dp),
                        color = if (machineDisplay == machine) Color(0xFF1A41F5) else Color.White, fontSize = 28.sp)
                }
            }
        }
    }
}

private val JOG_STEPS = listOf(100000, 10000, 1000, 100)
private val JOG_PAD_SHAPE = RoundedCornerShape(16.dp)
private val JOG_B_PILL_SHAPE = RoundedCornerShape(60.dp)

@Composable
private fun JogDirectionButton(
    axis: MotionAxis,
    direction: Int,
    modifier: Modifier,
    coordinates: CoordinateInfo?,
    enabled: Boolean,
    step: Int,
    isScrolling: () -> Boolean,
    jog: (axis: MotionAxis, distance: FixedPoint, target: FixedPoint) -> Unit,
) {
    val delta = direction * if (axis == MotionAxis.B) rotaryStep(step) else step
    val current = coordinates?.coordinates?.singleOrNull { it.axis == axis.wireValue }?.value
    val target = current?.let {
        try { FixedPoint(Math.addExact(FixedPoint.fromUnits(it).milliunits, delta)) }
        catch (_: IllegalArgumentException) { null }
        catch (_: ArithmeticException) { null }
    }
    val allowed = enabled && target != null && !isScrolling()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val label = stringResource(if (direction < 0) R.string.maintenance_jog_negative else R.string.maintenance_jog_positive, axis.name)
    val diameter = when (axis) { MotionAxis.B -> 108.dp; MotionAxis.Z -> 120.dp; else -> 84.dp }
    IconButton(stockClick({ jog(axis, FixedPoint(delta), checkNotNull(target)) }),
        modifier.size(diameter).semantics { contentDescription = label },
        enabled = allowed, interactionSource = interaction) {
        val icon = when (axis) {
            MotionAxis.Z -> when {
                direction > 0 && !allowed -> R.drawable.stock_control_btn_control_up_disabled_88x88
                direction > 0 && pressed -> R.drawable.btn_control_up_pressed_80x80
                direction > 0 -> R.drawable.stock_control_btn_control_up_normal_88x88
                !allowed -> R.drawable.stock_control_btn_control_down_disabled_88x88
                pressed -> R.drawable.btn_control_down_pressed_80x80
                else -> R.drawable.stock_control_btn_control_down_normal_88x88
            }
            MotionAxis.B -> when {
                direction > 0 && !allowed -> R.drawable.ic_control_b_left_disable
                direction > 0 && pressed -> R.drawable.ic_control_b_left_press
                direction > 0 -> R.drawable.ic_control_b_left_normal
                !allowed -> R.drawable.ic_control_b_right_disable
                pressed -> R.drawable.ic_control_b_right_press
                else -> R.drawable.ic_control_b_right_normal
            }
            else -> null // XY arrows are part of the steering image.
        }
        if (icon != null) Image(painterResource(icon), null, Modifier.requiredSize(diameter))
    }
}

/** fragment_a400_control_move keeps the selected row when switching between XYZ and B.
 * The FDM owner takes a signed distance. Machining confirms the corresponding logical target. */
@Composable
internal fun StockJogPad(coordinates: CoordinateInfo?, enabled: Boolean, step: Int, selectStep: (Int) -> Unit,
    modifier: Modifier = Modifier, rotary: Boolean = false, onRotaryPage: (Boolean) -> Unit = {},
    jog: (axis: MotionAxis, distance: FixedPoint, target: FixedPoint) -> Unit) {
    val pager = rememberPagerState { if (rotary) 2 else 1 }
    val onB by remember { derivedStateOf { rotary && pager.currentPage == 1 } }
    val scope = rememberCoroutineScope()
    val isScrolling = remember(pager) { { pager.isScrollInProgress } }
    if (rotary) LaunchedEffect(onB) { onRotaryPage(onB) }

    Box(modifier.size(794.dp, 352.dp).background(Color(0xFF090909), JOG_PAD_SHAPE)) {
        JOG_STEPS.forEachIndexed { index, value ->
            Box(Modifier.offset(6.dp, (40 + index * 77 - if (index == 3) 12 else 0).dp).size(173.dp, 65.dp)
                .selectable(step == value, role = Role.RadioButton, onClick = stockClick({ selectStep(value) })),
                contentAlignment = Alignment.CenterStart) {
                if (step == value) Image(painterResource(R.drawable.stock_control_pic_a400_vertical_tab_bg_checked),
                    null, Modifier.fillMaxSize())
                val distance = if (onB) rotaryStep(value) else value
                val number = if (distance < 1000) (distance / 1000.0).toString() else (distance / 1000).toString()
                val label = if (onB) "$number°" else stringResource(R.string.maintenance_jog_step, number)
                val formatted = remember(step == value, label) {
                    buildAnnotatedString {
                        if (step == value) withStyle(SpanStyle(letterSpacing = 3.5.sp)) { append("• ") }
                        append(label)
                    }
                }
                Text(formatted, Modifier.padding(start = if (step == value) 24.dp else 45.dp),
                    color = if (step == value) Color.White else Color(0xFF6E6E6E), fontSize = 24.sp)
            }
        }
        VerticalPager(pager, Modifier.offset(191.dp, 6.dp).size(597.dp, 340.dp)
            .clip(JOG_PAD_SHAPE).background(Color(0xFF212121)), userScrollEnabled = rotary) { page ->
            Box(Modifier.fillMaxSize()) {
                if (page == 0) {
                    Box(Modifier.offset(58.dp, 29.dp).size(282.dp), contentAlignment = Alignment.Center) {
                        Image(painterResource(if (enabled) R.drawable.stock_control_btn_a400_steering_view_400x400
                            else R.drawable.stock_control_btn_a400_steering_view_disabled_400x400), null, Modifier.fillMaxSize())
                        Text("XY", Modifier.offset(y = (-1).dp), color = if (enabled) Color(0xFFC9C9C9) else Color(0xFF4D4D4D), fontSize = 28.sp)
                        JogDirectionButton(MotionAxis.Y, 1, Modifier.align(Alignment.TopCenter), coordinates, enabled, step, isScrolling, jog)
                        JogDirectionButton(MotionAxis.Y, -1, Modifier.align(Alignment.BottomCenter), coordinates, enabled, step, isScrolling, jog)
                        JogDirectionButton(MotionAxis.X, -1, Modifier.align(Alignment.CenterStart), coordinates, enabled, step, isScrolling, jog)
                        JogDirectionButton(MotionAxis.X, 1, Modifier.align(Alignment.CenterEnd), coordinates, enabled, step, isScrolling, jog)
                    }
                    JogDirectionButton(MotionAxis.Z, 1, Modifier.offset(397.dp, 24.dp), coordinates, enabled, step, isScrolling, jog)
                    Box(Modifier.offset(397.dp, 144.dp).size(120.dp, 52.dp), contentAlignment = Alignment.Center) {
                        Text("Z", color = if (enabled) Color.White else Color(0xFF6E6E6E), fontSize = 24.sp)
                    }
                    JogDirectionButton(MotionAxis.Z, -1, Modifier.offset(397.dp, 196.dp), coordinates, enabled, step, isScrolling, jog)
                } else {
                    Box(Modifier.align(Alignment.Center).size(311.dp, 120.dp)
                        .background(Color(0xFF090909), JOG_B_PILL_SHAPE).padding(horizontal = 6.dp)) {
                        // JogPanelViewPagerAdapter maps left to counterclockwise, which increments B.
                        JogDirectionButton(MotionAxis.B, 1, Modifier.align(Alignment.CenterStart), coordinates, enabled, step, isScrolling, jog)
                        Text("B", Modifier.align(Alignment.Center), fontSize = 24.sp, color = Color(0xFFC9C9C9))
                        JogDirectionButton(MotionAxis.B, -1, Modifier.align(Alignment.CenterEnd), coordinates, enabled, step, isScrolling, jog)
                    }
                }
            }
        }
        if (rotary) Column(Modifier.align(Alignment.CenterEnd).size(50.dp, 100.dp)
            .clickable(onClick = stockClick({ scope.launch { pager.animateScrollToPage(if (onB) 0 else 1) } })),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            repeat(2) { page ->
                Image(painterResource(if (pager.currentPage == page) R.drawable.ic_view_pager_normal
                    else R.drawable.ic_view_pager_select), null, Modifier.size(10.dp))
                if (page == 0) Spacer(Modifier.height(12.dp))
            }
            Text(if (onB) "XYZ" else "B", Modifier.padding(top = 6.dp), color = Color(0xFFC9C9C9), fontSize = 18.sp)
        }
    }
}

private fun rotaryStep(linear: Int) = when (linear) {
    100000 -> 90000
    100 -> 200
    else -> linear
}
