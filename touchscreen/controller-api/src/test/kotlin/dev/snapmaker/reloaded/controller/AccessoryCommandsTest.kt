package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.ProtocolException
import org.junit.Assert.*
import org.junit.Test

class AccessoryCommandsTest {
    @Test fun accessoryWorkTypeOrderAndDelayEncodingDoNotUseJobEnums() {
        assertArrayEquals(byteArrayOf(7, 1, 1), EnclosureCommands.doorDetection(7, AccessoryWorkType.LASER, true).payload)
        assertArrayEquals(byteArrayOf(8, 2, 0x2c, 1), PurifierCommands.automaticStopDelay(8, AccessoryWorkType.CNC, 300).payload)
        assertEquals(300, PurifierCommands.readAutomaticStopDelay(8, AccessoryWorkType.CNC).decodeResponse(byteArrayOf(0, 0x2c, 1)).value)
        assertEquals(false, PurifierCommands.readAutomaticStart(8, AccessoryWorkType.FDM).decodeResponse(byteArrayOf(0, 0)).value)
        assertThrows(ProtocolException::class.java) { PurifierCommands.readAutomaticStart(8, AccessoryWorkType.FDM).decodeResponse(byteArrayOf(0, 2)) }
    }

    @Test fun cncRpmUsesFourBytesAndCalibrationHasNoModuleKey() {
        assertArrayEquals(byteArrayOf(15, 0xe0.toByte(), 0x2e, 0, 0), CncCommands.rpm(15, 12000).payload)
        assertArrayEquals(byteArrayOf(2), CncCommands.enterCalibration(CncCalibrationMode.CUSTOM_TOOL_SETTING).payload)
        assertThrows(IllegalArgumentException::class.java) { CncCommands.rpm(15, 65536) }
        assertThrows(IllegalArgumentException::class.java) { EnclosureCommands.light(7, 101) }
    }
}
