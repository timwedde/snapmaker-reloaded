package dev.snapmaker.reloaded.touchscreen.motion

import androidx.core.graphics.withTranslation

internal fun GuideDrawing.hotend(t: Float, exchange: Boolean) {
    val y = if (exchange) 77f else 144f
    box(0f, y+23, 640f, 109f, rail)
    box(0f, y+35, 640f, 85f, 0xff1a293e.toInt())
    box(0f, y+111, 640f, 4f, 0xff30445c.toInt())
    canvas.withTranslation(if (exchange) 224f else 320f, y) {
        line(0f, -155f, 0f, 10f, INK, 24f)
        box(-16f, -28f, 32f, 28f, dark, 6f)
        box(-128f, 0f, 256f, 229f, metal, 13f)
        box(-128f, 0f, 256f, 229f, SILVER, 13f, 2f)
        box(-123f, -3f, 246f, 14f, INK, 5f)
        box(-120f, 217f, 240f, 12f, dark, 5f)
        box(-76f, 24f, 152f, 204f, INK, 10f)
        box(-76f, 24f, 152f, 204f, 0xff526b87.toInt(), 10f, 3f)
        box(-108f, 108f, 216f, 114f, 0xff0c1421.toInt(), 5f)
        box(-71f, 123f, 142f, 94f, dark, 4f)
        for (side in -1..1 step 2) {
            val x = side * 37f
            bolt(side * 107f, 25f)
            box(side * 90f - 13, 116f, 26f, 101f, dark, 5f)
            repeat(9) { box(side * 90f - 9, 121f + it*10, 18f, 5f, INK, 2f) }
            withTranslation(x, 0f) {
                val active = !exchange && ((side < 0) == (t < .5f))
                val travel = t * 2 % 1
                val highlight = BLUE.opacity((pulse(travel) * 3).coerceAtMost(1f))
                shape(0xff62738a.toInt(), 13f) { moveTo(0f, 0f); quadTo(0f, -41f, x, -165f) }
                shape(0xffcedbe9.toInt(), 8f) { moveTo(0f, 0f); quadTo(0f, -41f, x, -165f) }
                box(-14f, -15f, 28f, 21f, dark, 3f)
                box(-24f, 37f, 48f, 57f, dark, 6f)
                box(-20f, 34f, 40f, 15f, metal, 3f)
                box(-17f, 58f, 34f, 27f, INK, 4f)
                line(-9f, 68f, 9f, 68f, EDGE)
                line(-9f, 74f, 9f, 74f, EDGE)
                box(-15f, 96f, 30f, 18f, metal, 3f)
                box(-10f, 111f, 20f, 105f, INK, 4f)
                bolt(0f, 185f)
                if (!exchange || side < 0) cartridge(0f, 122f, EDGE)
                if (active) {
                    shape(highlight, 5f) { moveTo(0f, 0f); quadTo(0f, -41f, x, -165f) }
                    box(-31f, 27f, 62f, 206f, highlight, 8f, 3f)
                    repeat(2) { i ->
                        withTranslation(side*(13+travel*10+i*6), -55-travel*39-i*23) {
                            rotate(side*15f)
                            shape(highlight) { moveTo(-12f, 6f); lineTo(0f, -7f); lineTo(12f, 6f); lineTo(0f, 1f); close() }
                        }
                    }
                }
            }
        }
        if (exchange) exchangeCartridge(t)
    }
}

private fun GuideDrawing.exchangeCartridge(t: Float) {
    val out = ramp(t, .18f, .38f) - ramp(t, .59f, .84f)
    val replacing = t >= .49f
    val accent = if (replacing) BLUE else GOLD
    box(5f, 100f, 64f, 139f, 0x134ab7ff, 6f)
    box(5f, 100f, 64f, 139f, BLUE, 6f, 2f)
    line(75f, 128f, 250f, 175f, BLUE.opacity(.6f*out), 2f, dash)
    line(75f, 231f, 250f, 278f, BLUE.opacity(.6f*out), 2f, dash)
    cartridge(37 + 221*out, 122 + 58*out, accent)
    if (replacing) arrow(135f, 117f, 195f, 64f, BLUE.opacity(out))
    else arrow(213f, 117f, 15f, 64f, GOLD.opacity(out))
    if (t > .85f) {
        val alpha = pulse((t - .85f) / .15f)
        canvas.drawCircle(127f, 75f, 22f, brush(0xff0e354c.toInt().opacity(alpha)))
        canvas.drawCircle(127f, 75f, 22f, brush(BLUE.opacity(alpha), 2f))
        shape(BLUE.opacity(alpha), 4f) { moveTo(116f, 75f); lineTo(124f, 83f); lineTo(139f, 66f) }
    }
}

private fun GuideDrawing.cartridge(x: Float, y: Float, accent: Int) = canvas.withTranslation(x, y) {
    box(-17f, -18f, 34f, 26f, metal, 4f)
    box(-26f, 0f, 52f, 84f, dark, 5f)
    box(-26f, 0f, 52f, 84f, EDGE, 5f, 2f)
    box(-19f, 4f, 38f, 61f, INK, 2f)
    repeat(10) { box(-20f, it*6f+5, 40f, 3f, metal, 1f) }
    box(-28f, 71f, 56f, 35f, 0xff192432.toInt(), 5f)
    box(-28f, 71f, 56f, 35f, accent, 5f, 2f)
    shape(GOLD) {
        moveTo(-12f, 106f); lineTo(12f, 106f); lineTo(10f, 115f)
        lineTo(3f, 124f); lineTo(-3f, 124f); lineTo(-10f, 115f); close()
    }
    line(-8f, 96f, 8f, 96f, GOLD, 1.8f)
    shape(GOLD, 1.8f) {
        for (i in -1..1) { moveTo(i*6f, 91f); rQuadTo(4f, -3f, 0f, -8f) }
    }
}
