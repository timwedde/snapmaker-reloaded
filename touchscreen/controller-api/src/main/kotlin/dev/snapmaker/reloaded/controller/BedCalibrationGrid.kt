package dev.snapmaker.reloaded.controller

/** Zero-based mesh coordinates and one-based position in the stock spiral route. */
data class BedProbeLocation(val column: Int, val row: Int, val spiralOrdinal: Int)

/** A400 bed points use one-based row-major IDs; stock calibration visits them in a spiral. */
class BedCalibrationGrid(val grid: Int) {
    init { require(grid in 2..11) { "A400 grid dimension must be 2..11" } }
    val totalPoints = grid * grid
    val pointsInOrder: List<Int> = buildList {
        var left = 0; var right = grid - 1
        var top = 0; var bottom = grid - 1
        fun visit(x: Int, y: Int) { add(y * grid + x + 1) }
        while (left <= right && top <= bottom) {
            for (x in left..right) visit(x, top)
            top++
            for (y in top..bottom) visit(right, y)
            right--
            if (top <= bottom) {
                for (x in right downTo left) visit(x, bottom)
                bottom--
            }
            if (left <= right) {
                for (y in bottom downTo top) visit(left, y)
                left++
            }
        }
    }
    private val ordinals = IntArray(totalPoints).also { order ->
        pointsInOrder.forEachIndexed { index, point -> order[point - 1] = index + 1 }
    }

    /** Nominal logical XY from the supplied A400 bedlevel.h, not verified physical clearance. */
    fun nominalPosition(point: Int, toolheadId: Int): Pair<Double, Double> {
        require(toolheadId in setOf(0, 13)) { "Manual calibration requires a supported FDM toolhead" }
        val location = location(point)
        val startX = if (toolheadId == 13) 49.497 else 49.7
        val endX = if (toolheadId == 13) 349.091 else 349.6
        val startY = if (toolheadId == 13) 49.406 else 41.0
        val endY = if (toolheadId == 13) 350.305 else 342.6
        return startX + location.column * (endX - startX) / (grid - 1) to
            startY + location.row * (endY - startY) / (grid - 1)
    }

    fun location(point: Int): BedProbeLocation {
        require(point in 1..totalPoints) { "A400 point must be 1..$totalPoints for a $grid × $grid grid" }
        val index = point - 1
        return BedProbeLocation(index % grid, index / grid, ordinals[index])
    }

    companion object {
        private val cached = arrayOfNulls<BedCalibrationGrid>(12)

        fun forSize(grid: Int): BedCalibrationGrid {
            require(grid in 2..11) { "A400 grid dimension must be 2..11" }
            return cached[grid] ?: BedCalibrationGrid(grid).also { cached[grid] = it }
        }
    }
}
