package dev.snapmaker.reloaded.touchscreen

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.snapmaker.reloaded.touchscreen.settings.AndroidSettingsOwner
import dev.snapmaker.reloaded.touchscreen.settings.MachineName
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h800dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtisanWelcomeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun nameIsSavedOnlyOnDone() {
        val settings = AndroidSettingsOwner(compose.activity)
        settings.setMachineName("Bench")
        compose.setContent { ArtisanTheme { ArtisanWelcome(settings) { error("Premature handoff") } } }
        compose.clickStock("Start")
        compose.clickStock("Bench")
        compose.clickStock("a")
        compose.clickStock("Cancel")
        assertEquals("Bench", MachineName.read(compose.activity))
        compose.clickStock("Bench")
        compose.clickStock("b")
        compose.clickStock("Done")
        compose.waitForIdle()
        assertEquals("Benchb", MachineName.read(compose.activity))
    }

    @Test fun skippingWifiRequiresConfirmationBeforeGuide() {
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val settings = AndroidSettingsOwner(compose.activity)
        val handoffs = mutableListOf<Boolean>()
        compose.setContent { ArtisanTheme { ArtisanWelcome(settings) { handoffs.add(it) } } }
        compose.clickStock("Start")
        compose.clickStock("Next")
        compose.clickStock("Skip")
        compose.clickStock("Cancel")
        compose.runOnIdle { assertEquals(emptyList<Boolean>(), handoffs) }
        compose.clickStock("Skip")
        compose.clickStock("Yes")
        compose.runOnIdle { assertEquals(listOf(true), handoffs) }
    }
}
