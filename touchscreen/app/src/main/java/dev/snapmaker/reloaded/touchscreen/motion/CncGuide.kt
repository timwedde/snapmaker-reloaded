package dev.snapmaker.reloaded.touchscreen.motion

import android.graphics.Typeface
import androidx.core.graphics.withTranslation
import kotlin.math.min

internal fun GuideDrawing.cnc(t: Float, highPower: Boolean) {
    val bed = ramp(t, .1f, .44f)
    val x = 181 + 139*ramp(t, .45f, .79f)
    val dy = 60*bed
    val tip = 193 + 24*bed + 67*ramp(t, .79f, .95f)
    repeat(2) { side ->
        val post = if (side == 0) 39f else 556f
        box(post, 0f, 45f, 404f, dark, 2f)
        box(post+6f, 0f, 6f, 386f, EDGE)
    }
    box(0f, 52f, 640f, 102f, rail, 4f)
    box(0f, 64f, 640f, 76f, 0xff405169.toInt())
    box(0f, 70f, 640f, 4f, 0xff293749.toInt())
    box(0f, 134f, 640f, 5f, 0xff2b394b.toInt())
    canvas.withTranslation(0f, dy) { workpiece() }
    canvas.withTranslation(x, 0f) { spindle(tip, highPower) }
    line(x, tip+4, x, 257+dy, BLUE, 2f, dash)
    when {
        t < .45f -> arrow(320f, 408+dy, 90f, 25f, BLUE.opacity(pulse(t/.45f)))
        t < .8f -> arrow(x+89, tip-20, 0f, 58f, BLUE.opacity(pulse((t-.45f)/.35f)))
        else -> canvas.drawCircle(320f, 317f, 25f, brush(BLUE.opacity(pulse((t-.8f)/.2f)), 3f))
    }
    val fade = 1 - min(ramp(t, 0f, .048f), 1 - ramp(t, .96f, 1f))
    if (fade > 0) box(0f, 0f, 640f, 480f, INK.opacity(fade*.82f))
}

private fun GuideDrawing.workpiece() {
    box(18f, 204f, 604f, 162f, 0xff755539.toInt(), 5f)
    box(18f, 204f, 604f, 148f, 0xffbd9461.toInt(), 4f)
    repeat(18) { line(31+34f*it, 206f, 31+34f*it, 352f, 0xff937049.toInt(), 1f) }
    repeat(8) { line(20f, 210+20f*it, 620f, 210+20f*it, 0xff937049.toInt(), 1f) }
    box(23f, 366f, 594f, 11f, dark, 3f)
    box(137f, 224f, 366f, 118f, 0xffbb7f42.toInt(), 2f)
    box(137f, 224f, 366f, 102f, 0xffedc789.toInt(), 2f)
    shape(0xffdaad70.toInt(), 1.5f) {
        repeat(7) {
            moveTo(142f, 232+it*14f)
            rQuadTo(50f, -6f, 99f, 0f)
            rQuadTo(49f, 6f, 130f, 0f)
            rQuadTo(81f, -6f, 126f, 0f)
        }
    }
    for (row in 0..1) {
        canvas.withTranslation(97f, 241+row*64f) { clamp() }
        canvas.withTranslation(543f, 241+row*64f) { scale(-1f, 1f); clamp() }
    }
    canvas.drawOval(295f, 245f, 345f, 269f, brush(0x33287fee))
    canvas.drawOval(295f, 245f, 345f, 269f, brush(0xff1463c8.toInt(), 3f))
    line(286f, 257f, 354f, 257f, 0xff135aaa.toInt(), 2.5f)
    line(320f, 239f, 320f, 275f, 0xff135aaa.toInt(), 2.5f)
    canvas.drawCircle(320f, 257f, 4f, brush(0xff084593.toInt()))
}

private fun GuideDrawing.clamp() {
    box(-29f, -11f, 16f, 27f, dark, 2f)
    box(47f, -17f, 18f, 17f, dark, 2f)
    box(-29f, -20f, 94f, 9f, metal, 3f)
    box(-3f, -34f, 6f, 47f, metal, 1f)
    box(-16f, -32f, 32f, 12f, INK, 4f)
    box(-5f, -38f, 10f, 7f, SILVER, 2f)
    for (i in -2..2) line(i*5f, -29f, i*5f, -23f, EDGE, 1f)
}

private fun GuideDrawing.spindle(tip: Float, high: Boolean) {
    shape(INK, 13f) { moveTo(-20f, 45f); quadTo(-22f, 0f, 30f, -28f) }
    box(-53f, 20f, 106f, 95f, dark, 6f)
    box(-8f, tip-88, 16f, 61f, metal, 2f)
    box(-15f, tip-62, 30f, 31f, dark, 4f)
    box(-13f, tip-40, 26f, 10f, INK, 3f)
    box(-4f, tip-30, 8f, 30f, metal, 1f)
    repeat(4) { line(-4f, tip-5-it*5, 4f, tip-9-it*5, INK, 1.8f) }
    val w = if (high) 146f else 139f
    val h = if (high) 114f else 95f
    val bottom = tip - if (high) 67 else 82
    canvas.withTranslation(if (high) -22f else -11f, bottom-h) {
        box(-w/2, 0f, w, h, metal, 5f)
        box(-w/2, 0f, w, 8f, dark, 2f)
        box(-w/2, h-12, w, 13f, dark, 2f)
        bolt(w/2-12, 18f)
        bolt(-w/2+12, 18f)
        repeat(5) { box(w/2-38, 35+6f*it, 28f, 3f, 0xff40536c.toInt(), 1f) }
        drawText(if (high) "200 W" else "50 W", -57f, 45f, brush(INK).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        })
        if (high) {
            shape(GOLD) { moveTo(-61f, 95f); lineTo(-49f, 74f); lineTo(-37f, 95f); close() }
            line(-49f, 81f, -49f, 88f, INK)
            line(-49f, 91f, -49f, 92f, INK)
        }
    }
}
