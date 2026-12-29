package dev.snapmaker.reloaded.touchscreen.updates

import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.touchscreen.updates.UpdateComponent.*
import org.junit.Assert.*
import org.junit.Test

class UpdatePlanTest {
    private val asset = ReleaseAsset("unused", 1, "0".repeat(64))
    private val release = ReleaseInfo("v1.2.0", "", "1.2.0", 60, "V2.10.0", asset, asset, asset)
    private val target = ProductInfo(3, 1, 123, "V2.9.9-1231", "")

    @Test fun olderAndIdenticalUsbImagesAreExplicitRepairsOnly() {
        val installed = target.copy(firmwareVersion = "V3.2.2-1229")
        val usb = release.copy(controllerVersion = "V3.0.0", localComponents = setOf(CONTROLLER))
        assertTrue(usb.available(1, installed).isEmpty())
        assertEquals(RecoveryAction.ROLLBACK, recoveryAction(installed, usb.controllerVersion))
        assertEquals(RecoveryAction.REINSTALL, recoveryAction(installed, "V3.2.2"))
        assertNull(recoveryAction(installed.copy(model = 4), usb.controllerVersion))
        assertNull(recoveryAction(installed.copy(firmwareVersion = "unknown"), usb.controllerVersion))
    }

    @Test fun automaticRecoveryNeedsAnUnconsumedMatchingUpgradeAndBootloader() {
        val boot = target.copy(hardwareVersion = 255, firmwareVersion = "v1.0.0-boot")
        fun allowed(product: ProductInfo = boot, hash: String? = asset.sha256, from: String? = target.firmwareVersion) =
            release.canResumeUpgrade(product, target.serialNumber, hash, from, release.controllerVersion)
        assertTrue(allowed())
        assertFalse(allowed(target))
        assertFalse(allowed(boot.copy(serialNumber = 124)))
        assertFalse(allowed(hash = "1".repeat(64)))
        assertFalse(allowed(from = null))
        assertFalse(allowed(from = release.controllerVersion))
        assertFalse(allowed(from = "V3.2.2"))
    }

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
