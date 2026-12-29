package dev.snapmaker.reloaded.jobs

import kotlin.math.*

/** Bounded, single-pass estimates for the file browser. Never used to authorize machine travel. */
internal class MotionReader {
    private val line = CharArray(96) // MAX_CMD_SIZE, excluding comments
    private var length = 0
    private var comment = false
    private var parentheses = false
    private var cursor = 0
    private val words = DoubleArray(26)
    private var presentMask = 0
    private fun word(key: Char) = words[key - 'A']
    private fun has(key: Char) = (presentMask and (1 shl (key - 'A'))) != 0

    private var tool = 0
    private var relative = false
    private var relativeE = false
    private var unit = 1.0
    private var extrusion = 0.0
    private val longest = DoubleArray(2)
    private val heaters = DoubleArray(3)
    private var peakPower = 0.0
    private var feed = 0.0
    private var elapsed = 0.0
    private var geometryValid = true
    private var parked = false
    private val position = DoubleArray(4)
    private val offset = DoubleArray(4)
    private val low = DoubleArray(4) { Double.POSITIVE_INFINITY }
    private val high = DoubleArray(4) { Double.NEGATIVE_INFINITY }

    fun retraction(index: Int): Double? = longest[index].takeIf { it > 0 }
    fun temperature(index: Int): Double? = heaters[index].takeIf { it > 0 }
    fun power(): Double? = peakPower.takeIf { it > 0 }?.let { round(it * 100) / 100 }
    fun seconds(): Long? = elapsed.takeIf { geometryValid && it > 0 && it.isFinite() }?.roundToLong()?.coerceAtLeast(1)
    fun bounds(): Map<Char, ClosedFloatingPointRange<Double>> = buildMap {
        if (geometryValid) for (i in position.indices) {
            if (low[i].isFinite() && high[i].isFinite()) {
                put("XYZB"[i], round(low[i] * 1000) / 1000..round(high[i] * 1000) / 1000)
            }
        }
    }

    fun accept(byte: Byte) {
        if (comment) return
        val b = byte.toInt() and 0xFF
        when {
            parentheses -> if (b == ')'.code) parentheses = false
            b == '('.code -> parentheses = true
            b == ';'.code || b == '*'.code -> comment = true
            length < line.size && b > ' '.code -> {
                line[length++] = if (b in 'a'.code..'z'.code) (b - 32).toChar() else b.toChar()
            }
        }
    }

    // G-code uses E for extrusion, including in compact words like X10E-1.
    private fun number(end: Int): Double {
        val negative = line[cursor] == '-'
        if (negative || line[cursor] == '+') cursor++
        var value = 0.0
        var divisor = 1.0
        var decimal = false
        var digits = false
        while (cursor < end) {
            val ch = line[cursor]
            if (ch == '.' && !decimal) decimal = true
            else if (ch in '0'..'9') {
                digits = true
                value = value * 10 + (ch - '0')
                if (decimal) divisor *= 10
            } else break
            cursor++
        }
        if (!digits) return Double.NaN
        return (if (negative) -value else value) / divisor
    }

    fun finish() {
        val end = length
        comment = false
        parentheses = false
        length = 0
        if (end < 2) return
        cursor = 0
        if (line[0] == 'N') {
            cursor++
            while (cursor < end && line[cursor] in '0'..'9') cursor++
        }
        if (cursor >= end - 1) return
        val command = line[cursor++]
        if (command !in "GMT") return
        val token = number(end)
        val code = token.toInt()
        if (token != code.toDouble() || end == line.size) {
            if (command == 'G') geometryValid = false
            return
        }
        // G28 can carry bare axis letters. A final park preserves the completed path,
        // but the next travel would start from an unknown machine-specific home.
        if (command == 'G' && code == 28) {
            parked = low.any { it.isFinite() }
            return
        }
        if (command == 'T') {
            if (tool != code) {
                tool = code
                extrusion = Double.NaN
            }
            return
        }
        presentMask = 0
        while (cursor < end) {
            val key = line[cursor++]
            // Marlin accepts a bare I flag for inline laser power.
            if (key == 'I' && (cursor == end || line[cursor] in 'A'..'Z') &&
                (command == 'G' && code == 1 || command == 'M' && code in 3..4)) continue
            if (key !in 'A'..'Z' || cursor == end || line[cursor] in 'A'..'Z') {
                if (command == 'G' && code in 0..3) geometryValid = false
                return
            }
            val value = number(end)
            val index = key - 'A'
            if (!value.isFinite() || (presentMask and (1 shl index)) != 0) {
                if (command == 'G') geometryValid = false
                return
            }
            words[index] = value
            presentMask = presentMask or (1 shl index)
        }
        if (command == 'M') {
            when (code) {
                82 -> relativeE = false
                83 -> relativeE = true
                104, 109, 140, 190 -> {
                    val channel = when {
                        code >= 140 -> 2
                        !has('T') && tool in 0..1 -> tool
                        has('T') && (word('T') == 0.0 || word('T') == 1.0) -> word('T').toInt()
                        else -> return
                    }
                    val target = if (has('S')) word('S') else if ((code == 109 || code == 190) && has('R')) word('R') else return
                    if (target in 0.0..500.0) heaters[channel] = max(heaters[channel], target)
                }
                3, 4 -> laserPower()
            }
            return
        }
        when (code) {
            20 -> unit = 25.4
            21 -> unit = 1.0
            90, 91 -> { relative = code == 91; relativeE = relative }
            4 -> {
                val dwell = if (has('S')) word('S') else if (has('P')) word('P') / 1000 else 0.0
                if (dwell > 0) elapsed += dwell
            }
            0, 1, 2, 3, 92 -> move(code)
            17, 94 -> Unit
            54 -> if (low.any { it.isFinite() }) geometryValid = false
            else -> geometryValid = false // Unsupported coordinate transforms, probes or motion modes.
        }
    }

    private fun laserPower() {
        val percent = if (has('P')) word('P') else if (has('S')) word('S') * 100 / 255 else return
        if (percent in 0.0..100.0) peakPower = max(peakPower, percent)
    }

    private fun include(i: Int, value: Double) {
        low[i] = min(low[i], value)
        high[i] = max(high[i], value)
    }

    private fun move(code: Int) {
        if (code == 1) laserPower()
        var deltaE = 0.0
        if (has('E')) {
            val e = word('E') * unit
            deltaE = if (relativeE) e else e - extrusion
            extrusion = if (code == 92 || !relativeE) e else extrusion + e
            if (code <= 1 && tool in longest.indices && deltaE < 0 && deltaE > -8)
                longest[tool] = max(longest[tool], round(-deltaE * 1e6) / 1e6)
        }
        if (parked && (has('X') || has('Y') || has('Z') || has('B') || code in 2..3)) geometryValid = false
        if (!geometryValid) return
        if (code == 92) {
            for (i in position.indices) if (has("XYZB"[i])) {
                val value = word("XYZB"[i]) * if (i == 3) 1.0 else unit
                if (!low[i].isFinite()) position[i] = value
                offset[i] = position[i] - value
            }
            return
        }
        if (has('F')) feed = word('F') * unit
        val x = position[0]
        val y = position[1]
        val z = position[2]
        for (i in position.indices) {
            val axis = "XYZB"[i]
            if (!has(axis)) continue
            val v = word(axis) * if (axis == 'B') 1.0 else unit
            if (relative || code == 2 || code == 3) include(i, position[i])
            position[i] = (if (relative) position[i] else offset[i]) + v
            include(i, position[i])
        }
        // Degrees do not translate to travel time without rotary feed semantics.
        if (has('B')) elapsed = Double.NaN
        val xy = if (code <= 1) hypot(position[0] - x, position[1] - y) else arcLength(x, y, code == 2)
        val distance = hypot(xy, position[2] - z)
        if (feed > 0) {
            val length = if (distance == 0.0 && deltaE.isFinite()) abs(deltaE) else distance
            elapsed += length * 60 / feed
        }
    }

    /** XY arcs with relative center offsets. Include extrema that lie on the swept interval. */
    private fun arcLength(x: Double, y: Double, clockwise: Boolean): Double {
        val cx = x + if (has('I')) word('I') * unit else 0.0
        val cy = y + if (has('J')) word('J') * unit else 0.0
        val radius = hypot(x - cx, y - cy)
        val endX = position[0]
        val endY = position[1]
        if (has('R') || has('P') || radius == 0.0 || abs(hypot(endX - cx, endY - cy) - radius) > 0.01) {
            geometryValid = false
            return 0.0
        }
        include(0, x); include(1, y)
        val start = atan2(y - cy, x - cx)
        fun sweep(angle: Double) = ((if (clockwise) start - angle else angle - start) + 2 * PI) % (2 * PI)
        val angle = if (x == endX && y == endY) 2 * PI else sweep(atan2(endY - cy, endX - cx))
        for (i in 0..3) {
            val a = i * PI / 2
            if (sweep(a) <= angle) {
                include(0, cx + radius * cos(a))
                include(1, cy + radius * sin(a))
            }
        }
        return radius * angle
    }
}
