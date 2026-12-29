package dev.snapmaker.reloaded.touchscreen.machining

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.protocol.ModuleInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CameraStorageTest {
    @Test fun calibrationAndCapturePositionBelongToOneInstalledCamera() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val head = ModuleInfo(1, 14, 0, 2, 123, 1, "1.0")
        val replacement = head.copy(serialNumber = 124)
        val points = listOf(CameraPoint(30, 20), CameraPoint(90, 22), CameraPoint(92, 83), CameraPoint(29, 85))
        val geometry = cameraReference(points, cameraCorners(400.0, 400.0))
        context.saveCameraGeometry(head, geometry)
        context.saveCameraVector(head, 250.0, 200.0, 300.0)
        assertEquals(geometry, context.cameraGeometry(head))
        assertNull(context.cameraGeometry(replacement))
        assertEquals(listOf(250.0, 200.0, 300.0), context.cameraVector(head))
        assertEquals(listOf(265.0, 205.0, 330.0), context.cameraVector(replacement))
    }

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
