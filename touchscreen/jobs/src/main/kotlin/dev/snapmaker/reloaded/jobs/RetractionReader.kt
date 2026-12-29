package dev.snapmaker.reloaded.jobs

import kotlin.math.round

/** Infer ordinary retracts in a single pass. Tool changes may rebase E without moving filament. */
internal class RetractionReader {
    private val line = CharArray(96) // MAX_CMD_SIZE
    private var length = 0
    private var comment = false
    private var relative = false
    private var tool = 0
    private var position = 0.0
    private val longest = DoubleArray(2)

    fun distance(index: Int): Double? = longest[index].takeIf { it > 0 }

    fun accept(byte: Byte) {
        if (comment) return
        val ch = byte.toInt().toChar()
        if (ch == ';' || ch == '*' || ch == '(') comment = true
        else if (length < line.size && ch > ' ') line[length++] = ch.uppercaseChar()
    }

    fun finish() {
        val end = length
        comment = false
        length = 0
        if (end < 2 || end == line.size) return
        var i = 0
        if (line[i] == 'N') {
            i++
            while (i < end && line[i].isDigit()) i++
            if (i == end) return
        }
        val command = line[i++]
        if (i == end || !line[i].isDigit()) return
        var code = 0
        while (i < end && line[i].isDigit()) {
            code = code * 10 + (line[i++] - '0')
            if (code > 999) return
        }
        if (i < end && line[i] == '.') return
        when (command) {
            'T' -> if (code != tool) {
                tool = code
                position = Double.NaN
            }
            'M' -> when (code) {
                82 -> relative = false
                83 -> relative = true
            }
            'G' -> when (code) {
                90 -> relative = false
                91 -> relative = true
                0, 1, 2, 3, 92 -> {
                    while (i < end && line[i] != 'E') i++
                    if (i == end) return
                    val start = ++i
                    while (i < end && !line[i].isLetter()) i++
                    val e = line.concatToString(start, i).toDoubleOrNull()?.takeIf { it.isFinite() } ?: return
                    val delta = if (relative) e else e - position
                    position = if (code == 92 || !relative) e else position + e
                    // Track arcs and G92 as baselines only. Stock excludes unload moves of 8 mm or more.
                    if (code <= 1 && tool in longest.indices && delta < 0 && delta > -8) {
                        longest[tool] = maxOf(longest[tool], round(-delta * 1e6) / 1e6)
                    }
                }
            }
        }
    }
}
