package dev.snapmaker.reloaded.touchscreen.motion

import android.graphics.*
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import kotlin.math.*

@Composable
internal fun AmbientBackground(welcome: Boolean = false) {
    val scene = remember(welcome) { AmbientScene(welcome) }
    Motion(Modifier.fillMaxSize(), 10_000) { phase, width, height -> scene.draw(this, phase, width, height) }
}

private class Glow(
    val x: Int, val y: Int, val rx: Int, val ry: Int, color: Int, opacity: Float, val dx: Int, val dy: Int,
) {
    val paint = Paint().apply {
        shader = RadialGradient(0f, 0f, 1f, intArrayOf(255, 227, 138, 41, 0).map {
            color or ((it * opacity).roundToInt() shl 24)
        }.toIntArray(), null, Shader.TileMode.CLAMP)
    }
}

internal class AmbientScene(welcome: Boolean) {
    // Smooth gradients have no sharp detail. Blend the five layers at 1/5 scale, then filter once.
    private val buffer = createBitmap(256, 160)
    private val canvas = Canvas(buffer).apply { scale(.2f, .2f) }
    private val filter = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bounds = Rect()
    private val glows = if (welcome) listOf(
        Glow(155, 235, 635, 475, 0x425783, .94f, 125, 124),
        Glow(1030, 40, 650, 510, 0xa5593f, .88f, 88, 189),
        Glow(415, 800, 670, 475, 0xd3764d, .87f, 170, 102),
        Glow(1240, 680, 550, 600, 0x24416d, .85f, 87, 130),
        Glow(600, 385, 540, 350, 0x070e1f, .91f, 60, 55),
    ) else listOf(
        Glow(140, 120, 600, 485, 0x52607d, .84f, 142, 88),
        Glow(1010, 95, 760, 570, 0x192e55, .66f, 110, 93),
        Glow(776, 839, 580, 403, 0xc46c4a, .9f, 190, 75),
        Glow(1270, 615, 475, 480, 0x34466c, .68f, 105, 63),
        Glow(248, 664, 500, 480, 0x04050d, .97f, 120, 35),
    )

    fun draw(target: Canvas, phase: Float, width: Float, height: Float) {
        canvas.drawColor(0xff0b1021.toInt())
        glows.forEachIndexed { index, glow ->
            val angle = (2 * PI * phase + index * 1.72).toFloat()
            canvas.withSave {
                translate(glow.x + glow.dx * sin(angle), glow.y + glow.dy * cos(angle))
                scale(glow.rx * (1f + .09f * sin(angle)), glow.ry.toFloat())
                drawCircle(0f, 0f, 1f, glow.paint)
            }
        }
        bounds.set(0, 0, width.roundToInt(), height.roundToInt())
        target.drawBitmap(buffer, null, bounds, filter)
    }
}
