package dev.snapmaker.reloaded.touchscreen

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import kotlin.math.abs
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintService
import dev.snapmaker.reloaded.touchscreen.settings.SettingsSection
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
import java.io.File

/** The real activity and service, with a synthetic transport. Baselines describe this rebuild. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h800dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtisanScreenTest {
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
        }
        override fun after() { if (::service.isInitialized) service.destroyAndAwait(service.get().lifetime) }
    }
    @get:Rule val chain: RuleChain = RuleChain.outerRule(fixture).around(compose)

    private fun capture(name: String) {
        compose.waitForIdle()
        val bitmap = compose.runOnIdle {
            val view = compose.activity.window.decorView
            assertEquals(1280, view.width)
            assertEquals(800, view.height)
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        val file = File("build/reports/artisan/$name.png")
        file.parentFile!!.mkdirs()
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        // Compare 8 px cell averages so glyph antialiasing and edge rounding do not dominate.
        // Exclude the live Move view while it loads telemetry and animates the busy indicator.
        if (name != "head-13-control" && !name.endsWith("-move")) {
            val reference = File("src/testMachine/screens/$name.png")
            val expected = checkNotNull(BitmapFactory.decodeFile(reference.absolutePath)) { reference }
            val pixels = IntArray(1280 * 800)
            bitmap.getPixels(pixels, 0, 1280, 0, 0, 1280, 800)
            var changed = 0
            for (y in 0 until 100) for (x in 0 until 160) {
                var red = 0
                var green = 0
                var blue = 0
                for (dy in 0..7) for (dx in 0..7) {
                    val pixel = pixels[(8 * y + dy) * 1280 + 8 * x + dx]
                    red += Color.red(pixel)
                    green += Color.green(pixel)
                    blue += Color.blue(pixel)
                }
                val prior = expected.getPixel(x, y)
                if (maxOf(abs(red / 64 - Color.red(prior)), abs(green / 64 - Color.green(prior)),
                        abs(blue / 64 - Color.blue(prior))) > 24) changed++
            }
            expected.recycle()
            assertTrue("$name changed in $changed of 16000 cells. Inspect ${file.absolutePath}", changed < 320)
        }
        bitmap.recycle()
    }

    private fun text(id: Int) = compose.activity.getString(id)
    private fun click(id: Int) = compose.clickStock(text(id))
    private fun connected() = compose.waitUntil(10000) {
        compose.pumpUi()
        service.get().connection.connected
    }

    @Test fun homeAndSettings() {
        connected()
        compose.onNodeWithText(text(R.string.stock_start)).assertIsDisplayed()
        capture("en-home")
        click(R.string.stock_home_settings)
        for (section in SettingsSection.entries) {
            click(section.title)
            if (section == SettingsSection.FIRMWARE)
                compose.onNodeWithText(text(R.string.fw_local)).assertIsDisplayed()
            capture("en-settings-${section.name.lowercase()}")
        }
        compose.onNodeWithContentDescription(text(R.string.stock_back)).performClick()
    }

    @Test fun mountedToolControlsAndCalibration() {
        connected()
        val machine = service.get()
        for (head in listOf(13, 15, 20)) {
            if (head != 13) {
                compose.runOnIdle { machine.disconnectMachine() }
                compose.waitUntil(10000) {
                    compose.pumpUi()
                    machine.connection.state.value.connection == dev.snapmaker.reloaded.machine.ConnectionState.DISCONNECTED
                }
                compose.runOnIdle {
                    machine.headId = head
                    machine.rotary = head == 15
                    machine.connectMachine()
                }
                connected()
            }
            capture("head-$head-home")
            compose.stockControl(filament = false)
            if (head == 13) {
                compose.waitUntil(10000) {
                    compose.pumpUi()
                    machine.maintenance.state.value.run { connected && !busy }
                }
            } else {
                compose.waitUntil(10000) { compose.pumpUi(); machine.machining.value?.idle == true }
                capture("head-$head-move")
                click(if (head == 15) R.string.cnc_status else R.string.machining_laser)
                if (head == 20) compose.waitUntil(10000) {
                    compose.onAllNodesWithText("Sensor code", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
            }
            capture("head-$head-control")
            compose.stockHome()
            click(if (head == 15) R.string.stock_home_tool else R.string.stock_home_calibration)
            if (head == 13) compose.waitUntil(10000) {
                val start = hasText(text(R.string.stock_start)) and hasClickAction() and isEnabled()
                compose.onAllNodes(start).fetchSemanticsNodes().isNotEmpty()
            }
            capture("head-$head-calibration")
            if (head == 15) {
                click(R.string.machining_rotary)
                capture("head-$head-rotary")
            }
            compose.stockHome()
        }
    }
}
