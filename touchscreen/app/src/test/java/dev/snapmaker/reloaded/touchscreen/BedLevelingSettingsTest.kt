package dev.snapmaker.reloaded.touchscreen

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h800dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BedLevelingSettingsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun changingToolheadRetiresDualOnlySelectionAndPreventsAutomaticProbingOnSingleHead() {
        var headId by mutableStateOf<Int?>(13)
        var route: String? = null
        compose.setContent { ArtisanTheme {
            CalibrationMenu(headId, {}, { true }, { route = it }, BedLevelingSettings(), {},
                dev.snapmaker.reloaded.control.ZCalibrationProcedure.AUTOMATIC, {}, XyCalibrationSettings(), {})
        } }
        compose.clickStock("Z Offset Calibration")
        compose.runOnIdle { headId = 0 }
        compose.onNodeWithText("Z Offset Calibration").assertDoesNotExist()
        compose.onNodeWithContentDescription("Calibration Mode").performClick()
        compose.onNodeWithText("Auto Mode").assertDoesNotExist()
        compose.clickStock("Cancel")
        compose.clickStock("Start")
        compose.runOnIdle { assertEquals("manual", route); headId = null }
        compose.onNodeWithText("Start").assertDoesNotExist()
    }

    @Test fun cancelRetainsModeButDiscardsParameterDraftsAndConfirmPersistsClampedValues() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var current by mutableStateOf(BedLevelingSettings.read(context))
        var open by mutableStateOf(true)
        var confirmations = 0
        fun update(value: BedLevelingSettings) { value.save(context); current = value }
        compose.setContent { ArtisanTheme {
            if (open) BedLevelingSettingsDialog(current, allowAutomatic = true,
                changeMode = { update(current.copy(automatic = it)) },
                confirm = { grid, temperature -> confirmations++; update(current.copy(grid = grid, temperature = temperature)); open = false },
                dismiss = { open = false })
        } }
        fun grid(value: Int) {
            compose.onNodeWithContentDescription("Calibration Points").performClick()
            compose.onNode(hasText("$value × $value") and hasAnyAncestor(isPopup())).performClick()
        }
        fun temperature(value: String) {
            compose.onNodeWithContentDescription("Heated Bed Temp.").performClick()
            repeat(2) { compose.onNodeWithContentDescription("⌫").performClick() }
            value.forEach { compose.onNode(hasText(it.toString()) and SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button)).performClick() }
            compose.clickStock("Done")
        }
        grid(9)
        temperature("120")
        compose.onNodeWithContentDescription("Heated Bed Temp.").assertTextContains("80")
        compose.clickStock("Manual Mode")
        compose.clickStock("Cancel")
        compose.runOnIdle {
            assertEquals(0, confirmations)
            assertEquals(BedLevelingSettings(automatic = false), BedLevelingSettings.read(context))
            open = true
        }
        compose.clickStock("Auto Mode")
        grid(9)
        temperature("120")
        compose.clickStock("Confirm")
        compose.runOnIdle {
            assertEquals(1, confirmations)
            assertEquals(BedLevelingSettings(grid = 9, temperature = 80), BedLevelingSettings.read(context))
        }
    }
}
