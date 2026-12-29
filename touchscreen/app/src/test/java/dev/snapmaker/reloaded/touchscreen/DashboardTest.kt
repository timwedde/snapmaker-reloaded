package dev.snapmaker.reloaded.touchscreen

import androidx.compose.runtime.mutableStateOf
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.snapmaker.reloaded.machine.*
import dev.snapmaker.reloaded.protocol.*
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
class DashboardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun connectionRequiresExplicitConfirmationAndCanBeCancelled() {
        var connects = 0
        compose.setContent { ArtisanTheme { Dashboard(DashboardState(), { connects++ }, {}) } }
        compose.onNodeWithText("Connect").performClick()
        compose.runOnIdle { assertEquals(0, connects) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(0, connects) }
        compose.onNodeWithText("Connect").performClick()
        compose.onAllNodesWithText("Connect").onLast().performClick()
        compose.runOnIdle { assertEquals(1, connects) }
    }

    @Test fun connectedReadingsAreReplacedByErrorWithoutStaleValues() {
        val state = mutableStateOf(DashboardState(ConnectionState.CONNECTED, exampleSnapshot()))
        compose.setContent { ArtisanTheme { Dashboard(state.value, {}, {}) } }
        compose.onNodeWithText("42.50").assertExists()
        compose.onNodeWithText("200.50 / 210.00 °C").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { state.value = DashboardState(ConnectionState.ERROR, error = "Controller disconnected") }
        compose.onNodeWithText("42.50").assertDoesNotExist()
        compose.onNodeWithText("200.50 / 210.00 °C").assertDoesNotExist()
        compose.onNodeWithText("Controller disconnected").assertExists()
    }

    private fun exampleSnapshot() = DashboardSnapshot(
        ProductInfo(3, 1, 123, "2.8.0", "LOCAL TEST FIXTURE"),
        listOf(ModuleInfo(7, 13, 0, 2, 1, 1, "2.8.0"), ModuleInfo(8, 515, 0, 2, 2, 1, "2.8.0")),
        CoordinateInfo(true, 0, false, listOf(AxisValue(0, 42.5), AxisValue(1, 100.0), AxisValue(2, 12.25)), emptyList()),
        listOf(FdmStatus(7, 2, 0, listOf(ExtruderInfo(0, 0, 0, 0, 0, 0.4, 200.5, 210.0)), emptyList())),
        listOf(BedStatus(8, listOf(BedZone(0, 60.5, 60)), 0)),
    )
}
