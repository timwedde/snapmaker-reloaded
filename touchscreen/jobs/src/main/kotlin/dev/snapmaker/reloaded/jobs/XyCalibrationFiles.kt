package dev.snapmaker.reloaded.jobs

import dev.snapmaker.reloaded.jobs.XyPattern.Point
import dev.snapmaker.reloaded.jobs.XyPattern.Stroke
import java.nio.file.Path
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.min

/** Generate once before admission. Recovery uses the journaled bytes, never a regenerated job. */
object XyCalibrationFiles {
    fun prepareCalibration(left: Double, right: Double, directory: Path, checkCancelled: () -> Unit = {}): JobArtifact {
        val rulers = XyPattern.rulers(left, right)
        val pair = "0${(left * 10).toInt()}_0${(right * 10).toInt()}"
        val writer = Writer(left, right, 2, checkCancelled)
        // The workflow has homed and verified both nozzle and bed targets before starting.
        for (tool in 0..1) {
            val diameter = if (tool == 0) left else right
            writer.layer(tool, min(0.2, diameter * 0.6))
            writer.print(tool, diameter, rulers)
        }
        return writer.finish(directory, "calibrationXY_$pair.gcode")
    }

    fun prepareVerification(left: Double, right: Double, leftC: Int, rightC: Int, bedC: Int,
                            directory: Path, checkCancelled: () -> Unit = {}): JobArtifact {
        require(left == 0.4 && right == 0.4)
        require(leftC in 170..300 && rightC in 170..300 && bedC in 0..80)
        val writer = Writer(left, right, 6, checkCancelled)
        writer.heat(leftC, rightC, bedC)
        val frames = XyPattern.frames()
        repeat(6) { layer ->
            writer.layer(layer, 0.2)
            // Continue with the previous layer's last nozzle to avoid an extra tool change.
            writer.print(layer % 2, left, frames)
            writer.print(1 - layer % 2, right, frames)
        }
        return writer.finish(directory, "calibrationXY.gcode")
    }

    private class Writer(left: Double, right: Double, layers: Int, val checkCancelled: () -> Unit) {
        private val code = StringBuilder()
        private val fmt = DecimalFormat("0.#####", DecimalFormatSymbols(Locale.ROOT))
        private var tool = -1
        private var height = 0.0
        private var z = 0.0
        private var primeY = 126.0

        init {
            checkCancelled()
            code.appendLine(";header_type: 3dp")
            code.appendLine(";machine: A400")
            code.appendLine(";tool_head: dualExtruderToolheadForSM2")
            code.appendLine(";Extruder 0 Nozzle Size: $left")
            code.appendLine(";Extruder 1 Nozzle Size: $right")
            code.appendLine(";layer_count: $layers")
            code.appendLine("G90")
            code.appendLine("G1 Z5 F600")
        }

        fun heat(left: Int, right: Int, bed: Int) {
            code.appendLine("M140 S$bed")
            if (bed > 0) code.appendLine("M190 S$bed")
            code.appendLine("M104 T0 S$left")
            code.appendLine("M104 T1 S$right")
            code.appendLine("M109 T0 S$left")
            code.appendLine("M109 T1 S$right")
        }

        fun layer(index: Int, thickness: Double) {
            z += thickness
            height = thickness
            code.appendLine(";LAYER:$index")
        }

        fun print(next: Int, diameter: Double, strokes: List<Stroke>) {
            if (next != tool) {
                if (tool != -1) code.appendLine("G1 Z5 F600")
                tool = next
                code.appendLine("M400")
                code.appendLine("T$tool")
                code.appendLine("M83")
                code.appendLine("G92 E0")
                // A fresh two-pass strip on the bed per tool change, outside both models.
                val width = diameter * 1.1
                val thickness = min(0.2, diameter * 0.6)
                code.appendLine(";TYPE:PRIME")
                stroke(Stroke(tool, width, listOf(Point(142.0, primeY), Point(258.0, primeY),
                    Point(258.0, primeY + width), Point(142.0, primeY + width))), thickness, thickness, false)
                primeY += 3.0
            }
            code.appendLine(";TYPE:MODEL")
            for (path in strokes) if (path.tool == tool) stroke(path, z, height, true)
        }

        private fun stroke(path: Stroke, level: Double, thickness: Double, recover: Boolean) {
            checkCancelled()
            val first = path.points.first()
            code.appendLine("G1 Z${fmt.format(z + 1)} F600")
            code.appendLine("G0 X${fmt.format(first.x)} Y${fmt.format(first.y)} F6000")
            code.appendLine("G1 Z${fmt.format(level)} F600")
            if (recover) code.appendLine("G1 E0.8 F1200")
            val ratio = path.width * thickness / (PI * 0.875 * 0.875)
            var previous = first
            for (point in path.points.drop(1)) {
                val length = hypot(point.x - previous.x, point.y - previous.y)
                val amount = fmt.format(length * ratio)
                code.appendLine("G1 X${fmt.format(point.x)} Y${fmt.format(point.y)} E$amount F1200")
                previous = point
            }
            code.appendLine("G1 E-0.8 F1200")
        }

        fun finish(directory: Path, name: String): JobArtifact {
            code.appendLine("G1 Z5 F600")
            code.appendLine("M400")
            code.appendLine("M104 T0 S0")
            code.appendLine("M104 T1 S0")
            code.appendLine("M140 S0")
            code.appendLine("M107")
            code.appendLine("M82")
            code.appendLine("G92 E0")
            return JobArtifact.import(code.toString().byteInputStream(), directory, name, checkCancelled = checkCancelled)
        }
    }
}
