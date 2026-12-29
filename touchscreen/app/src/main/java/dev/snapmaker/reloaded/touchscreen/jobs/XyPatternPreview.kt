package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import dev.snapmaker.reloaded.jobs.XyPattern

/** Show the generated model paths without sacrificial prime lines or travel. */
@Composable
internal fun XyPatternPreview(modifier: Modifier, left: Double = 0.4, right: Double = 0.4, frames: Boolean = false) {
    val strokes = remember(left, right, frames) {
        if (frames) XyPattern.frames() else XyPattern.rulers(left, right)
    }
    Canvas(modifier) {
        val scale = if (frames) size.minDimension / 29f else minOf(size.width / 143f, size.height / 112f)
        fun position(point: XyPattern.Point) = center + Offset(
            (point.x - 200).toFloat() * scale, (200 - point.y).toFloat() * scale)
        for (stroke in strokes) {
            val color = if (stroke.tool == 0) Color(0xFF64C9FF) else Color(0xFFFFB850)
            stroke.points.zipWithNext { a, b ->
                drawLine(color, position(a), position(b), stroke.width.toFloat() * scale, StrokeCap.Round)
            }
        }
    }
}
