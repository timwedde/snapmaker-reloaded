package dev.snapmaker.reloaded.touchscreen

import android.os.Environment
import android.content.ComponentName
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.touchscreen.jobs.SimulatedPrintService
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import dev.snapmaker.reloaded.machine.ProtocolTraceReader
import dev.snapmaker.reloaded.machine.TraceSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h800dp-land-mdpi")
class SimulatorActivityTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private lateinit var service: ServiceController<TestSimulatorService>
    private val fixture = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
            service = Robolectric.buildService(TestSimulatorService::class.java).create()
            shadowOf(app).setComponentNameAndServiceForBindService(
                ComponentName(app, SimulatedPrintService::class.java), service.get().onBind(Intent()))
        }
        override fun after() { service.destroyAndAwait(service.get().lifetime) }
    }
    @get:Rule val chain: RuleChain = RuleChain.outerRule(fixture).around(compose)

    @Test fun printImportFinishingOffFilesCannotPrepareWhenFilesIsReopened() {
        val usb = compose.activity.filesDir.resolve("usb").apply { mkdirs() }
        val source = usb.resolve("late.gcode").apply { writeText("G1 X1\n") }
        val library = androidx.lifecycle.ViewModelProvider(compose.activity)[dev.snapmaker.reloaded.touchscreen.jobs.JobLibraryViewModel::class.java]
        compose.waitUntil(5000) {
            compose.onAllNodesWithText("Start").fetchSemanticsNodes().isNotEmpty() && !library.state.value.busy
        }
        compose.runOnIdle { library.importForPrint(usb.toPath(), source.toPath(), dev.snapmaker.reloaded.controller.BedHeatMode.CENTER) }
        compose.waitUntil(5000) {
            compose.onAllNodesWithText("Start").fetchSemanticsNodes().isNotEmpty() &&
                !library.state.value.busy && library.state.value.jobs.isNotEmpty() && library.state.value.pendingPrint == null
        }
        compose.stockFiles()
        compose.onNodeWithText("late.gcode").assertIsDisplayed()
        compose.runOnIdle {
            org.junit.Assert.assertEquals(dev.snapmaker.reloaded.job.JobPhase.EMPTY, service.get().owner.state.value.phase)
            org.junit.Assert.assertFalse(service.get().printSimulation.state.value.started)
        }
    }

    @Test fun fullSimulatedConnectionClearsOnBackgroundAndRequiresExplicitReconnect() {
        compose.stockOverview()
        compose.stockDiagnostics()
        compose.onNode(isToggleable()).performClick()
        compose.stockOverview()
        compose.onNodeWithText("Connect").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Connected").fetchSemanticsNodes().isNotEmpty() }
        // Leaving the activity must close the actual session, not just hide the UI.
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.stockOverview()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Disconnected").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Disconnected").assertIsDisplayed()
        val traces = compose.activity.filesDir.resolve("traces")
        compose.waitUntil(5000) {
            traces.listFiles()?.any { file -> runCatching { ProtocolTraceReader.read(file.toPath()) { _, _, _ -> }.closed }.getOrDefault(false) } == true
        }
        val capture = ProtocolTraceReader.read(traces.listFiles()!!.single().toPath()) { _, _, _ -> }
        assertEquals(TraceSource.SIMULATOR, capture.source)
        compose.stockDiagnostics()
        compose.onNodeWithText("Export latest trace").performClick()
        val original = traces.listFiles()!!.single()
        val exportDirectory = requireNotNull(compose.activity.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)).resolve("traces")
        val exported = exportDirectory.resolve(original.name)
        compose.waitUntil(5000) { exported.isFile && exported.length() == original.length() }
        assertArrayEquals(original.readBytes(), exported.readBytes())
        assertEquals(TraceSource.SIMULATOR, ProtocolTraceReader.read(exported.toPath()) { _, _, _ -> }.source)
        assertEquals(listOf(original.name), exportDirectory.listFiles()!!.map { it.name })
        compose.stockOverview()
        compose.onNodeWithText("Dual extruder and heated bed").performClick()
        compose.onNodeWithText("Controller reporting a print").performClick()
        compose.onNodeWithText("Connect").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Connected").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("readings").performScrollToNode(hasText("Last reported controller state: Printing"))
        compose.onNodeWithText("Last reported controller state: Printing").assertIsDisplayed()
        compose.onNodeWithText("Disconnect").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Disconnected").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Last reported controller state: Printing").assertDoesNotExist()
    }
}
