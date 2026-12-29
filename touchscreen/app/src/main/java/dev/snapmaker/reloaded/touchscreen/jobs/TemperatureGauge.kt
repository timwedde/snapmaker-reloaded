package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.touchscreen.stockClick
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.touchscreen.R
import kotlin.math.*

/** Stock RotateButtonView geometry. Dial edits stay local until Heat/Apply is pressed. */
@Composable
internal fun TemperatureGauge(label: String, current: Double?, target: Int?, minimum: Int, maximum: Int,
    draft: Int, changeDraft: (Int) -> Unit, enabled: Boolean, stop: () -> Unit, heat: () -> Unit) {
    var edited by remember(label, target) { mutableStateOf(false) }
    val shownTarget = if (edited) draft else target
    val bed = minimum == 0
    val count = if (bed) 23 else 29
    // A400FilamentControlFragment uses %3d for both readings. The bed uses %d.
    fun reading(value: Int?) = value?.toString()?.padStart(if (bed) 0 else 3) ?: "—"
    Box(Modifier.size(570.dp), contentAlignment = Alignment.Center) {
        ControlDial(label, minimum, maximum, 5, count, draft, shownTarget, current, enabled,
            "${minimum}℃", "${maximum}℃", change = { edited = true; changeDraft(it) })
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, Modifier.offset(x = if (bed) 0.dp else (-1).dp),
                color = Color(0xFF6E6E6E), fontSize = 24.sp, lineHeight = 30.sp)
            Row(Modifier.offset(x = (-1).dp), verticalAlignment = Alignment.Top) {
                for (part in listOf(reading(current?.toInt()), "/", reading(shownTarget))) Text(part, color = Color.White,
                    fontSize = 72.sp, lineHeight = 90.sp, fontWeight = FontWeight.Bold)
                Text("°C", if (bed) Modifier.padding(start = 4.dp, top = 12.dp) else Modifier.padding(top = 7.dp),
                    color = if (bed) Color.White else Color(0xFFBDBDBD),
                    fontSize = 34.sp, fontWeight = FontWeight.Bold)
            }
            Text(stringResource(R.string.stock_current_target), Modifier.offset(x = (-1).dp),
                color = Color(0xFF6E6E6E), fontSize = 20.sp, lineHeight = 26.sp)
        }
        val heating = (target ?: 0) > 0
        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = if (bed) 20.dp else 10.dp)
            .size(228.dp, 117.dp).clickable(enabled = enabled, onClick = stockClick(if (heating) stop else heat)),
            contentAlignment = Alignment.Center) {
            Image(painterResource(if (heating) R.drawable.stock_control_pic_a400_cnc_on_bg
                else R.drawable.stock_control_pic_a400_cnc_off_bg), null, Modifier.fillMaxSize())
            Text(stringResource(if (heating) R.string.maintenance_stop_heating else R.string.maintenance_heat),
                color = if (bed) Color(0xFFC9C9C9) else Color.White, fontSize = 24.sp,
                fontWeight = FontWeight.Bold)
        }
        if (edited && heating && target != draft) TextButton(stockClick(heat), enabled = enabled,
            modifier = Modifier.align(Alignment.BottomCenter).offset(y = 42.dp)) {
            Text(stringResource(R.string.confirm_adjustment))
        }
    }
}

/** Shared stock arc. Only a completed gesture or accessibility selection commits a duration. */
@Composable
internal fun ControlDial(label: String, minimum: Int, maximum: Int, step: Int, count: Int,
    draft: Int, shownTarget: Int?, current: Double?, enabled: Boolean, minimumLabel: String,
    maximumLabel: String, change: (Int) -> Unit, commit: ((Int) -> Unit)? = null) {
    val latestChange by rememberUpdatedState(change)
    val latestCommit by rememberUpdatedState(commit)
    fun snap(value: Float) = minimum + ((value.coerceIn(minimum.toFloat(), maximum.toFloat()) - minimum) / step).roundToInt() * step
    val density = LocalDensity.current
    val arcStroke = remember(density) { Stroke(with(density) { 14.dp.toPx() }, cap = StrokeCap.Round) }
    val arrowStroke = remember(density) { Stroke(with(density) { 8.dp.toPx() }, join = StrokeJoin.Round) }
    val labelPaint = remember(density) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.rgb(110, 110, 110)
            textSize = with(density) { 28.dp.toPx() }
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }
    val arrowPath = remember { Path() }
    Canvas(Modifier.fillMaxSize().semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(draft.toFloat(), minimum.toFloat()..maximum.toFloat(), (maximum - minimum) / step - 1)
        if (!enabled) disabled()
        setProgress { value ->
            if (!enabled) return@setProgress false
            val selected = snap(value)
            latestChange(selected)
            latestCommit?.invoke(selected)
            true
        }
    }.pointerInput(enabled, minimum, maximum, step) {
        fun edit(position: Offset): Int? {
            val center = size.width / 2f
            val angle = ((atan2(-(position.x - center), position.y - center) * 180f / PI.toFloat()) + 360f) % 360f
            if (angle < 40f || angle > 320f) return null
            val fraction = (angle.coerceIn(45f, 315f) - 45f) / 270f
            return snap(minimum + fraction * (maximum - minimum)).also(latestChange)
        }
        if (enabled) awaitEachGesture {
            val down = awaitFirstDown()
            val center = Offset(size.width / 2f, size.height / 2f)
            if (latestCommit != null && (down.position - center).getDistance() < size.width * 0.32f) return@awaitEachGesture
            var pending = edit(down.position)
            down.consume()
            do {
                val event = awaitPointerEvent()
                val change = event.changes.singleOrNull() ?: return@awaitEachGesture
                if (change.isConsumed) return@awaitEachGesture
                if (change.pressed) pending = edit(change.position) ?: pending
                change.consume()
            } while (change.pressed)
            pending?.let { latestCommit?.invoke(it) }
        }
    }) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val radius = center.x - 28.58.dp.toPx()
        fun point(angle: Double, r: Float) = center + Offset((cos(angle) * r).toFloat(), (sin(angle) * r).toFloat())
        drawArc(Color(0xFF090909), 135f, 270f, false,
            topLeft = center - Offset(radius, radius), size = Size(radius * 2, radius * 2),
            style = arcStroke)
        val desired = shownTarget ?: 0
        for (index in 0 until count) {
            val value = minimum + index.toFloat() * (maximum - minimum) / count
            val color = when {
                current != null && current >= value -> Color(0xFFFFAB00)
                enabled && desired >= value -> Color(0xFF1A41F5)
                else -> Color(0xFF6E6E6E)
            }
            val angle = Math.toRadians(135.0 + index * 270.0 / (count - 1))
            drawLine(color, point(angle, radius - 20.dp.toPx()),
                point(angle, radius - 39.dp.toPx()), 8.dp.toPx(), StrokeCap.Round)
        }
        if (enabled && desired in minimum..maximum) {
            val angle = Math.toRadians(135.0 + 270.0 * (desired - minimum) / (maximum - minimum))
            val tip = point(angle, radius - 9.53.dp.toPx())
            val base = point(angle, radius + 9.53.dp.toPx())
            val side = Offset((-sin(angle) * 11.dp.toPx()).toFloat(), (cos(angle) * 11.dp.toPx()).toFloat())
            arrowPath.apply {
                reset()
                moveTo(tip.x, tip.y); lineTo((base + side).x, (base + side).y)
                lineTo((base - side).x, (base - side).y); close()
            }
            drawPath(arrowPath, Color(0xFF1A41F5))
            drawPath(arrowPath, Color(0xFF1A41F5), style = arrowStroke)
        }
        val lower = center.y + (radius + 14.dp.toPx()) * .7071068f + 33.dp.toPx()
        val gap = (radius + 14.dp.toPx()) * .7071068f
        drawContext.canvas.nativeCanvas.drawText(minimumLabel, center.x - gap, lower, labelPaint)
        drawContext.canvas.nativeCanvas.drawText(maximumLabel, center.x + gap, lower, labelPaint)
    }
}
