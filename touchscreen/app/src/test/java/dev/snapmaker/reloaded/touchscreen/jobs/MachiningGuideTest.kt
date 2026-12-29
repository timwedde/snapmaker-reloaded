package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.jobs.JobMetadata
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI

class MachiningGuideTest {
    @Test fun rotaryPreviewUsesSignedSurfaceTravelAndNeverSubstitutesFlatBounds() {
        val file = JobMetadata(isRotate = true, diameterMm = 20.0, xBounds = 0.0..0.0,
            yBounds = -8.0..15.0, bBounds = -180.0..360.0)
        val drawing = requireNotNull(file.boundaryPreview())
        assertEquals(-10 * PI, drawing.horizontal.start, 1e-8)
        assertEquals(20 * PI, drawing.horizontal.endInclusive, 1e-8)
        assertEquals(file.yBounds, drawing.y)
        val path = checkNotNull(file.boundaryPath())
        assertEquals(listOf(0.0, 360.0, 360.0, 0.0, 0.0, 0.0), path.map { it.first().position.units })
        assertEquals(listOf(-8.0, -8.0, 15.0, 15.0, -8.0, 0.0), path.map { it.last().position.units })
        val estimated = file.copy(bBounds = null, inferredBounds = mapOf('B' to file.bBounds!!))
        assertEquals(drawing, estimated.boundaryPreview())
        assertNull(estimated.boundaryPath())
        assertNull(file.copy(bBounds = null).boundaryPath())
        assertNull(file.copy(bBounds = null).boundaryPreview())
        assertNull(file.copy(diameterMm = 0.0).boundaryPreview())
        assertNull(file.copy(yBounds = null).boundaryPreview())
        assertEquals(file.xBounds, file.copy(isRotate = false).boundaryPreview()?.horizontal)
    }
}
