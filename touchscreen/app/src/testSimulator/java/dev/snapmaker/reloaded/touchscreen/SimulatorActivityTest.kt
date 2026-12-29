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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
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
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h800dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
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

    @Test fun firmwareInspectionAndVerificationMenusRemainAccessible() {
        compose.stockSettings()
        compose.clickStock("Firmware Update")
        compose.clickStock("Component versions")
        compose.onNodeWithText("Touchscreen Application").assertIsDisplayed()
        compose.clickStock("Close")
        compose.clickStock("Local Update")
        compose.waitUntil(5000) { compose.onAllNodesWithText("Empty").fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
        compose.clickStock("Remote Connection")
        compose.onNodeWithContentDescription("Connection Verification").performClick()
        val choices = hasAnyAncestor(isPopup()) and hasClickAction()
        compose.onNode(choices and isSelected()).performClick()
        compose.onNode(isPopup()).assertDoesNotExist()
    }

    @Test fun removingUsbReturnsToLocalWithRecoveryStillAccessible() {
        val usb = compose.activity.filesDir.resolve("usb").apply { mkdirs() }
        compose.stockFiles()
        compose.clickStock("USB")
        compose.waitUntil(5000) { compose.onAllNodes(hasText("USB") and isSelected()).fetchSemanticsNodes().isNotEmpty() }
        org.junit.Assert.assertTrue(usb.delete())
        compose.activity.sendBroadcast(Intent("android.os.storage.action.VOLUME_STATE_CHANGED"))
        compose.waitUntil(5000) { compose.onAllNodesWithText("USB").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Local").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.check_controller_recovery)).assertIsDisplayed()
    }

    @Test fun usbPreviewPrintCopiesAndReviewsChosenBedModeBeforeExplicitStart() {
        val usb = compose.activity.filesDir.resolve("usb").apply { mkdirs() }
        usb.resolve(".hidden.gcode").writeText("G1 X99\n")
        val bitmap = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
        val png = java.io.ByteArrayOutputStream().apply { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
        bitmap.recycle()
        val source = usb.resolve("part.gcode").apply {
            writeText(";thumbnail: data:image/png;base64,${java.util.Base64.getEncoder().encodeToString(png)}\nG1 X1\n")
        }
        usb.resolve("nested").mkdirs()
        compose.stockFiles()
        compose.waitUntil(5000) { compose.onAllNodes(hasText("USB") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.clickStock("USB")
        compose.waitUntil(5000) { compose.onAllNodesWithText("part.gcode").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(".hidden.gcode").assertDoesNotExist()
        compose.waitUntil(5000) {
            compose.onAllNodes(hasContentDescription("Slicer model thumbnail") and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("nested").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("part.gcode").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Back").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("part.gcode").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("nested").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("part.gcode").fetchSemanticsNodes().isEmpty() }
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText("part.gcode").assertDoesNotExist()
        compose.onNodeWithText("Back").assertIsDisplayed()
        compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
        compose.stockFiles()
        compose.clickStock("USB")
        compose.waitUntil(5000) { compose.onAllNodesWithText("part.gcode").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("part.gcode").performClick()
        compose.waitUntil(5000) { compose.onAllNodes(hasText("Print") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        org.junit.Assert.assertTrue(compose.activity.filesDir.resolve("jobs").listFiles().orEmpty().isEmpty())
        org.junit.Assert.assertFalse(service.get().owner.state.value.connected)
        compose.onNodeWithText("Cancel").performClick()
        org.junit.Assert.assertTrue(compose.activity.filesDir.resolve("jobs").listFiles().orEmpty().isEmpty())
        compose.onNodeWithText("part.gcode").performClick()
        compose.waitUntil(5000) { compose.onAllNodes(hasText("Print") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Whole Bed").performClick()
        compose.onNodeWithText("Inner Zone").performClick()
        compose.onNodeWithText("Print").performClick()
        compose.waitUntil(5000) {
            compose.onAllNodes(hasText("Next") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        val stored = compose.activity.filesDir.resolve("jobs").listFiles()!!.single()
        assertArrayEquals(source.readBytes(), stored.resolve("original.gcode").readBytes())
        org.junit.Assert.assertEquals(dev.snapmaker.reloaded.controller.BedHeatMode.CENTER, service.get().owner.startBedMode.value)
        org.junit.Assert.assertEquals(dev.snapmaker.reloaded.job.JobPhase.READY, service.get().owner.state.value.phase)
        org.junit.Assert.assertFalse(service.get().printSimulation.state.value.started)
        compose.onNodeWithText("Cancel").performClick()
        org.junit.Assert.assertNull(service.get().owner.startReview.value)
        org.junit.Assert.assertFalse(service.get().printSimulation.state.value.started)
        compose.runOnIdle { service.get().owner.reviewStart() }
        compose.waitUntil(5000) { compose.onAllNodes(hasText("Next") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Next").performClick()
        compose.waitUntil(5000) { compose.onAllNodes(hasContentDescription("Pause") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        org.junit.Assert.assertEquals(dev.snapmaker.reloaded.job.JobPhase.WORKING, service.get().owner.state.value.phase)
        org.junit.Assert.assertTrue(service.get().printSimulation.state.value.started)
        org.junit.Assert.assertEquals(dev.snapmaker.reloaded.controller.BedHeatMode.CENTER, service.get().owner.startBedMode.value)
        org.junit.Assert.assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test fun dualNozzleFileDetailFitsTheArtisanScreen() {
        val name = "disc-petg-right-nozzle.gcode"
        compose.activity.filesDir.resolve("usb").apply { mkdirs() }.resolve(name).writeText(
            "; total layer number: 1\n; layer_height = 0.2\n;TIME: 127\n; filament used [mm] = 0, 124.86\nG1 X1\n"
        )
        compose.stockFiles()
        compose.clickStock("USB")
        compose.waitUntil(5000) { compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
        fun layout(text: String): TextLayoutResult {
            val result = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(text, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(result) }
            return result.single()
        }
        val title = layout(name)
        assertEquals(2, title.lineCount)
        org.junit.Assert.assertTrue(name[title.getLineEnd(0) - 1] == '-')
        compose.onNodeWithText(name).performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Whole Bed").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Whole Bed").performClick()
        compose.onNodeWithText("Inner Zone").performClick()
        for (text in listOf("Inner Zone", compose.activity.getString(R.string.stock_file_layers))) {
            val line = layout(text)
            org.junit.Assert.assertFalse(text, line.hasVisualOverflow || line.isLineEllipsized(0))
        }
    }

    @Test fun standaloneFolderCopyRoundTripsWithoutStartingAJob() {
        val usb = compose.activity.filesDir.resolve("usb").apply { mkdirs() }
        val models = usb.resolve("models").apply { mkdirs() }
        val original = models.resolve("sample.gcode").apply { writeText(";metadata\r\nG1 X1\n") }
        val bytes = original.readBytes()
        val library = androidx.lifecycle.ViewModelProvider(compose.activity)[dev.snapmaker.reloaded.touchscreen.jobs.JobLibraryViewModel::class.java]
        compose.stockFiles()
        fun click(matcher: SemanticsMatcher) {
            compose.waitUntil(10000) { compose.onAllNodes(matcher and isEnabled()).fetchSemanticsNodes().size == 1 }
            compose.onNode(matcher and isEnabled()).performClick()
        }
        click(hasText("USB"))
        click(hasContentDescription("Select") and hasAnyAncestor(isDialog()))
        click(hasText("models") and hasAnyAncestor(isDialog()))
        click(hasText("Copy to Local"))
        compose.waitUntil(10000) {
            compose.pumpUi()
            check(library.copyProgress.value?.error == null) { library.copyProgress.value.toString() }
            !library.state.value.busy && library.state.value.jobs.size == 1
        }
        click(hasText("Local") and hasAnyAncestor(isDialog()))
        click(hasText("models"))
        compose.onNodeWithText("sample.gcode").assertIsDisplayed()
        click(hasText("Back"))
        org.junit.Assert.assertTrue(original.delete())
        click(hasContentDescription("Sort"))
        click(hasText("Name - Ascending"))
        click(hasContentDescription("Sort"))
        compose.onNodeWithText("Name - Ascending").assertIsSelected().performClick()
        click(hasContentDescription("Select"))
        click(hasText("models"))
        click(hasText("Copy to USB"))
        compose.waitUntil(10000) {
            compose.pumpUi()
            check(library.copyProgress.value?.error == null) { library.copyProgress.value.toString() }
            !library.state.value.busy && original.exists()
        }
        assertArrayEquals(bytes, original.readBytes())
        org.junit.Assert.assertNull(library.state.value.pendingPrint)
        org.junit.Assert.assertEquals(dev.snapmaker.reloaded.job.JobPhase.EMPTY, service.get().owner.state.value.phase)
    }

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
