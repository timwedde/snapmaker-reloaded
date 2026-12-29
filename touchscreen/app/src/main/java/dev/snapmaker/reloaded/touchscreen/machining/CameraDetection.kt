package dev.snapmaker.reloaded.touchscreen.machining

import kotlin.math.abs
import kotlin.math.roundToInt

/** A400CameraCalibration10wViewModel.process, on the already rotated photograph. */
internal fun detectCameraPoints(width: Int, height: Int, gray: IntArray): List<CameraPoint>? {
    if (gray.size != width * height) return null
    return detectCameraPoints(width, height) { x, y, w, h, crop ->
        for (row in 0 until h) {
            val start = (y + row) * width + x
            gray.copyInto(crop, row * w, start, start + w)
        }
    }
}

internal fun detectCameraPoints(
    width: Int,
    height: Int,
    readStrip: (x: Int, y: Int, w: Int, h: Int, out: IntArray) -> Unit,
): List<CameraPoint>? {
    if (width < 7 || height < 8) return null

    fun line(x: Int, y: Int, w: Int, h: Int, vertical: Boolean): CameraLine? {
        val count = w * h
        val crop = IntArray(count)
        readStrip(x, y, w, h, crop)
        normalize(crop, w, h)
        var low = crop[0]
        var high = crop[0]
        for (i in 1 until count) {
            val v = crop[i]
            if (v < low) low = v
            if (v > high) high = v
        }
        if (low == high) return null
        // Stretch to 0..255 and threshold at 128 after rounding, as in stock.
        val threshold = low + high
        val px = IntArray(count)
        val py = IntArray(count)
        var darkCount = 0
        for (i in 0 until count) {
            if (2 * crop[i] < threshold) {
                val u = i % w
                val v = i / w
                px[darkCount] = if (vertical) v else u
                py[darkCount] = if (vertical) u else v
                darkCount++
            }
        }
        val fit = fitLine(px, py, darkCount, if (vertical) h else w) ?: return null
        val offset = if (vertical) x - fit.slope * y else y - fit.slope * x
        return CameraLine(fit.slope, fit.intercept + offset)
    }

    val top = line(width * 2 / 5, height / 3, width / 5, height / 8, false) ?: return null
    val bottom = line(width * 2 / 5, height * 4 / 7, width / 5, height / 8, false) ?: return null
    val left = line(width * 3 / 10, height * 6 / 15, width / 7, height / 5, true) ?: return null
    val right = line(width * 3 / 5, height * 6 / 15, width / 7, height / 5, true) ?: return null

    // Keep x = m*y + c for the sides so a perfectly vertical mark is well defined.
    fun cross(edge: CameraLine, side: CameraLine): CameraPoint? {
        val x = (side.slope * edge.intercept + side.intercept) / (1 - edge.slope * side.slope)
        val y = edge.slope * x + edge.intercept
        if (!x.isFinite() || !y.isFinite()) return null
        return CameraPoint(x.toInt(), y.toInt())
    }
    return listOfNotNull(cross(top, left), cross(top, right), cross(bottom, right), cross(bottom, left))
        .takeIf { it.validCameraPoints(width, height) }
}

private fun normalize(gray: IntArray, w: Int, h: Int) {
    var total = 0L
    for (v in gray) total += v
    val mean = (total / gray.size).toInt()
    for (y in 0 until h step 30) for (x in 0 until w step 30) {
        val right = minOf(x + 30, w)
        val bottom = minOf(y + 30, h)
        var sum = 0
        for (v in y until bottom) for (u in x until right) sum += gray[v * w + u]
        val shift = ((sum / ((right - x) * (bottom - y)) - mean) * .8).roundToInt()
        for (v in y until bottom) for (u in x until right) {
            val i = v * w + u
            gray[i] = (gray[i] - shift).coerceIn(0, 255)
        }
    }
}

private data class CameraLine(val slope: Double, val intercept: Double) {
    fun error(x: Int, y: Int) = abs(slope * x + intercept - y)
}

private fun fitLine(px: IntArray, py: IntArray, initialCount: Int, length: Int): CameraLine? {
    fun rounded(value: Double) = (value * 10000).roundToInt() / 10000.0
    // Reject fits that clip away more than 90% of the original dark pixels.
    if (initialCount == 0) return null
    var m = initialCount
    while (m >= 2) {
        var sx = 0L
        var sy = 0L
        var xx = 0L
        var xy = 0L
        for (i in 0 until m) {
            val x = px[i].toLong()
            val y = py[i].toLong()
            sx += x
            sy += y
            xx += x * x
            xy += x * y
        }
        val n = m.toDouble()
        val denominator = xx * n - sx * sx
        if (denominator <= 0) return null
        val slope = rounded((xy * n - sx * sy) / denominator)
        val line = CameraLine(slope, rounded((sy - slope * sx) / n))
        var worst = 0.0
        for (i in 0 until m) {
            val err = line.error(px[i], py[i])
            if (err > worst) worst = err
        }
        if (worst < 1) {
            // Require support along the strip, not a few isolated specks.
            val covered = BooleanArray(length)
            var coveredCount = 0
            for (i in 0 until m) {
                val x = px[i]
                if (!covered[x]) {
                    covered[x] = true
                    coveredCount++
                }
            }
            return line.takeIf { coveredCount * 2 >= length }
        }
        val cutoff = worst * .8
        var keep = 0
        for (i in 0 until m) {
            if (line.error(px[i], py[i]) <= cutoff) {
                px[keep] = px[i]
                py[keep] = py[i]
                keep++
            }
        }
        m = keep
        if (m * 10 < initialCount) return null
    }
    return null
}
