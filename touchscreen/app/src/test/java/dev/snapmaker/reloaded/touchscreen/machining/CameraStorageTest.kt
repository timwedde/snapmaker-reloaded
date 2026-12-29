package dev.snapmaker.reloaded.touchscreen.machining

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CameraStorageTest {
    @Test fun onlyReusesReferenceForMatchingGeometryAndValidPixels() {
        val corners = cameraCorners(400.0, 400.0)
        val points = listOf(CameraPoint(30, 20), CameraPoint(90, 22), CameraPoint(92, 83), CameraPoint(29, 85))
        val value = cameraReference(points, corners)
        assertEquals(points, readCameraReference(value, corners, 120, 100))
        assertNull(readCameraReference(value, cameraCorners(400.0, 350.0), 120, 100))
        assertNull(readCameraReference(value, corners, 80, 100))
        assertNull(readCameraReference(value.dropLast(1), corners, 120, 100))
    }
}
