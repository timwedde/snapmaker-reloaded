package dev.snapmaker.reloaded.touchscreen

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.protocol.AxisValue
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h800dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StockJogPadTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun changingPagesKeepsTheStepRowAndUsesSignedRotaryDegrees() {
        val coordinates = CoordinateInfo(true, 1, true,
            listOf(25.0, 0.0, 0.0, 0.0, 45.0).mapIndexed(::AxisValue),
            (0..4).map { AxisValue(it, 0.0) })
        val moves = mutableListOf<Triple<MotionAxis, Int, Int>>()
        compose.setContent {
            var step by remember { mutableIntStateOf(1000) }
            ArtisanTheme {
                StockJogPad(coordinates, true, step, { step = it }, rotary = true) { axis, distance, target ->
                    moves += Triple(axis, distance.milliunits, target.milliunits)
                }
            }
        }
        compose.clickStock("0.1 mm")
        compose.onNodeWithContentDescription("X +").performClick()
        compose.clickStock("B")
        compose.onNodeWithText("• 0.2°").assertIsSelected()
        compose.onNodeWithContentDescription("B +").performClick()
        compose.clickStock("90°")
        compose.onNodeWithContentDescription("B −").performClick()
        compose.clickStock("XYZ")
        compose.onNodeWithText("• 100 mm").assertIsSelected()
        compose.runOnIdle {
            assertEquals(listOf(Triple(MotionAxis.X, 100, 25100), Triple(MotionAxis.B, 200, 45200),
                Triple(MotionAxis.B, -90000, -45000)), moves)
        }
    }
}
