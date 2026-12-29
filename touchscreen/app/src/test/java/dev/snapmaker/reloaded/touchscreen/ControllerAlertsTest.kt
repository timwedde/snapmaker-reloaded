package dev.snapmaker.reloaded.touchscreen

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobState
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.MachineFault
import dev.snapmaker.reloaded.touchscreen.jobs.JobIssueNotice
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
class ControllerAlertsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun acknowledgementDoesNotHideAnotherModuleOrSuppressRecurrenceAfterClear() {
        val nozzle = MachineFault(1, 13, 1)
        val bed = MachineFault(1, 515, 1)
        val active = mutableStateOf(listOf(MachineFault(0, 13, 11), nozzle, bed))
        compose.setContent { ArtisanTheme { ControllerAlerts(FaultObservation(active.value, listOf(10))) } }
        compose.onNodeWithText("13-1", substring = true).assertIsDisplayed()
        compose.clickStock("Confirm")
        compose.onNodeWithText("515-1", substring = true).assertIsDisplayed()
        compose.runOnIdle { active.value = listOf(nozzle) }
        compose.onNodeWithText("Confirm").assertDoesNotExist()
        compose.runOnIdle { active.value = emptyList() }
        compose.waitForIdle()
        compose.runOnIdle { active.value = listOf(nozzle) }
        compose.onNodeWithText("13-1", substring = true).assertIsDisplayed()
    }

    @Test fun flameNeedsExplicitConfirmationAndCannotBeAcknowledgedAway() {
        val active = mutableStateOf(FaultObservation(listOf(MachineFault(1, 23, 6)), listOf(12)))
        val requests = mutableListOf<FaultObservation>()
        compose.setContent {
            ArtisanTheme { ControllerAlerts(active.value, FlameRecovery(FlameRestart.READY, { requests.add(it) }, {})) }
        }
        compose.onNodeWithText("Confirm").assertDoesNotExist()
        compose.clickStock("Restart controller")
        compose.clickStock("Cancel")
        compose.clickStock("Restart controller")
        compose.runOnIdle { active.value = FaultObservation(listOf(MachineFault(1, 19, 6)), listOf(12)) }
        compose.onNodeWithText("Area safe — restart").assertDoesNotExist()
        compose.clickStock("Restart controller")
        compose.runOnIdle { assertEquals(0, requests.size) }
        compose.clickStock("Area safe — restart")
        compose.runOnIdle { assertEquals(listOf(active.value), requests) }
        compose.onNodeWithText("19-6", substring = true).assertIsDisplayed()
    }

    @Test fun activeGuideTracksRestrictionsAndClosesWhenFaultClears() {
        val fault = MachineFault(1, 20, 3)
        val active = mutableStateOf(FaultObservation(listOf(fault), listOf(12)))
        compose.setContent { ArtisanTheme { ControllerAlerts(active.value) } }
        compose.clickStock("Troubleshooting")
        compose.onNodeWithText("Laser output", substring = true).assertExists()
        compose.runOnIdle { active.value = active.value.copy(restrictions = listOf(14, 33)) }
        compose.onNodeWithText("Laser output", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Unknown restriction", substring = true).assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("20-3", substring = true).assertIsDisplayed()
        compose.clickStock("Troubleshooting")
        compose.runOnIdle { active.value = FaultObservation(emptyList(), emptyList()) }
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
    }

    @Test fun changingInterruptionReplacesDismissedRefillAndRoutesStopOnlyOnTap() {
        val job = mutableStateOf(JobState(true, JobPhase.PAUSED,
            JobIdentity("part.gcode", WorkType.FDM, "", "", 1, 1), issueCode = 3))
        var stops = 0
        var refills = 0
        compose.setContent {
            ArtisanTheme { JobIssueNotice(job.value, null, true, { refills++ }, { stops++ }) }
        }
        compose.clickStock("Cancel")
        compose.runOnIdle { job.value = job.value.copy(resultCode = 227) }
        compose.onNodeWithText("Open filament refill").assertDoesNotExist()
        compose.clickStock("Dismiss")
        compose.clickStock("Enclosure door opened")
        compose.runOnIdle { assertEquals(0, stops) }
        compose.clickStock("Stop")
        compose.runOnIdle {
            assertEquals(1, stops)
            assertEquals(0, refills)
        }
    }
}
