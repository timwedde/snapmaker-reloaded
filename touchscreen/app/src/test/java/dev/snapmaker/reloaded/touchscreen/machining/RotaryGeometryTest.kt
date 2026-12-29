package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.controller.MotionAxis.*
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.machining.RotaryContact.*
import org.junit.Assert.*
import org.junit.Test

class RotaryGeometryTest {
    private val dimensions = MachineDimensions((0..2).map { AxisValue(it, 400.0) }, emptyMap())
    private val geometry = RotaryGeometry(40.0, 100.0, 3.175, 50.0)
    private val contact = CoordinateInfo(true, 1, true,
        listOf(21.588, 50.0, -45.0, 0.0, 0.0).mapIndexed(::AxisValue),
        listOf(-200.0, -100.0, -200.0, 0.0, -10.0).mapIndexed(::AxisValue))

    @Test fun secondApproachLiftsBeforeHalfTurnAndRestoresContactHeight() {
        val legs = geometry.approach(X2, dimensions, contact)
        assertEquals(Z, legs.first().single().axis)
        assertEquals(190.0, legs.first().single().position.units, 0.0)
        assertEquals(listOf(X, B), legs[1].map { it.axis })
        assertEquals(listOf(48.175, 170.0), legs[1].map { it.position.units })
        assertEquals(-45.0, legs.last().single().position.units, 0.0)
    }

    @Test fun originUsesMachineContactsAndCompensatesRadii() {
        assertEquals(21.588, geometry.origin(X2, contact, 178.412).position.units, 0.0)
        assertEquals(-1.587, geometry.origin(Y_END, contact, null).position.units, 0.0)
        assertEquals(20.0, geometry.origin(Z_TOP, contact, null).position.units, 0.0)
        assertEquals(0.0, geometry.origin(B_ANGLE, contact, null).position.units, 0.0)
        assertThrows(IllegalArgumentException::class.java) { geometry.origin(X2, contact, 222.0) }
    }

    @Test fun invalidStockOrMissingWorkFramePreventsApproach() {
        for (invalid in listOf(geometry.copy(length = 230.0), geometry.copy(diameter = 200.0),
                geometry.copy(tool = Double.NaN), geometry.copy(shank = 0.0))) {
            assertThrows(IllegalArgumentException::class.java) { invalid.approach(X1, dimensions, contact) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            geometry.approach(X1, dimensions, contact.copy(coordinateSystem = 0))
        }
    }
}
