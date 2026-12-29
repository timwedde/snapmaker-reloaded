package dev.snapmaker.reloaded.touchscreen.machining

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CameraPerspectiveTest {
    @Test fun mapsTrapezoidToMachineAndRendersUprightWithoutMirroring() {
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        val photo = CameraPhoto(bitmap, cameraCorners(380.0, 320.0), "test")
        val points = listOf(CameraPoint(100, 100), CameraPoint(300, 100),
            CameraPoint(350, 300), CameraPoint(50, 300))
        val colors = listOf(Color.RED, Color.BLUE, Color.GREEN, Color.YELLOW)
        val canvas = Canvas(bitmap)
        for ((p, color) in points.zip(colors)) {
            canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), 6f, Paint().apply { this.color = color })
        }
        val mapping = requireNotNull(photo.calibration(points))
        // Diagonal intersection of the trapezoid must map to the centre, not the centroid.
        val center = floatArrayOf(200f, 180f)
        mapping.mapPoints(center)
        assertArrayEquals(floatArrayOf(190f, 160f), center, .001f)
        val preview = photo.correctedPreview(mapping)
        assertEquals(colors, listOf(preview.getPixel(50, 50), preview.getPixel(550, 50),
            preview.getPixel(550, 550), preview.getPixel(50, 550)))
        assertNull(photo.calibration(points.reversed()))
    }
}
