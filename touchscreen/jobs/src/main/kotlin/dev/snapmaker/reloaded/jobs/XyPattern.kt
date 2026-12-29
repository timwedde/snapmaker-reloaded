package dev.snapmaker.reloaded.jobs

import kotlin.math.roundToInt

/** Bed coordinates in mm, shared by the touchscreen preview and the print writer. */
object XyPattern {
    data class Point(val x: Double, val y: Double)
    data class Stroke(val tool: Int, val width: Double, val points: List<Point>)

    fun rulers(left: Double, right: Double): List<Stroke> = buildList {
        require(left in diameters && right in diameters)
        for (tool in 0..1) for (axis in 0..1) {
            // Rotate the Y ruler counterclockwise. With the tabs down, positive always reads right.
            fun point(u: Double, v: Double) =
                if (axis == 0) Point(186 + u, 200 + v) else Point(254 - v, 200 + u)

            fun fill(x: Double, bottom: Double, top: Double, span: Double, horizontal: Boolean = false) {
                val targetWidth = if (tool == 0) left * 1.1 else right
                val count = (span / targetWidth).roundToInt().coerceAtLeast(1)
                val width = span / count
                val path = buildList {
                    repeat(count) { i ->
                        val across = x + (i - (count - 1) / 2.0) * width
                        fun at(v: Double) = if (horizontal) point(v, across) else point(across, v)
                        val low = at(bottom + width / 2)
                        val high = at(top - width / 2)
                        add(if (i % 2 == 0) low else high)
                        add(if (i % 2 == 0) high else low)
                    }
                }
                add(Stroke(tool, width, path))
            }

            if (tool == 0) {
                fill(-7.5, -52.2, 52.2, 3.0, horizontal = true)
                // One tab for X, two for Y. They stay attached when the rulers leave the bed.
                if (axis == 0) fill(0.0, -12.0, -8.9, 3.0)
                else for (tab in listOf(-3.0, 3.0)) fill(tab, -12.0, -8.9, 3.0)
            }
            for (index in -10..10) {
                val end = when {
                    index == 0 -> 10.0
                    index % 5 == 0 -> 8.8
                    else -> 6.7
                }
                if (tool == 0) fill(index * 5.0, -6.1, end, 4.35)
                else fill(index * (5.0 - STEP_MM), -5.0, end - 1.6, when (right) {
                    0.6 -> 1.08
                    0.8 -> 0.8
                    0.4 -> 0.96
                    else -> 1.0
                })
            }
        }
    }

    /** One layer of five concentric frames. Three adjacent perimeters per frame. */
    fun frames(): List<Stroke> = buildList {
        for (ring in 0..4) repeat(3) { wall ->
            val radius = 12.3 - ring * 2.45 - wall * 0.4
            val lo = 200 - radius
            val hi = 200 + radius
            add(Stroke(ring % 2, 0.4, listOf(Point(lo, lo), Point(hi, lo),
                Point(hi, hi), Point(lo, hi), Point(lo, lo))))
        }
    }

    const val STEP_MM = 0.08
    private val diameters = setOf(0.2, 0.4, 0.6, 0.8)
}
