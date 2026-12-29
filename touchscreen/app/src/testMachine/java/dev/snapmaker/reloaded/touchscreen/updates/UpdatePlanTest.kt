package dev.snapmaker.reloaded.touchscreen.updates

import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.touchscreen.updates.UpdateComponent.*
import org.junit.Assert.*
import org.junit.Test

class UpdatePlanTest {
    private val asset = ReleaseAsset("unused", 1, "0".repeat(64))
    private val release = ReleaseInfo("v1.2.0", "", "1.2.0", 60, "V2.10.0", asset, asset, asset)
    private val target = ProductInfo(3, 1, 123, "V2.9.9-1231", "")

    @Test fun eligibilityIsIndependentAndNeverOffersAReflashOrDowngrade() {
        assertEquals(setOf(TOUCHSCREEN, CONTROLLER), release.available(59, target))
        assertEquals(setOf(CONTROLLER), release.available(60, target))
        assertEquals(setOf(TOUCHSCREEN), release.available(59, target.copy(firmwareVersion = "V2.10.0-1231")))
        assertTrue(release.available(61, target.copy(firmwareVersion = "V3.0.0")).isEmpty())
        assertTrue(release.available(61, target.copy(firmwareVersion = "V1.0.0-boot", hardwareVersion = 255)).isEmpty())
        assertTrue(release.available(61, target.copy(model = 4)).isEmpty())
        assertTrue(release.available(61, target.copy(firmwareVersion = "unknown")).isEmpty())
        assertTrue(release.copy(localComponents = setOf(TOUCHSCREEN)).available(60, target).isEmpty())
    }
}
