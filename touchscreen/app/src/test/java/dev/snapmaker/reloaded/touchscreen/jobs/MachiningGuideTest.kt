package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.jobs.JobMetadata
import dev.snapmaker.reloaded.jobs.WorkType
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI

class MachiningGuideTest {
    @Test fun rotaryUsesFixedOriginModesAndSeparatesLaserFocus() {
        for (advanced in listOf(false, true)) {
            assertEquals(listOf("X", "Y", "Z", "B"), originGroups(WorkType.CNC, true, advanced))
            assertEquals(listOf("XYB"), originGroups(WorkType.LASER, true, advanced))
        }
        assertEquals(listOf("X", "Y"), originGroups(WorkType.LASER, false, true))
        assertEquals(listOf("XYZ"), originGroups(WorkType.CNC, false, false))
    }

    @Test fun focusChecksAreSpecificToTheHeadAndStock() {
        assertTrue(FocusMethod.AUTO in focusMethods(14, false))
        assertFalse(FocusMethod.AUTO in focusMethods(14, true))
        for (head in listOf(19, 20, 23)) {
            assertEquals(listOf(FocusMethod.THICKNESS, FocusMethod.LEVER), focusMethods(head, false))
            assertEquals(listOf(FocusMethod.DIAMETER, FocusMethod.TOUCH), focusMethods(head, true))
        }
        assertTrue(focusMethods(15, true).isEmpty())
    }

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
