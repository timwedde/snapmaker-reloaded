package dev.snapmaker.reloaded.jobs

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.math.*

class XyCalibrationFilesTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root.toPath()

    /** Replay the emitted motions. A stroke starts with a lifted travel and ends at retraction. */
    private data class Trace(val tool: Int, val z: Double, val points: MutableList<Pair<Double, Double>>)

    private fun replay(job: JobArtifact): List<Trace> {
        val model = mutableListOf<Trace>()
        var tool = -1
        var z = 0.0
        var relative = false
        var printing = false
        var trace: Trace? = null
        for (line in Files.readAllLines(job.directory.resolve("canonical.gcode"))) {
            val words = line.split(' ')
            val op = words.first()
            if (op == "M83") relative = true
            if (op == "M82") relative = false
            if (op == "T0" || op == "T1") {
                assertTrue(z >= 5)
                tool = op.last().digitToInt()
                printing = false
            }
            if (op != "G0" && op != "G1") continue
            val args = words.drop(1).associate { it.first() to it.drop(1).toDouble() }
            args['Z']?.let { z = it }
            if ('X' !in args) continue
            val point = args.getValue('X') to args.getValue('Y')
            assertTrue(point.first in 130.0..270.0 && point.second in 120.0..260.0)
            if (op == "G0") {
                assertTrue(z >= 1.0)
                trace = Trace(tool, z, mutableListOf(point))
                continue
            }
            val path = checkNotNull(trace)
            val (x, y) = path.points.last()
            val length = hypot(point.first - x, point.second - y)
            val volume = args.getValue('E') * PI * .875 * .875
            assertTrue(relative && z in .1..1.21 && volume / length in .02.. .22)
            if (path.points.size == 1) {
                if (printing) model.add(path.copy(z = z))
                printing = true
            }
            path.points.add(point)
        }
        assertFalse(relative)
        assertTrue(z >= 5)
        return model
    }

    @Test fun allOrderedPairsKeepTheSignedCorrectionCenteredOnBothAxes() {
        val sizes = listOf(.2, .4, .6, .8)
        for (left in sizes) for (right in sizes) {
            val job = XyCalibrationFiles.prepareCalibration(left, right, root.resolve("$left-$right"))
            val info = JobMetadataReader.read(job.directory.resolve("original.gcode"))
            assertEquals(left, info.nozzle0DiameterMm)
            assertEquals(right, info.nozzle1DiameterMm)
            val traces = replay(job)
            val pads = traces.filter { it.tool == 0 && it.points.any { p -> p.first in 130.0..240.0 && p.second > 202 || p.first in 240.0..251.0 } }
            val stripes = traces.filter { it.tool == 1 }
            assertEquals(42, pads.size)
            assertEquals(42, stripes.size)
            for (i in 0 until 42) {
                fun center(path: Trace): Double {
                    val positions = path.points.map { if (i < 21) it.first else it.second }
                    return (positions.min() + positions.max()) / 2
                }
                assertEquals((10 - i % 21) * .08, center(stripes[i]) - center(pads[i]), .00002)
                assertTrue(stripes[i].z > pads[i].z)
            }
        }
    }

    @Test fun verificationUsesSelectedHeatAndClosedNestedPerimetersOnBothTools() {
        val job = XyCalibrationFiles.prepareVerification(.4, .4, 225, 235, 75, root.resolve("frames"))
        val lines = Files.readAllLines(job.directory.resolve("canonical.gcode"))
        val beforePrinting = lines.takeWhile { !it.startsWith("G1 X") }
        assertTrue(beforePrinting.containsAll(listOf("M109 T0 S225", "M109 T1 S235", "M190 S75")))
        val layers = replay(job).groupBy { it.z }
        assertEquals(6, layers.size)
        for (layer in layers.values) {
            assertEquals(9, layer.count { it.tool == 0 })
            assertEquals(6, layer.count { it.tool == 1 })
            assertTrue(layer.all { it.points.size == 5 && it.points.first() == it.points.last() })
        }
    }

    @Test fun invalidPairsAndCancelledGenerationLeaveNoJob() {
        val dir = root.resolve("rejected")
        for (bad in listOf(.40001, .3, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { XyCalibrationFiles.prepareCalibration(bad, .4, dir) }
            assertThrows(IllegalArgumentException::class.java) { XyCalibrationFiles.prepareCalibration(.4, bad, dir) }
        }
        assertThrows(IllegalArgumentException::class.java) { XyCalibrationFiles.prepareVerification(.2, .4, 210, 210, 60, dir) }
        var count = 0
        assertThrows(InterruptedException::class.java) {
            XyCalibrationFiles.prepareCalibration(.4, .4, dir) { if (++count == 10) throw InterruptedException() }
        }
        assertFalse(Files.exists(dir))
    }
}
