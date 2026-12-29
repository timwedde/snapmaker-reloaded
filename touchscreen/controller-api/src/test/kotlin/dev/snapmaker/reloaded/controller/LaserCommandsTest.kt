package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.ProtocolException
import org.junit.Assert.*
import org.junit.Test

class LaserCommandsTest {
    @Test fun laserSettingsPreserveThousandthsAndControllerStorageLimits() {
        assertArrayEquals(byteArrayOf(9, 0x40, 0x1f, 0, 0), LaserCommands.power(9, FixedPoint(8000)).payload)
        assertArrayEquals(byteArrayOf(9, 1), LaserCommands.softwareLock(9, true).payload)
        assertThrows(IllegalArgumentException::class.java) { LaserCommands.focalLength(9, FixedPoint(65536)) }
        assertThrows(IllegalArgumentException::class.java) { LaserCommands.weakPower(9, FixedPoint(100)) }
        assertThrows(IllegalArgumentException::class.java) { LaserCommands.crosslightOffset(9, FixedPoint(50001), FixedPoint(0)) }
    }

    @Test fun failedReadsDiscardCachedValuesButAcceptDocumentedFailurePayloads() {
        assertNull(LaserCommands.readCrosslight(9).decodeResponse(byteArrayOf(1, -1)).value)
        assertNull(LaserCommands.readCrosslight(9).decodeResponse(byteArrayOf(1)).value)
        assertThrows(ProtocolException::class.java) { LaserCommands.readCrosslight(9).decodeResponse(byteArrayOf(0, -1)) }
        val cached = byteArrayOf(1, -24, 3, 0, 0, 0, 0, 0, 0)
        assertNull(LaserCommands.readCrosslightOffset(9).decodeResponse(cached).value)
        val fresh = cached.copyOf().also { it[0] = 0 }
        assertEquals(1.0, LaserCommands.readCrosslightOffset(9).decodeResponse(fresh).value!!.xMm, 0.0)
        assertThrows(ProtocolException::class.java) { LaserCommands.readCrosslightOffset(9).decodeResponse(fresh.copyOf(8)) }
    }
}
