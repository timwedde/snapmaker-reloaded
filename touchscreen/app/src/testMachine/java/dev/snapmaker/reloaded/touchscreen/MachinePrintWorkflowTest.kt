package dev.snapmaker.reloaded.touchscreen

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.control.ZCalibrationPhase
import dev.snapmaker.reloaded.control.AutoBedCalibrationPhase
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintService
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.file.Files

/** Actual machine-flavor Activity/service/UI; only the transport is a synthetic test peer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h800dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MachinePrintWorkflowTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private lateinit var service: ServiceController<MachinePrintServiceTest.TestPrintService>
    private val fixture = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            app.getSharedPreferences("welcome", 0).edit().putBoolean("complete", true).apply()
            service = Robolectric.buildService(MachinePrintServiceTest.TestPrintService::class.java).create()
            service.get().emergencyButtonPressed = false
            shadowOf(app).setComponentNameAndServiceForBindService(
                ComponentName(app, MachinePrintService::class.java), service.get().onBind(Intent()))
            val directory = app.filesDir.toPath().resolve("jobs/machine-test")
            Files.createDirectories(directory.parent)
            // Like Orca exports, this spans several controller pulls with no Lines header.
            val file = ";header_type: 3dp\n;TIME: 127\n" + "G1 X1\n".repeat(200)
            JobArtifact.import(file.byteInputStream(), directory, "part.gcode")
        }
        override fun after() { if (::service.isInitialized) service.destroyAndAwait(service.get().lifetime) }
    }
    @get:Rule val chain: RuleChain = RuleChain.outerRule(fixture).around(compose)

    private fun connectTool(head: Int, rotary: Boolean = false) {
        connectMachine()
        val machine = service.get()
        compose.runOnIdle { machine.disconnectMachine() }
        compose.waitUntil(10000) {
            compose.pumpUi()
            machine.connection.state.value.connection == dev.snapmaker.reloaded.machine.ConnectionState.DISCONNECTED
        }
        compose.runOnIdle {
            machine.headId = head
            machine.rotary = rotary
            machine.connectMachine()
        }
        connectMachine()
        compose.stockControl(filament = false)
        compose.waitUntil(10000) {
            compose.pumpUi()
            machine.machining.value?.idle == true
        }
        compose.onNodeWithText("Filament").assertDoesNotExist()
    }

    @Test fun cncControlAndRotarySetupFollowTheConnectedHead() {
        connectTool(15, rotary = true)
        compose.clickStock("CNC spindle")
        awaitText(compose.activity.getString(R.string.cnc_stop))
        compose.stockHome()
        compose.clickStock(compose.activity.getString(R.string.stock_home_tool))
        compose.clickStock("Rotary origin")
        awaitText(compose.activity.getString(R.string.mm_prepare))
        assertEquals(15, service.get().machining.value?.head?.deviceId)
    }

    @Test fun laserControlsAndSettingsUseTheSameHead() {
        connectTool(20)
        compose.clickStock("Laser")
        awaitText(compose.activity.getString(R.string.lsr_stop))
        compose.stockSettings()
        compose.clickStock("Maintenance")
        compose.clickStock("Laser parameters")
        awaitText(compose.activity.getString(R.string.lsr_platform))
        compose.waitUntil(10000) {
            compose.pumpUi()
            service.get().machining.value?.head?.deviceId == 20
        }
    }

    @Test fun moduleAssistantKeepsReplacementInstructionsAcrossRecreationAndOpensNewHeadSetup() {
        connectMachine()
        val machine = service.get()
        compose.runOnIdle { machine.disconnectMachine() }
        compose.waitUntil(10000) {
            compose.pumpUi()
            machine.connection.state.value.connection == dev.snapmaker.reloaded.machine.ConnectionState.DISCONNECTED
        }
        compose.runOnIdle {
            machine.coldHead = 0
            machine.connectMachine()
        }
        connectMachine()
        compose.stockSettings()
        compose.clickStock("Module Assistant")
        compose.clickStock("Replace Module")
        compose.clickStock("Unloaded")
        compose.clickStock("Start")
        compose.clickStock("Next")
        awaitText(compose.activity.getString(R.string.swap_protected))
        compose.activityRule.scenario.recreate()
        awaitText(compose.activity.getString(R.string.swap_protected))
        compose.runOnIdle {
            assertEquals(0x17, machine.latestPeer!!.replacementState().removedPowerDomains)
            assertFalse(machine.latestPeer!!.replacementState().restartRequested)
            machine.coldHead = 13
        }
        compose.clickStock("Next")
        compose.clickStock("Restart")
        compose.clickStock("Confirm")
        compose.clickStock("Initialization")
        compose.waitUntil(10000) {
            compose.pumpUi()
            machine.setup.session.value?.state?.value?.stage == dev.snapmaker.reloaded.job.FdmSetupStage.LOADING
        }
        assertEquals(1, machine.requests.count { it.attribute == 0 && it.commandSet == 1 && it.commandId == 0x3d })
        assertEquals(1, machine.requests.count { it.attribute == 0 && it.commandSet == 1 && it.commandId == 3 })
    }

    @Test fun rapidEmergencyReleaseRoutesGuidanceWithoutReopeningTheController() {
        compose.runOnIdle { service.get().emergencyButtonPressed = false }
        val app = openFiles()
        compose.runOnIdle { service.get().owner.prepare(app.filesDir.toPath().resolve("jobs/machine-test")) }
        awaitPhase(JobPhase.READY)
        compose.waitUntil(10000) {
            service.get().owner.state.value.phase == JobPhase.READY && !service.get().owner.busy.value
        }
        compose.runOnIdle { service.get().owner.start() }
        awaitPhase(JobPhase.WORKING)
        compose.stockDiagnostics()
        compose.runOnIdle {
            val peer = checkNotNull(service.get().latestPeer)
            peer.simulateEmergencyButton(false)
            val fault = dev.snapmaker.reloaded.protocol.MachineFault(0, 517, 1)
            peer.reportFault(dev.snapmaker.reloaded.protocol.FaultNotification.Raised(fault, listOf(0)))
            peer.reportFault(dev.snapmaker.reloaded.protocol.FaultNotification.Cleared(listOf(fault), emptyList()))
        }
        awaitText("Open emergency recovery")
        compose.waitUntil(10000) {
            compose.onAllNodesWithText("Open emergency recovery").fetchSemanticsNodes()
            app.emergency.state.value.observation?.pressed == false
        }
        compose.runOnIdle { assertEquals(1, service.get().opens.get()); assertTrue(service.get().owner.state.value.connected) }
        compose.onNodeWithText("Open emergency recovery").performClick()
        compose.waitUntil(10000) {
            compose.onAllNodesWithText("Emergency Stop").fetchSemanticsNodes()
            !service.get().owner.busy.value && service.get().emergencyStop.hasSession.value && !service.get().emergencyStop.state.value.busy
        }
        compose.runOnIdle {
            assertFalse(service.get().owner.state.value.connected)
            assertEquals(1, service.get().opens.get())
            assertFalse(service.get().transportClosed.get())
            val record = requireNotNull(dev.snapmaker.reloaded.job.JobRunJournal(app.filesDir.toPath().resolve("session")).read())
            assertEquals("part.gcode", record.identity.fileName)
            assertFalse(record.phase in setOf(JobPhase.COMPLETED, JobPhase.STOPPED))
            assertTrue(service.get().emergencyStop.hasSession.value)
        }
    }

    @Test fun automaticConnectionStillRequiresConfirmedPrintAndSurvivesActivityRecreation() {
        val app = openFiles()
        compose.clickStock("part.gcode")
        compose.clickStock("Print")
        awaitPhase(JobPhase.READY)
        compose.waitUntil(10000) {
            compose.onAllNodesWithText("part.gcode Will Start").fetchSemanticsNodes().isNotEmpty() &&
                !service.get().owner.busy.value
        }
        compose.runOnIdle {
            assertEquals(1, service.get().opens.get())
            assertFalse(app.controllerAccess.available.value)
        }
        compose.onNodeWithText("Next batch").assertDoesNotExist()
        compose.onNodeWithText("Simulate power loss").assertDoesNotExist()
        compose.runOnIdle { assertEquals(JobPhase.READY, service.get().owner.state.value.phase) }
        compose.clickStock("Cancel")
        compose.runOnIdle { assertEquals(JobPhase.READY, service.get().owner.state.value.phase) }
        compose.clickStock("Print")
        awaitText("part.gcode Will Start")
        compose.clickStock("Next")
        awaitPhase(JobPhase.WORKING)
        compose.onNodeWithText("Close connection").assertDoesNotExist()
        val owner = service.get().owner
        val peer = checkNotNull(service.get().latestPeer)
        assertTrue(peer.advance())
        compose.waitUntil(10000) { compose.pumpUi(); (owner.state.value.consumedLines ?: 0) > 0 }
        val count = checkNotNull(peer.state.value.consumedLines)
        assertTrue(count in 1L until 202L)
        val percent = "${(count - 2) * 100 / 200}%"
        awaitText(percent)
        compose.onNodeWithText("Remaining Time", substring = true).assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        compose.stockOverview()
        compose.onNodeWithText("Connect").assertDoesNotExist()
        compose.onNodeWithText("Disconnect").assertDoesNotExist()
        compose.stockFiles()
        awaitPhase(JobPhase.WORKING)
        compose.runOnIdle {
            assertSame(owner, service.get().owner)
            assertEquals(1, service.get().opens.get())
            assertTrue(owner.state.value.connected)
        }
        compose.stockHome()
        compose.onNodeWithText("part.gcode").assertIsDisplayed()
        awaitText(percent)
        compose.onNodeWithContentDescription("Pause").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(JobPhase.WORKING, owner.state.value.phase) }
        compose.onNodeWithContentDescription("Pause").performClick()
        compose.onNode(hasText("Pause") and hasAnyAncestor(isDialog())).performClick()
        awaitPhase(JobPhase.PAUSED)
        awaitText("Paused")
        awaitText(percent)
        compose.onNodeWithContentDescription("Resume").performClick()
        compose.clickStock("View")
        awaitPhase(JobPhase.WORKING)
        compose.onNodeWithContentDescription("Stop").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            assertEquals(JobPhase.WORKING, owner.state.value.phase)
            assertFalse(owner.busy.value)
        }
        compose.onNodeWithContentDescription("Stop").performClick()
        compose.onNode(hasText("Stop") and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntil(10000) {
            compose.onAllNodesWithText("Start").fetchSemanticsNodes().isNotEmpty() &&
                owner.state.value.phase == JobPhase.EMPTY && !owner.busy.value
        }
        compose.onNodeWithText("Print Again").assertDoesNotExist()
        compose.clickStock("Start")
        compose.waitUntil(10000) {
            compose.onAllNodesWithText("part.gcode").fetchSemanticsNodes().isNotEmpty() &&
                !owner.state.value.connected && !owner.busy.value
        }
        compose.runOnIdle {
            assertFalse(service.get().transportClosed.get())
            assertFalse(app.controllerAccess.available.value)
        }
    }

    @Test fun idleControlsRetainTheStartupConnectionAcrossRecreation() {
        val app = openFiles()
        val connection = service.get().connection
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle {
            assertTrue(connection.connected)
            assertFalse(service.get().owner.hasRecord.value)
            assertFalse(service.get().maintenance.hasSession.value)
        }
        compose.stockControl(filament = false)
        compose.onNodeWithText("Simulate target temperatures").assertDoesNotExist()
        compose.onNodeWithText("Connect maintenance").assertDoesNotExist()
        val owner = service.get().maintenance
        fun settled() = compose.waitUntil(10000) {
            compose.onAllNodesWithText("HOME").fetchSemanticsNodes().isNotEmpty() && owner.state.value.connected && !owner.state.value.busy
        }
        settled()
        compose.runOnIdle {
            assertTrue(owner.state.value.connected)
            assertFalse(app.controllerAccess.available.value)
        }
        compose.onNodeWithText("HOME").performClick()
        settled()
        compose.clickStock("Move")
        compose.waitUntil(10000) {
            compose.onAllNodes(hasContentDescription("X +") and isEnabled()).fetchSemanticsNodes().isNotEmpty() &&
                owner.state.value.coordinates != null
        }
        val initialX = owner.state.value.coordinates!!.coordinates.single { it.axis == 0 }.value
        compose.onNodeWithContentDescription("X +").performClick()
        compose.waitUntil(10000) {
            compose.onAllNodesWithContentDescription("X +").fetchSemanticsNodes().isNotEmpty() && !owner.state.value.busy &&
                owner.state.value.coordinates?.coordinates?.single { it.axis == 0 }?.value == initialX + 1.0
        }
        compose.activityRule.scenario.recreate()
        compose.onNodeWithContentDescription("X +").assertExists()
        compose.runOnIdle {
            assertSame(owner, service.get().maintenance)
            assertSame(connection, service.get().connection)
            assertEquals(1, service.get().stockStops.get())
            assertEquals(1, service.get().opens.get())
        }
        compose.stockBackToFiles()
        assertPrintAvailable(true)
        compose.stockControl()
        compose.waitUntil(10000) { compose.pumpUi(); owner.state.value.connected && !owner.state.value.busy }
        // The transport may retain a target from its default fixture. Turn it off first.
        if (owner.state.value.fdm!!.extruders.single { it.activeStatus == 1 }.targetTemperature > 0) {
            compose.clickStock("Stop Heating")
            compose.waitUntil(10000) {
                compose.pumpUi()
                !owner.state.value.busy && owner.state.value.fdm!!.extruders.single { it.activeStatus == 1 }.targetTemperature == 0.0
            }
        }
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
            .performSemanticsAction(SemanticsActions.SetProgress) { it(215f) }
        compose.runOnIdle { assertEquals(0.0, owner.state.value.fdm!!.extruders.single { it.activeStatus == 1 }.targetTemperature, 0.0) }
        compose.clickStock("Heat")
        compose.waitUntil(10000) {
            compose.pumpUi()
            !owner.state.value.busy &&
                owner.state.value.fdm?.extruders?.single { it.activeStatus == 1 }?.targetTemperature == 215.0
        }
        compose.onNodeWithContentDescription("Load").assertIsNotEnabled()
        compose.clickStock("Stop Heating")
        compose.waitUntil(10000) {
            compose.pumpUi()
            !owner.state.value.busy &&
                owner.state.value.fdm?.extruders?.single { it.activeStatus == 1 }?.targetTemperature == 0.0
        }
        compose.stockBackToFiles()
        compose.waitUntil(10000) {
            compose.pumpUi()
            !owner.hasSession.value && service.get().connection.connected
        }
        assertPrintAvailable(true)
        compose.runOnIdle { assertEquals(1, service.get().opens.get()) }

    }

    @Test fun zCalibrationRetainsItsOwnerAndExcludesPrintingUntilClosed() {
        val app = openFiles()
        compose.stockCalibration("z", zProcedure = "Manual Mode")
        compose.onNodeWithText("Connect Z calibration").assertDoesNotExist()
        val owner = service.get().zCalibration
        fun awaitOwner(predicate: () -> Boolean) = compose.waitUntil(10000) {
            compose.pumpUi()
            predicate()
        }
        awaitOwner { !owner.state.value.busy && (owner.state.value.connected || owner.state.value.error != null) }
        compose.runOnIdle { assertNull(owner.state.value.error); assertTrue(owner.state.value.connected) }
        compose.onNodeWithText("Next").performScrollTo().performClick()
        compose.clickStock("Next")
        awaitOwner { owner.state.value.phase == ZCalibrationPhase.ACTIVE && !owner.state.value.busy }
        compose.activityRule.scenario.recreate()
        awaitText("Left nozzle · manual contact stage")
        compose.runOnIdle {
            assertSame(owner, service.get().zCalibration)
            assertEquals(1, service.get().opens.get())
            assertFalse(app.controllerAccess.available.value)
        }
        compose.stockBackToFiles()
        assertPrintAvailable(false)
        compose.stockCalibration("z")
        compose.onNodeWithText("Next").performScrollTo().performClick()
        compose.clickStock("Cancel")
        compose.runOnIdle { assertEquals(1, owner.state.value.completedSteps) }
        compose.clickStock("Next")
        compose.clickStock("Save")
        awaitOwner { owner.state.value.phase == ZCalibrationPhase.READY_TO_SAVE && !owner.state.value.busy }
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.onNode(hasText("Save") and hasAnyAncestor(isDialog())).performClick()
        awaitOwner { owner.state.value.phase == ZCalibrationPhase.ACCEPTED && !owner.state.value.busy }
        compose.runOnIdle {
            assertNotNull(owner.state.value.rightNozzleOffsets)
            assertNull(owner.state.value.error)
        }
        compose.stockBackToFiles()
        awaitOwner { !owner.hasSession.value && service.get().connection.connected }
        assertPrintAvailable(true)
    }

    @Test fun automaticBedCoverageSurvivesRecreationAndRequiresExplicitSave() {
        val app = openFiles()
        compose.stockCalibration("automatic", temperature = 0)
        compose.onNodeWithText("Connect calibration").assertDoesNotExist()
        val owner = service.get().autoCalibration
        fun awaitOwner(predicate: () -> Boolean) = compose.waitUntil(10000) {
            compose.pumpUi()
            predicate()
        }
        awaitOwner { owner.state.value.connected && !owner.state.value.busy }
        compose.onNode(hasText("Next") and hasAnyAncestor(isDialog())).performClick()
        awaitOwner { owner.state.value.phase == AutoBedCalibrationPhase.PREPARED && !owner.state.value.busy }
        compose.onNodeWithText("Next").performScrollTo().performClick()
        awaitOwner { owner.state.value.phase == AutoBedCalibrationPhase.PROBING && !owner.state.value.busy }
        compose.onNodeWithText("Advance one simulated probe point").assertDoesNotExist()
        compose.onNodeWithText("Save").assertDoesNotExist()
        compose.runOnIdle { repeat(3) { assertTrue(service.get().latestPeer!!.advanceAutoBedProbe(0.4)) } }
        awaitOwner { owner.state.value.coverage == 3 }
        compose.activityRule.scenario.recreate()
        awaitText(app.getString(R.string.precision_progress, 3, 9))
        compose.stockBackToFiles()
        assertPrintAvailable(false)
        compose.stockCalibration("automatic")
        compose.runOnIdle { repeat(6) { assertTrue(service.get().latestPeer!!.advanceAutoBedProbe(0.4)) } }
        awaitOwner { owner.state.value.phase == AutoBedCalibrationPhase.PROBED }
        compose.runOnIdle {
            assertSame(owner, service.get().autoCalibration)
            assertEquals(1, service.get().opens.get())
            assertFalse(app.controllerAccess.available.value)
        }
        compose.onNodeWithText("Save").performScrollTo().performClick()
        awaitOwner { owner.state.value.phase == AutoBedCalibrationPhase.SAVED && !owner.state.value.busy }
        compose.runOnIdle {
            assertTrue(owner.state.value.bed!!.zones.all { it.targetTemperature == 0 })
            assertNull(owner.state.value.error)
        }
        compose.stockBackToFiles()
        awaitOwner { !owner.hasSession.value && service.get().connection.connected }
    }

    @Test fun manualBedRetainsPointAndRequiresEveryPointBeforeSave() {
        val app = openFiles()
        compose.stockCalibration("manual")
        compose.onNodeWithText("Connect calibration").assertDoesNotExist()
        val owner = service.get().manualCalibration
        fun click(text: String) {
            compose.waitUntil(10000) {
                compose.onAllNodes((hasText(text) or hasContentDescription(text)) and isEnabled()).fetchSemanticsNodes().isNotEmpty() && !owner.state.value.busy
            }
            val node = compose.onNode((hasText(text) or hasContentDescription(text)) and hasClickAction())
            runCatching { node.performScrollTo() }
            node.performClick()
        }
        click("Next")
        awaitText("Point 1 of 9")
        compose.onNodeWithText("Save").assertDoesNotExist()
        click("0.02 mm")
        click("Z −")
        compose.waitUntil(10000) { compose.pumpUi(); owner.state.value.coordinates?.coordinates?.singleOrNull { it.axis == 2 }?.value == 19.98 }
        compose.activityRule.scenario.recreate()
        awaitText("Point 1 of 9")
        compose.waitUntil(10000) { compose.pumpUi(); owner.state.value.coordinates?.coordinates?.singleOrNull { it.axis == 2 }?.value == 19.98 }
        compose.stockBackToFiles()
        assertPrintAvailable(false)
        compose.stockCalibration("manual")
        for (point in 2..9) { click("Next Point"); awaitText("Point $point of 9") }
        click("Save")
        awaitText("Completed")
        compose.runOnIdle {
            assertSame(owner, service.get().manualCalibration)
            assertEquals(1, service.get().opens.get())
            assertFalse(app.controllerAccess.available.value)
            assertNull(owner.state.value.error)
        }
        compose.stockBackToFiles()
        compose.waitUntil(10000) {
            compose.pumpUi()
            !owner.hasSession.value && service.get().connection.connected
        }
    }

    private fun openFiles(connect: Boolean = true): ArtisanApplication {
        val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
        if (connect) connectMachine()
        compose.stockFiles()
        awaitText("part.gcode")
        return app
    }

    private fun assertPrintAvailable(enabled: Boolean) {
        compose.clickStock("part.gcode")
        val print = compose.onNode(hasText("Print") and hasClickAction())
        if (enabled) print.assertIsEnabled() else print.assertIsNotEnabled()
        compose.clickStock("Cancel")
    }

    private fun awaitPhase(phase: JobPhase) = compose.waitUntil(10000) {
        compose.pumpUi()
        service.get().owner.state.value.phase == phase && !service.get().owner.busy.value
    }

    private fun connectMachine() {
        compose.waitUntil(10000) {
            compose.pumpUi()
            service.get().connection.connected || service.get().connection.state.value.connection == dev.snapmaker.reloaded.machine.ConnectionState.ERROR
        }
        assertTrue(service.get().connection.state.value.error, service.get().connection.connected)
    }

    private fun awaitText(text: String) = compose.waitUntil(10000) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }
}
