package dev.snapmaker.reloaded.touchscreen

import android.content.ComponentName
import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.touchscreen.jobs.SimulatedPrintService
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h800dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SimulatorMachiningUiTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private lateinit var service: ServiceController<TestSimulatorService>
    private val fixture = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
            service = Robolectric.buildService(TestSimulatorService::class.java).create()
            shadowOf(app).setComponentNameAndServiceForBindService(
                ComponentName(app, SimulatedPrintService::class.java), service.get().onBind(Intent()))
            val jobs = Files.createDirectories(app.filesDir.toPath().resolve("jobs"))
            val header = ";Header Start\n;header_type: cnc\n;tool_head: levelTwoCNCToolheadForSM2\n" +
                ";is_rotate: true\n;diameter: 40\n;Header End\n"
            JobArtifact.import((header + "G1 Y1\n".repeat(500)).byteInputStream(), jobs.resolve("rotary"), "rotary.cnc")
            val laser = ";Header Start\n;header_type: laser\n;tool_head: 40W Laser Module\n;is_rotate: false\n;Header End\n"
            JobArtifact.import((laser + "G1 Y1\n".repeat(500)).byteInputStream(), jobs.resolve("flat"), "flat.nc")
            JobArtifact.import(";header_type: 3dp\nG1 X1\n".byteInputStream(), jobs.resolve("print"), "print.gcode")
        }
        override fun after() { service.destroyAndAwait(service.get().lifetime) }
    }
    @get:Rule val chain: RuleChain = RuleChain.outerRule(fixture).around(compose)

    private fun connect(head: Int, rotary: Boolean = false): DashboardViewModel {
        val dashboard = compose.runOnIdle { ViewModelProvider(compose.activity)[DashboardViewModel::class.java] }
        compose.waitUntil(5000) { compose.pumpUi(); !service.get().owner.busy.value && dashboard.service.value != null }
        compose.runOnIdle {
            dashboard.selectProfile(Connections.profiles.indexOfFirst { it.head == head && it.rotary == rotary })
            dashboard.connect()
        }
        compose.waitUntil(10000) {
            compose.pumpUi()
            dashboard.state.value.connection == ConnectionState.CONNECTED && service.get().machining.value?.idle == true
        }
        return dashboard
    }

    @Test fun flatLaserRequiresLocalReviewBeforeStartAndAgainAfterPausing() {
        connect(20)
        val owner = service.get().owner
        fun awaitPhase(phase: JobPhase) = compose.waitUntil(10000) {
            compose.pumpUi()
            owner.state.value.phase == phase && !owner.busy.value
        }
        fun review(action: String) {
            compose.clickStock(compose.activity.getString(R.string.mj_lever))
            if (owner.state.value.phase == JobPhase.READY) {
                compose.onNode(hasText(compose.activity.getString(R.string.setup_focus_verified)) and isToggleable())
                    .performScrollTo().performClick()
            }
            compose.clickStock("Next")
            compose.onNodeWithText(compose.activity.getString(R.string.mj_origin)).assertExists()
            val advanced = compose.activity.getString(R.string.mj_advanced)
            if (owner.state.value.phase == JobPhase.READY) {
                compose.onNodeWithText(advanced).assertIsNotSelected().performClick()
            }
            // Resume creates a fresh review. Only the operator's choice carries across.
            compose.onNodeWithText(advanced).assertIsSelected()
            compose.clickStock("Next")
            compose.onNodeWithText(compose.activity.getString(R.string.mj_axis, "Y")).assertExists()
            compose.clickStock("Next")
            compose.onNodeWithText(compose.activity.getString(R.string.mj_boundary)).assertExists()
            compose.clickStock("Next")
            val confirm = compose.onNode(hasText(action) and hasClickAction())
            confirm.assertIsNotEnabled()
            for (label in listOf(R.string.machining_job_check_origin, R.string.machining_job_check_laser)) {
                compose.onNode(hasText(compose.activity.getString(label)) and isToggleable()).performScrollTo().performClick()
            }
            confirm.assertIsEnabled().performClick()
            awaitPhase(JobPhase.WORKING)
        }
        compose.stockFiles()
        compose.clickStock("flat.nc")
        compose.clickStock("Next")
        review("Start job")
        compose.onNodeWithContentDescription("Pause").performClick()
        compose.onNode(hasText("Pause") and hasAnyAncestor(isDialog())).performClick()
        awaitPhase(JobPhase.PAUSED)
        compose.onNodeWithContentDescription("Resume").performClick()
        review("Resume")
        compose.onNodeWithContentDescription("Stop").performClick()
        compose.onNode(hasText(compose.activity.getString(R.string.stop_job)) and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntil(10000) { compose.pumpUi(); !owner.hasRecord.value && !owner.busy.value }
        compose.onNodeWithText("Control").assertIsDisplayed()
    }

    @Test fun laserCameraUsesSyntheticImageAndDisconnectRestoresFdmLibrary() {
        val dashboard = connect(14)
        compose.clickStock("Calibration")
        val machine = checkNotNull(service.get().machining.value)
        compose.clickStock(compose.activity.getString(R.string.camera_capture))
        val detected = compose.activity.getString(R.string.camera_detected)
        val missing = compose.activity.getString(R.string.camera_missing)
        compose.waitUntil(10000) {
            compose.onAllNodes(hasText(detected) or hasText(missing)).fetchSemanticsNodes().isNotEmpty() ||
                machine.error != null
        }
        machine.error?.let { throw AssertionError("Synthetic camera capture failed", it) }
        compose.onNodeWithText(detected).assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.files_close)).performClick()
        compose.stockHome()
        compose.runOnIdle { dashboard.disconnect() }
        compose.waitUntil(5000) { compose.pumpUi(); dashboard.state.value.connection == ConnectionState.DISCONNECTED }
        assertNull(service.get().machining.value)
        assertTrue(dashboard.connectionAvailable.value)
        compose.stockFiles()
        compose.onNodeWithText("print.gcode").assertExists()
        compose.onNodeWithText("rotary.cnc").assertDoesNotExist()
    }
}
