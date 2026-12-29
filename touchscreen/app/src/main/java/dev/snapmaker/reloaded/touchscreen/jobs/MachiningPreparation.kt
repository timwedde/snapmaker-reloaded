package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.MachiningReview
import dev.snapmaker.reloaded.jobs.JobMetadata
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.machining.rememberOriginMode
import dev.snapmaker.reloaded.touchscreen.stockClick

@Composable
internal fun MachiningPreparation(review: MachiningReview, name: String, busy: Boolean,
    cancel: () -> Unit, exitSetup: (() -> Unit)?, confirm: () -> Unit, stop: (() -> Unit)?,
    position: ((SetupOperation) -> Unit)?, notices: @Composable () -> Unit) {
    val ready = review.phase == JobPhase.READY
    val laser = review.identity.workType == WorkType.LASER
    val rotary = review.metadata.isRotate == true
    val canPosition = ready && review.checkpoint == null && position != null
    val metadata = review.metadata
    var step by remember { mutableIntStateOf(0) }
    val originMode = rememberOriginMode()
    var focus by remember { mutableStateOf<FocusMethod?>(null) }
    val groups = originGroups(review.identity.workType, rotary, originMode.advanced)
    val originStep = step - if (laser) 1 else 0
    val boundary = groups.size + if (laser) 1 else 0
    val last = boundary + 1
    val title = when {
        step == last -> R.string.mj_safety
        step == boundary -> R.string.mj_boundary
        originStep < 0 -> if (canPosition) R.string.setup_focus else R.string.mj_focus
        else -> R.string.mj_origin
    }
    Column(Modifier.fillMaxSize().padding(48.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Text(stringResource(if (laser) R.string.mj_laser else R.string.mj_cnc), style = MaterialTheme.typography.headlineMedium)
            Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${step + 1} / ${last + 1}", style = MaterialTheme.typography.titleLarge)
        }
        notices()
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        HorizontalDivider()
        var manual by remember(review, step) { mutableStateOf(false) }
        var focusVerified by remember(review, focus) { mutableStateOf(false) }
        var origin by remember(step) { mutableStateOf(false) }
        var tool by remember(step) { mutableStateOf(false) }
        var stock by remember(step) { mutableStateOf(false) }
        val proceed = when {
            step == last -> origin && tool && (!rotary || stock) && (!review.requiresManualReview || manual)
            originStep < 0 -> focus != null && (!ready || review.checkpoint != null || focusVerified)
            else -> true
        }
        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(48.dp)) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.machining_job_head, metadata.toolhead.orEmpty(), review.head.deviceId))
                Text(if (rotary) stringResource(R.string.machining_job_rotary, checkNotNull(metadata.diameterMm))
                    else stringResource(R.string.machining_job_flat))
                if (step == boundary) BoundaryDrawing(metadata)
                else {
                    Text(stringResource(R.string.machining_job_coordinates), style = MaterialTheme.typography.titleLarge)
                    val selected = groups.getOrNull(originStep) ?: if (step == last) "XYZB" else "Z"
                    for (axis in if (rotary) "XYZB" else "XYZ") {
                        val index = "XYZAB".indexOf(axis)
                        Text(stringResource(R.string.machining_job_axis, axis.toString(),
                            review.coordinates.coordinates.single { it.axis == index }.value,
                            review.coordinates.originOffsets.single { it.axis == index }.value,
                            if (axis == 'B') "°" else "mm"), color = if (axis in selected) Color.White else Color.Gray)
                    }
                    if (originStep < 0) focus?.illustration(review.head.deviceId, rotary)?.let {
                        Image(painterResource(it), null, Modifier.fillMaxWidth().height(170.dp))
                    }
                    if (step == last) Image(painterResource(if (laser) R.drawable.stock_job_pic_laser_goggles_224x224
                        else R.drawable.stock_job_pic_setup_for_cnc_job_safety_goggles), null, Modifier.height(144.dp))
                }
            }
            key(step) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(title), style = MaterialTheme.typography.headlineMedium)
                    when {
                        originStep in groups.indices -> {
                            if (originStep == 0 && !rotary) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                listOf(false, true).forEach { mode ->
                                    FilterChip(originMode.advanced == mode, stockClick({ originMode.select(mode) }), enabled = !busy,
                                        modifier = Modifier.heightIn(min = 64.dp),
                                        label = { Text(stringResource(if (mode) R.string.mj_advanced else R.string.mj_basic)) })
                                }
                            }
                            Text(stringResource(R.string.mj_axis, groups[originStep]), style = MaterialTheme.typography.titleLarge)
                            if (canPosition) PositionControls(review, groups[originStep], busy, checkNotNull(position))
                        }
                        step == boundary -> {
                            BoundaryDetails(metadata)
                            if (canPosition) BoundaryControls(review, busy, checkNotNull(position))
                        }
                        step == last -> {
                            focus?.let { Text(stringResource(it.label())) }
                            ManualMachiningCheck(review, manual) { manual = it }
                            SafetyCheck(R.string.machining_job_check_origin, origin) { origin = it }
                            SafetyCheck(if (laser) R.string.machining_job_check_laser else R.string.machining_job_check_cnc, tool) { tool = it }
                            if (rotary) SafetyCheck(R.string.machining_job_check_rotary, stock) { stock = it }
                        }
                        else -> {
                            Text(stringResource(if (canPosition) R.string.setup_focus_help else R.string.mj_focus_help))
                            focusMethods(review.head.deviceId, rotary).forEach { method ->
                                FilterChip(focus == method, stockClick({ focus = method }), enabled = !busy,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
                                    label = { Text(stringResource(method.label())) })
                            }
                            if (ready && review.checkpoint == null) focus?.let {
                                if (canPosition) FocusControls(review, it, busy, checkNotNull(position))
                                SafetyCheck(R.string.setup_focus_verified, focusVerified) { focusVerified = it }
                            }
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
            StockSecondaryButton(cancel, enabled = !busy) { Text(stringResource(R.string.cancel)) }
            if (ready && exitSetup != null) StockSecondaryButton(exitSetup, enabled = !busy) { Text(stringResource(R.string.mj_control)) }
            if (stop != null) StockSecondaryButton(stop) { Text(stringResource(R.string.stock_stop), color = MaterialTheme.colorScheme.error) }
            Spacer(Modifier.weight(1f))
            // Bind taps to the page that was drawn. A second Next tap must never act as Start.
            val page = step
            if (page > 0) StockSecondaryButton({ step = page - 1 }, enabled = !busy) { Text(stringResource(R.string.maintenance_back)) }
            StockPrimaryButton({
                if (step == page) {
                    if (page != last) step = page + 1
                    else if (proceed && (!laser || focus != null)) confirm()
                }
            }, Modifier.widthIn(min = 230.dp).height(92.dp),
                enabled = !busy && proceed) {
                Text(stringResource(if (step != last) R.string.stock_next else if (ready) R.string.machining_job_start else R.string.stock_resume))
            }
        }
    }
}

private fun FocusMethod.illustration(head: Int, rotary: Boolean): Int? = when (this) {
    FocusMethod.MANUAL -> if (head == 2) null else if (rotary) R.drawable.stock_job_focus_10w_four_axis_manual_focus else R.drawable.stock_job_focus_10w_manual_focus
    FocusMethod.TOUCH, FocusMethod.LEVER, FocusMethod.TARGET -> when (head) {
        14 -> if (rotary) R.drawable.stock_job_focus_10w_four_axis_touch_material else R.drawable.stock_job_focus_10w_touch_material
        23 -> if (rotary) R.drawable.stock_job_focus_2w_four_axis_touch_material else R.drawable.stock_job_focus_2w_touch_material
        else -> if (rotary) R.drawable.stock_job_focus_20w_four_axis_touch_material else R.drawable.stock_job_focus_20w_touch_material
    }
    else -> null
}

private fun FocusMethod.label() = when (this) {
    FocusMethod.AUTO -> R.string.mj_auto
    FocusMethod.THICKNESS -> R.string.mj_thickness
    FocusMethod.TARGET -> R.string.mj_target
    FocusMethod.MANUAL -> R.string.mj_manual
    FocusMethod.LEVER -> R.string.mj_lever
    FocusMethod.DIAMETER -> R.string.mj_diameter
    FocusMethod.TOUCH -> R.string.mj_touch
}

@Composable
private fun BoundaryDetails(metadata: JobMetadata) {
    val axes = if (metadata.isRotate == true) "XYZB" else "XYZ"
    val inferred = axes.any { it in metadata.inferredBounds }
    Text(stringResource(if (inferred) R.string.mj_inferred else R.string.mj_preview))
    for (axis in axes) {
        val unit = if (axis == 'B') "°" else "mm"
        val prefix = if (axis in metadata.inferredBounds) "≈ " else ""
        val range = metadata.previewBounds(axis)
        Text("$axis   " + (range?.let { "$prefix${it.start} … ${it.endInclusive} $unit" } ?: "—"))
    }
    if (axes.any { metadata.previewBounds(it) == null }) Text(stringResource(R.string.mj_missing), color = Color(0xFFFFB800))
}

@Composable
private fun BoundaryDrawing(metadata: JobMetadata) {
    val preview = metadata.boundaryPreview()
    if (preview == null) {
        Image(painterResource(R.drawable.stock_job_pic_toolhead_run_boundary), null, Modifier.height(180.dp))
        return
    }
    Text(if (metadata.isRotate == true) stringResource(R.string.mj_unwrapped) else "X × Y")
    val density = androidx.compose.ui.platform.LocalDensity.current
    val boundaryStroke = remember(density) { Stroke(with(density) { 4.dp.toPx() }) }
    Canvas(Modifier.fillMaxWidth().height(270.dp).padding(16.dp)) {
        val x = preview.horizontal
        val y = preview.y
        val left = minOf(x.start, 0.0)
        val top = maxOf(y.endInclusive, 0.0)
        val width = (maxOf(x.endInclusive, 0.0) - left).coerceAtLeast(0.001)
        val height = (top - minOf(y.start, 0.0)).coerceAtLeast(0.001)
        val scale = minOf(size.width / width, size.height / height)
        fun point(a: Double, b: Double) = Offset((size.width / 2 + (a - left - width / 2) * scale).toFloat(),
            (size.height / 2 + (top - b - height / 2) * scale).toFloat())
        val origin = point(0.0, 0.0)
        drawLine(Color.Gray, Offset(0f, origin.y), Offset(size.width, origin.y), 2.dp.toPx())
        drawLine(Color.Gray, Offset(origin.x, 0f), Offset(origin.x, size.height), 2.dp.toPx())
        val start = point(x.start, y.endInclusive)
        val end = point(x.endInclusive, y.start)
        drawRect(Color(0xFF419CFF), start, Size(end.x - start.x, end.y - start.y), style = boundaryStroke)
        drawCircle(Color.White, 7.dp.toPx(), origin)
    }
}

@Composable
private fun SafetyCheck(label: Int, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = change).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Checkbox(checked, onCheckedChange = null)
        Text(stringResource(label), style = MaterialTheme.typography.titleMedium)
    }
}
