package dev.snapmaker.reloaded.touchscreen.machining

import kotlin.math.abs

/** NewPrintController.getAutoThickness uses optical distances, not the commanded Z coordinates. */
internal data class ThicknessReference(val s1: Double, val s2: Double) {
    fun millimeters(spot: Double): Double {
        require(s1.isFinite() && s2.isFinite() && spot.isFinite() && s1 != s2)
        val offset = s2 * 153.9 - s1 * 173.9
        val distance = (20 * s1 + offset) * 173.9 / (20 * spot + offset)
        require(distance.isFinite() && distance > 0)
        return 173.9 - distance + 10
    }

    fun verified(spot: Double) = abs(millimeters(spot) - 10) < 0.2
}

/** Stock LaserDistanceMeasureProcess works on the middle fifth of a clockwise-rotated image. */
internal fun thicknessSpot(width: Int, pixels: IntArray): Double? {
    require(width > 0 && pixels.isNotEmpty() && pixels.size % width == 0)
    val height = pixels.size / width
    val low = pixels.min()
    val contrast = pixels.max() - low
    if (contrast == 0) return null
    val bright = BooleanArray(pixels.size) { (pixels[it] - low) * 255 >= contrast * 128 }
    val queue = IntArray(pixels.size)
    var result: Double? = null
    for (start in pixels.indices) {
        if (!bright[start]) continue
        var count = 0
        fun add(index: Int) {
            if (bright[index]) {
                bright[index] = false
                queue[count++] = index
            }
        }
        add(start)
        var left = width
        var right = 0
        var top = height
        var bottom = 0
        var cursor = 0
        while (cursor < count) {
            val index = queue[cursor++]
            val x = index % width
            val y = index / width
            left = minOf(left, x)
            right = maxOf(right, x)
            top = minOf(top, y)
            bottom = maxOf(bottom, y)
            if (x > 0) add(index - 1)
            if (x + 1 < width) add(index + 1)
            if (y > 0) add(index - width)
            if (y + 1 < height) add(index + width)
        }
        if (count !in 2..499) continue
        if (result != null || right - left >= 100 || bottom - top >= 100) return null
        var sum = 0.0
        var weighted = 0.0
        for (y in top..bottom) for (x in left..right) {
            val weight = pixels[y * width + x] *
                (50 - abs((left + right) * 0.5 - x)) * (50 - abs((top + bottom) * 0.5 - y))
            sum += weight
            weighted += weight * x
        }
        result = width * 0.5 - weighted / sum
    }
    return result?.takeIf { it.isFinite() && it >= -200 }
}
