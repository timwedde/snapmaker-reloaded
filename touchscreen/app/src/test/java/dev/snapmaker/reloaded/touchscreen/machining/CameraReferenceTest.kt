package dev.snapmaker.reloaded.touchscreen.machining

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraReferenceTest {
    @Test fun pairsClockwisePixelsWithCenteredMachineCornersWithInvertedY() {
        assertEquals(listOf(CameraPoint(150, 230), CameraPoint(250, 230),
            CameraPoint(250, 130), CameraPoint(150, 130)), cameraCorners(400.0, 360.0))
        val points = listOf(CameraPoint(10, 20), CameraPoint(95, 10), CameraPoint(88, 85), CameraPoint(18, 90))
        assertTrue(points.validCameraPoints(100, 100))
        assertFalse(points.validCameraPoints(95, 100))
        assertFalse(points.reversed().validCameraPoints(100, 100))
        assertFalse((points.take(3) + points.first()).validCameraPoints(100, 100))
        assertFalse(listOf(points[0], points[2], points[1], points[3]).validCameraPoints(100, 100))
    }
}
