package dev.snapmaker.reloaded.touchscreen.motion

import android.graphics.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.core.graphics.withSave
import androidx.core.graphics.withTranslation
import kotlin.math.*

internal enum class Guide(val durationMs: Int) {
    UNLOAD(1600), EXCHANGE(5840), CNC_50W(5720), CNC_200W(5640)
}

@Composable
internal fun TechnicalGuide(guide: Guide, modifier: Modifier) {
    val drawing = remember { GuideDrawing() }
    Motion(modifier, guide.durationMs) { t, w, h -> drawing.draw(this, guide, t, w, h) }
}

internal fun ramp(t: Float, start: Float, end: Float): Float {
    val x = ((t - start) / (end - start)).coerceIn(0f, 1f)
    return x * x * (3 - 2 * x)
}

internal fun pulse(t: Float) = sin(PI.toFloat() * t).coerceIn(0f, 1f)

internal const val BLUE = 0xff58c4ff.toInt()
internal const val GOLD = 0xffffbe61.toInt()
internal const val INK = 0xff101a29.toInt()
internal const val SILVER = 0xffabc1d5.toInt()
internal const val EDGE = 0xff8199b0.toInt()

/** Reusable paints and paths in the same 640 × 480 coordinates as the motion studies. */
internal class GuideDrawing {
    lateinit var canvas: Canvas
        private set
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val matrix = Matrix()
    val metal = LinearGradient(0f, 0f, 1f, 0f, intArrayOf(0xff8296ad.toInt(), 0xffe3edf6.toInt(), SILVER, 0xff687c97.toInt()), null, Shader.TileMode.CLAMP)
    val dark = LinearGradient(0f, 0f, 1f, 0f, intArrayOf(0xff2e4055.toInt(), 0xff54677c.toInt(), 0xff29394f.toInt(), 0xff152031.toInt()), null, Shader.TileMode.CLAMP)
    val rail = LinearGradient(0f, 0f, 0f, 1f, intArrayOf(0xff3a4b63.toInt(), 0xff8295ab.toInt(), 0xff495d73.toInt(), 0xff28384b.toInt()), null, Shader.TileMode.CLAMP)
    val dash = DashPathEffect(floatArrayOf(6f, 7f), 0f)
    private val background = Paint().apply {
        shader = RadialGradient(320f, 240f, 320f, 0xff21334b.toInt(), 0xff0a111f.toInt(), Shader.TileMode.CLAMP)
    }

    fun draw(target: Canvas, guide: Guide, t: Float, width: Float, height: Float) {
        canvas = target
        val scale = min(width / 640, height / 480)
        target.withSave {
            translate((width - 640 * scale) / 2, (height - 480 * scale) / 2)
            scale(scale, scale)
            clipRect(0, 0, 640, 480)
            drawRect(0f, 0f, 640f, 480f, background)
            repeat(20) { line(it*32f, 0f, it*32f, 480f, 0x1f718aaf, 1f) }
            repeat(15) { line(0f, it*32f, 640f, it*32f, 0x1f718aaf, 1f) }
            when (guide) {
                Guide.UNLOAD, Guide.EXCHANGE -> hotend(t, guide == Guide.EXCHANGE)
                Guide.CNC_50W, Guide.CNC_200W -> cnc(t, guide == Guide.CNC_200W)
            }
        }
    }

    fun brush(color: Int, stroke: Float = 0f, effect: PathEffect? = null): Paint = paint.apply {
        shader = null
        this.color = color
        style = if (stroke > 0) Paint.Style.STROKE else Paint.Style.FILL
        strokeWidth = stroke
        pathEffect = effect
    }

    fun box(x: Float, y: Float, w: Float, h: Float, color: Int, r: Float = 0f, stroke: Float = 0f) {
        canvas.drawRoundRect(x, y, x+w, y+h, r, r, brush(color, stroke))
    }

    fun box(x: Float, y: Float, w: Float, h: Float, finish: LinearGradient, r: Float = 0f) {
        matrix.setScale(w, h)
        matrix.postTranslate(x, y)
        finish.setLocalMatrix(matrix)
        canvas.drawRoundRect(x, y, x+w, y+h, r, r, brush(Color.WHITE).also { it.shader = finish })
    }

    fun line(x: Float, y: Float, x2: Float, y2: Float, color: Int, width: Float = 2f, effect: PathEffect? = null) =
        canvas.drawLine(x, y, x2, y2, brush(color, width, effect))

    fun shape(color: Int, stroke: Float = 0f, build: Path.() -> Unit) {
        path.rewind()
        path.build()
        canvas.drawPath(path, brush(color, stroke))
    }

    fun bolt(x: Float, y: Float) {
        canvas.drawCircle(x, y, 5f, brush(INK))
        canvas.drawCircle(x, y, 5f, brush(EDGE, 1.3f))
        line(x-2, y, x+2, y, EDGE, 1.4f)
    }

    fun arrow(x: Float, y: Float, degrees: Float, length: Float, color: Int) = canvas.withTranslation(x, y) {
        rotate(degrees)
        line(-length, 0f, -5f, 0f, color, 5f)
        shape(color) { moveTo(0f, 0f); lineTo(-17f, -10f); lineTo(-14f, 0f); lineTo(-17f, 10f); close() }
    }
}

internal fun Int.opacity(value: Float) = (this and 0xffffff) or ((255 * value).roundToInt() shl 24)
