package dev.snapmaker.reloaded.touchscreen.machining

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraDetectionTest {
    private val width = 600
    private val height = 800

    private fun target(points: List<CameraPoint>, edges: Int = 4): IntArray {
        val gray = IntArray(width * height) { 160 + it % width / 10 + it / width / 40 }
        for (i in 0 until edges) {
            val a = points[i]
            val b = points[(i + 1) % 4]
            val steps = maxOf(abs(b.x - a.x), abs(b.y - a.y))
            // The original calibration pattern leaves the last 10 mm of each side open.
            for (step in 0 until steps * 9 / 10) {
                val x = a.x + ((b.x - a.x) * step.toDouble() / steps).roundToInt()
                val y = a.y + ((b.y - a.y) * step.toDouble() / steps).roundToInt()
                gray[y * width + x] = 30
            }
        }
        return gray
    }

    private val square = listOf(CameraPoint(200, 300), CameraPoint(400, 300),
        CameraPoint(400, 500), CameraPoint(200, 500))

    @Test fun intersectsVerticalSidesAndOpenCorners() {
        assertEquals(square, detectCameraPoints(width, height, target(square)))
    }

    @Test fun recoversSkewedCornersUnderUnevenLightWithOutliers() {
        val expected = listOf(CameraPoint(202, 300), CameraPoint(403, 292),
            CameraPoint(414, 510), CameraPoint(190, 500))
        val image = target(expected)
        val noise = Random(23)
        repeat(200) { image[noise.nextInt(image.size)] = 20 }
        val actual = requireNotNull(detectCameraPoints(width, height, image))
        for ((a, b) in actual.zip(expected)) {
            assertTrue("$a vs $b", abs(a.x - b.x) <= 2 && abs(a.y - b.y) <= 2)
        }
    }

    @Test fun rejectsBlankNoiseAndIncompleteTargets() {
        assertNull(detectCameraPoints(width, height, IntArray(width * height) { 125 }))
        val random = Random(15)
        assertNull(detectCameraPoints(width, height, IntArray(width * height) { random.nextInt(256) }))
        assertNull(detectCameraPoints(width, height, target(square, edges = 3)))
    }
}
