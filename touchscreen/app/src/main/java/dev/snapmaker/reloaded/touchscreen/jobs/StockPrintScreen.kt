package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.unit.DpOffset
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobState
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockBlueGradient
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.stockClick
import dev.snapmaker.reloaded.touchscreen.StockSound
import kotlinx.coroutines.flow.StateFlow

private val TERMINAL_PHASES = setOf(JobPhase.COMPLETED, JobPhase.STOPPED)
private val ACTIVE_PHASES = setOf(JobPhase.WORKING, JobPhase.PAUSED)
private val ACTIVE_BG_COLORS = listOf(Color(0xFF0D335F), Color(0xFF04040B))
private val ROUND_PILL_SHAPE = RoundedCornerShape(130.dp)
private val REPEAT_BUTTON_SHAPE = RoundedCornerShape(50.dp)
private val CARD_SHAPE = RoundedCornerShape(12.dp)

/** Geometry and assets from fragment_a400_print and view_a400_print_details. */
@Composable
internal fun StockPrintScreen(job: JobState, file: StoredJob?, tuning: PrintTuningState?, missing: Set<PrintTelemetry>,
    elapsed: StateFlow<Long?>, progress: @Composable () -> DisplayProgress, busy: Boolean, canStop: Boolean, home: (() -> Unit)?,
    pause: () -> Unit, resume: () -> Unit, stop: () -> Unit, review: (() -> Unit)?,
    settings: () -> Unit, temperature: (Int) -> Unit, again: () -> Unit, next: () -> Unit, complete: () -> Unit,
    notices: @Composable () -> Unit, fixtures: @Composable () -> Unit,
    machiningPanel: (@Composable () -> Unit)? = null, adjustmentsAllowed: Boolean = true,
    matchingMode: Boolean = true, nozzleSlots: Int = 1) {
    val machining = machiningPanel != null
    val terminal = job.phase in TERMINAL_PHASES
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().drawWithCache {
            if (terminal) {
                onDrawBehind { drawRect(Color.Black) }
            } else {
                val brush = Brush.radialGradient(
                    ACTIVE_BG_COLORS,
                    center = Offset(size.width * .26f, size.height * .5f),
                    radius = 300.dp.toPx(),
                )
                onDrawBehind { drawRect(brush) }
            }
        })
        if (home != null && !terminal) Row(Modifier.padding(start = 48.dp, top = 34.dp).clickable(onClick = stockClick(home, StockSound.SWITCH)), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.stock_print_ic_print_home), stringResource(R.string.stock_print_home), Modifier.size(68.dp), tint = Color.Unspecified)
            Text(stringResource(R.string.stock_print_home), Modifier.padding(start = 12.dp), fontSize = 34.sp, fontWeight = FontWeight.Bold)
        }
        val modelTop = if (terminal) (maxHeight - 408.dp) / 2 + 30.dp else 180.dp
        Box(Modifier.offset(x = if (terminal) 92.dp else 48.dp, y = modelTop).size(512.dp, 408.dp), contentAlignment = Alignment.Center) {
            Image(painterResource(when (job.identity?.workType) {
                WorkType.CNC -> R.drawable.stock_job_base_cnc
                WorkType.LASER -> R.drawable.stock_job_base_laser
                else -> R.drawable.stock_print_base
            }), null, Modifier.fillMaxSize())
            file?.let { JobThumbnail(it, 310.dp) }
        }
        if (terminal) {
            Box(Modifier.align(Alignment.BottomEnd).padding(end = 132.dp, bottom = 246.dp).size(400.dp)) {
                val color = if (job.phase == JobPhase.COMPLETED) Color(0xFF62C864) else Color(0xFF818181)
                val outerStroke = remember(density) { Stroke(with(density) { 10.dp.toPx() }) }
                val innerStroke = remember(density) { Stroke(with(density) { 2.dp.toPx() }) }
                Canvas(Modifier.fillMaxSize()) {
                    drawCircle(color, radius = size.minDimension / 2 - 5.dp.toPx(), style = outerStroke)
                    drawCircle(Color(0xFF212121), radius = size.minDimension / 2 - 18.dp.toPx(), style = innerStroke)
                }
                Column(Modifier.fillMaxWidth().padding(top = 88.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Surface(color = Color.Transparent, shape = ROUND_PILL_SHAPE, border = BorderStroke(2.dp, Color(0xFF212121))) {
                        Row(Modifier.padding(start = 12.dp, end = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (job.phase == JobPhase.COMPLETED) {
                                Image(painterResource(R.drawable.stock_print_success), null, Modifier.size(48.dp))
                                Spacer(Modifier.width(4.dp))
                            }
                            Text(stringResource(if (job.phase == JobPhase.COMPLETED) R.string.stock_job_finished else if (machining) R.string.machining_job_stopped else R.string.print_stopped),
                                fontSize = 20.sp, color = color)
                        }
                    }
                    TerminalElapsedText(elapsed)
                    Text(stringResource(R.string.stock_print_elapsed), Modifier.padding(top = 20.dp), fontSize = 28.sp, color = Color(0xFFC9C9C9))
                }
            }
            Row(Modifier.align(Alignment.BottomEnd).padding(end = 90.dp, bottom = 74.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                TerminalJobButton(job, busy, again, next, matchingMode)
                StockPrimaryButton(complete, Modifier.size(230.dp, 92.dp), enabled = !busy) { Text(stringResource(R.string.stock_print_complete)) }
            }
        } else {
            StockProgressRow(file?.displayName ?: job.identity?.fileName.orEmpty(), progress)
            Row(Modifier.align(Alignment.TopEnd).padding(end = 40.dp, top = 222.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (machiningPanel != null) machiningPanel() else {
                    val allowed = !busy && job.connected && !job.emergencyStopReported && job.phase in ACTIVE_PHASES
                    repeat(tuning?.extruders ?: nozzleSlots) { index ->
                        val extruder = tuning?.takeUnless { PrintTelemetry.NOZZLES in missing }?.fdm?.extruders?.singleOrNull { it.index == index }
                        PrintTemperatureCard(stringResource(if (index == 0) R.string.stock_left_temp else R.string.stock_right_temp),
                            if (index == 0) R.drawable.stock_print_icon_nozzle_left_gray_64x64 else R.drawable.stock_print_icon_nozzle_right_gray_64x64,
                            extruder?.currentTemperature?.toInt(), extruder?.targetTemperature?.toInt(), tuning?.nozzleRange?.last ?: 300, allowed && extruder != null) { temperature(index) }
                    }
                    val bed = tuning?.takeUnless { PrintTelemetry.BED in missing }?.bed?.zones?.singleOrNull { it.index == 0 }
                    PrintTemperatureCard(stringResource(R.string.stock_bed_temp), R.drawable.stock_print_icon_heated_bed_gray_64x64,
                        bed?.currentTemperature?.toInt(), bed?.targetTemperature, 110, allowed && bed != null) { temperature(2) }
                }
            }
            Row(Modifier.align(Alignment.BottomEnd).padding(end = 130.dp, bottom = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.CenterVertically) {
                RoundPrintButton(R.drawable.stock_print_icon_setting_68x68, stringResource(if (machining) R.string.mj_settings else R.string.stock_printing_settings), 96.dp,
                    adjustmentsAllowed && !busy && job.connected && !job.emergencyStopReported && job.phase in ACTIVE_PHASES, settings, StockSound.SWITCH)
                when (job.phase) {
                    JobPhase.READY -> if (review != null) StockPrimaryButton(review, Modifier.size(136.dp), enabled = !busy && job.connected) { Text(stringResource(R.string.stock_print)) }
                    JobPhase.PAUSED -> RoundPrintButton(R.drawable.stock_print_icon_a400_resume, stringResource(R.string.stock_resume), 136.dp,
                        matchingMode && !busy && job.connected && !job.emergencyStopReported, resume)
                    else -> RoundPrintButton(R.drawable.stock_print_icon_a400_pause, stringResource(R.string.stock_pause), 136.dp,
                        !busy && job.connected && job.phase == JobPhase.WORKING, pause)
                }
                RoundPrintButton(R.drawable.stock_print_icon_a400_stop, stringResource(R.string.stock_stop), 96.dp, canStop, stop)
            }
        }
        Column(Modifier.align(Alignment.TopCenter).padding(top = 112.dp, start = 48.dp, end = 48.dp)) { notices() }
        Column(Modifier.align(Alignment.BottomStart).padding(24.dp)) { fixtures() }
    }
}

@Composable
private fun TerminalElapsedText(elapsedFlow: StateFlow<Long?>) {
    val elapsed by elapsedFlow.collectAsStateWithLifecycle()
    Text(elapsed?.let { duration(it) } ?: "—", Modifier.padding(top = 18.dp), fontSize = 40.sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun StockProgressRow(fileName: String, computeProgress: @Composable () -> DisplayProgress) {
    val progress = computeProgress()
    Row(Modifier.offset(x = 80.dp, y = 618.dp).width(510.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(102.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(progress = { progress.fraction }, modifier = Modifier.fillMaxSize(),
                color = Color(0xFF62C864), trackColor = Color(0xFF6E6E6E), strokeWidth = 6.dp)
            Text(progress.label, fontSize = 28.sp, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.padding(start = 16.dp)) {
            Text(fileName, autoSize = TextAutoSize.StepBased(26.sp, 34.sp), fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(progress.subtitle, Modifier.padding(top = 4.dp), color = Color(0xFF818181), fontSize = 20.sp)
        }
    }
}

@Composable
internal fun RoundPrintButton(icon: Int, label: String, diameter: Dp, enabled: Boolean, action: () -> Unit, sound: StockSound = StockSound.CLICK) {
    Surface(stockClick(action, sound), Modifier.size(diameter), enabled = enabled, shape = CircleShape,
        color = if (enabled) Color(0xFF212121) else Color(0xFF2E2E2E), contentColor = if (enabled) Color.White else Color(0xFF585858)) {
        val background = if (diameter == 136.dp && enabled) Modifier.background(StockBlueGradient) else Modifier
        Box(background.fillMaxSize(), contentAlignment = Alignment.Center) { Icon(painterResource(icon), label, Modifier.size(68.dp)) }
    }
}

@Composable
internal fun PrintGaugeCard(
    label: String,
    icon: Int,
    reading: Number?,
    maximum: Int,
    titleColor: Color,
    enabled: Boolean,
    action: () -> Unit,
    centerContent: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val gaugeStroke = remember(density) { Stroke(with(density) { 6.dp.toPx() }, cap = StrokeCap.Round) }
    Surface(stockClick(action), Modifier.size(192.dp, 309.dp), enabled = enabled, shape = CARD_SHAPE, color = Color(0xFF1D1D23)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Image(painterResource(icon), null, Modifier.padding(top = 16.dp).size(68.dp))
            Text(label, Modifier.padding(top = 12.dp), color = titleColor, fontSize = 20.sp)
            Box(Modifier.size(170.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize().padding(12.dp)) {
                    drawArc(Color(0xFF2E2E2E), 135f, 270f, false, style = gaugeStroke)
                    if (reading != null) drawArc(Color(0xFF1A41F5), 135f, 270f * (reading.toFloat() / maximum).coerceIn(0f, 1f), false, style = gaugeStroke)
                }
                centerContent()
            }
        }
    }
}

@Composable
private fun PrintTemperatureCard(label: String, icon: Int, current: Int?, target: Int?, max: Int, enabled: Boolean, action: () -> Unit) {
    PrintGaugeCard(label, icon, current, max, Color(0xFFC9C9C9), enabled, action) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(current?.let { "$it°C" } ?: "—", fontSize = 28.sp, fontWeight = FontWeight.Bold)
            HorizontalDivider(Modifier.padding(top = 8.dp).width(48.dp), color = Color.White, thickness = 2.dp)
            Text(target?.let { "$it°C" } ?: "—", Modifier.padding(top = 12.dp), fontSize = 20.sp)
        }
    }
}

/** Stock completion uses one split button to select Print Again or Next Job. */
@Composable
private fun TerminalJobButton(job: JobState, busy: Boolean, again: () -> Unit, next: () -> Unit, repeatAllowedByMode: Boolean) {
    var repeat by remember(job.identity, job.phase) { mutableStateOf(true) }
    var menuOpen by remember { mutableStateOf(false) }
    val repeatAllowed = repeatAllowedByMode && job.connected && !job.emergencyStopReported
    val againLabel = if (job.identity?.workType == WorkType.FDM) R.string.stock_print_again else R.string.mj_repeat
    val label = stringResource(if (repeat) againLabel else R.string.stock_next_job)
    Box(Modifier.size(260.dp, 92.dp)) {
        OutlinedButton(stockClick(if (repeat) again else next), Modifier.fillMaxSize(),
            enabled = !busy && (!repeat || repeatAllowed), shape = REPEAT_BUTTON_SHAPE,
            border = BorderStroke(4.dp, Color(0xFFC9C9C9)), contentPadding = PaddingValues(start = 16.dp, end = 76.dp)) {
            Text(label, maxLines = 1, fontWeight = FontWeight.Bold,
                autoSize = TextAutoSize.StepBased(16.sp, 28.sp))
        }
        IconButton(onClick = stockClick({ menuOpen = true }), enabled = !busy,
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 6.dp).size(68.dp)) {
            Icon(painterResource(R.drawable.stock_print_drop_up), stringResource(R.string.stock_print_job_options),
                Modifier.size(60.dp), tint = Color.Unspecified)
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false },
            // Keep the popup beside the completion ring on the 1280 × 800 display.
            modifier = Modifier.width(260.dp), offset = DpOffset((-208).dp, 8.dp),
            containerColor = Color(0xFF212121)) {
            DropdownMenuItem(text = { Text(stringResource(againLabel), fontSize = 28.sp) },
                onClick = stockClick({ repeat = true; menuOpen = false }), enabled = repeatAllowed && !busy)
            DropdownMenuItem(text = { Text(stringResource(R.string.stock_next_job), fontSize = 28.sp) },
                onClick = stockClick({ repeat = false; menuOpen = false }), enabled = !busy)
        }
    }
}
