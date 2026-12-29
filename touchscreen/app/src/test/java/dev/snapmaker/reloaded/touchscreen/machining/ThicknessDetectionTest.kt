package dev.snapmaker.reloaded.touchscreen.machining

import org.junit.Assert.*
import org.junit.Test

class ThicknessDetectionTest {
    @Test fun requiresOneCompactSpotAndMeasuresFromImageCenter() {
        val pixels = IntArray(100 * 20) { 4 }
        assertNull(thicknessSpot(100, pixels))
        pixels[220] = 170
        pixels[221] = 170
        pixels[713] = 180 // isolated noise
        assertEquals(29.5, thicknessSpot(100, pixels)!!, 1e-6)
        pixels[813] = 180
        assertNull(thicknessSpot(100, pixels))
    }

    @Test fun checksIndependentTenMillimeterReadingAndRejectsDegenerateCalibration() {
        val reference = ThicknessReference(60.0, 80.0)
        assertTrue(reference.verified(60.1))
        assertFalse(reference.verified(60.5))
        assertEquals(30.0, reference.millimeters(80.0), 1e-6)
        assertThrows(IllegalArgumentException::class.java) { ThicknessReference(60.0, 60.0).verified(60.0) }
    }
}
