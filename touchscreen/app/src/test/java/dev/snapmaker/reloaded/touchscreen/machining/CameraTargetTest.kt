package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.jobs.JobMetadataReader
import dev.snapmaker.reloaded.protocol.AxisValue
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class CameraTargetTest {
    @Test fun offsetWorkFrameKeepsTheTargetCenteredAndRapidMovesUnpowered() {
        val x = 33.25
        val y = -24.125
        fun axes(a: Double, b: Double) = listOf(a, b, 0.0, 0.0, 0.0).mapIndexed(::AxisValue)
        val center = CoordinateInfo(true, 1, true, axes(x, y), axes(x - 200, y - 200))
        val code = cameraTarget(center)
        val metadata = JobMetadataReader.read(code.byteInputStream())
        assertEquals(x - 50..x + 50, metadata.xBounds)
        assertEquals(y - 50..y + 50, metadata.yBounds)
        var powered = false
        var px = x
        var py = y
        val edges = mutableSetOf<Pair<Double, Double>>()
        for (line in code.lineSequence()) {
            val words = line.split(' ')
            when (words.first()) {
                "M3" -> powered = true
                "M5" -> powered = false
                "G0", "G1" -> {
                    assertEquals(words.first() == "G1", powered)
                    val nx = words[1].drop(1).toDouble()
                    val ny = words[2].drop(1).toDouble()
                    if (powered) {
                        assertTrue(px == nx || py == ny)
                        assertEquals(90.0, abs(nx - px) + abs(ny - py), 0.001)
                        edges += ((nx + px) / 2 - x) to ((ny + py) / 2 - y)
                    }
                    px = nx
                    py = ny
                }
            }
        }
        assertFalse(powered)
        assertEquals(x to y, px to py)
        assertEquals(setOf(0.0 to 50.0, 0.0 to -50.0, 50.0 to 0.0, -50.0 to 0.0), edges)
    }
}
