package dev.snapmaker.reloaded.touchscreen.settings

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.Closeable
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class WifiSettingsOwnerTest {
    private class Radio : WifiRadio {
        var permission = true
        var on = true
        var current: WifiConnection? = null
        var points = emptyList<WifiAccessPoint>()
        var callback: ((WifiEvent) -> Unit)? = null
        var connects = 0
        var removed: String? = null
        override fun permissionGranted() = permission
        override fun enabled() = on
        override fun setEnabled(enabled: Boolean): Boolean { on = enabled; return true }
        override fun scan() = true
        override fun accessPoints() = points
        override fun connection() = current
        override fun connect(ap: WifiAccessPoint, password: String): Boolean { connects++; return true }
        override fun authenticationFailed(ssid: String) { removed = ssid }
        override fun observe(callback: (WifiEvent) -> Unit): Closeable {
            this.callback = callback
            return Closeable { this.callback = null }
        }
        fun emit(event: WifiEvent) { checkNotNull(callback)(event) }
    }

    @Test fun scanGroupingAndSelectionMatchStockWithoutAutomaticConnections() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val radio = Radio()
        val owner = WifiSettingsOwner(app, radio)
        val encrypted = WifiAccessPoint("Secure", "[WPA2-PSK]", -70)
        val open = WifiAccessPoint("Open", "[ESS]", -80)
        radio.points = listOf(WifiAccessPoint("", "", 0), encrypted, open, encrypted.copy(signal = -30))
        radio.current = WifiConnection("Open", true)
        try {
            owner.start(); radio.emit(WifiEvent.SCAN_RESULTS)
            assertEquals(listOf(open, encrypted), owner.state.value.accessPoints)
            assertEquals(0, radio.connects)
            owner.select(encrypted)
            assertEquals(encrypted, owner.state.value.selected)
            assertEquals(0, radio.connects)
            try { owner.connect("short"); fail("Expected stock password-length rejection") } catch (_: IllegalArgumentException) { }
            assertEquals(0, radio.connects)
            owner.dismissSelection()
            radio.current = null; owner.refresh()
            owner.select(open)
            assertEquals(1, radio.connects)
            assertEquals("Open", owner.state.value.connecting)
            radio.current = WifiConnection("Open", true); radio.emit(WifiEvent.CONNECTION_CHANGED)
            assertEquals("Open", owner.state.value.connected)
            assertNull(owner.state.value.connecting)
        } finally { owner.stop() }
    }

    @Test fun pendingAttemptSurvivesScreenReplacementAndKeepsTheOriginalTwentySecondTimeout() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val radio = Radio()
        val owner = WifiSettingsOwner(app, radio)
        val ap = WifiAccessPoint("SavedPrefill", "[WPA2-PSK]", -55)
        try {
            owner.start(); owner.select(ap); owner.connect("12345678")
            owner.stop()
            assertNotNull(radio.callback) // Retained attempt keeps receiving connection outcomes.
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            owner.start()
            assertEquals(1, radio.connects)
            assertEquals(ap.ssid, owner.state.value.connecting)
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            assertNull(owner.state.value.connecting)
            assertEquals(WifiFailure.TIMEOUT, owner.state.value.failure)
            assertEquals(1, radio.connects)
            owner.select(ap)
            assertEquals("12345678", owner.passwordForSelection())
            owner.connect("12345678")
            radio.current = WifiConnection(ap.ssid, false)
            radio.emit(WifiEvent.CONNECTION_STARTED)
            radio.emit(WifiEvent.WRONG_PASSWORD)
            assertEquals(ap, owner.state.value.retry)
            assertEquals(ap.ssid, radio.removed)
            assertEquals(WifiFailure.WRONG_PASSWORD, owner.state.value.failure)
            owner.select(checkNotNull(owner.state.value.retry))
            assertNull(owner.state.value.retry)
            assertEquals("", owner.passwordForSelection())
        } finally { owner.stop() }
    }
    @Test fun radioOffCancelsAttemptAndDropsStaleScansAcrossPageExit() {
        val radio = Radio()
        val owner = WifiSettingsOwner(ApplicationProvider.getApplicationContext(), radio)
        val ap = WifiAccessPoint("Open", "[ESS]", -80)
        owner.start()
        radio.points = listOf(ap)
        radio.emit(WifiEvent.SCAN_RESULTS)
        owner.select(ap)
        owner.stop()
        radio.on = false
        radio.emit(WifiEvent.RADIO_CHANGED)
        assertNull(owner.state.value.connecting)
        assertTrue(owner.state.value.accessPoints.isEmpty())
        assertFalse(owner.state.value.scanning)
        assertNull(radio.callback)
        shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.SECONDS)
        assertNull(owner.state.value.failure)
        radio.on = true
        owner.start()
        assertTrue(owner.state.value.accessPoints.isEmpty())
        owner.stop()
    }

    @Test fun disconnectAfterAssociationClearsCredentialButUnrelatedDisconnectDoesNotFailAttempt() {
        val radio = Radio()
        val owner = WifiSettingsOwner(ApplicationProvider.getApplicationContext(), radio)
        val ap = WifiAccessPoint("Disconnect", "[WPA2-PSK]", -50)
        try {
            owner.start(); owner.select(ap); owner.connect("12345678")
            radio.emit(WifiEvent.DISCONNECTED)
            assertEquals(ap.ssid, owner.state.value.connecting)
            radio.current = WifiConnection(ap.ssid, false)
            radio.emit(WifiEvent.CONNECTION_STARTED)
            radio.current = null
            radio.emit(WifiEvent.DISCONNECTED)
            assertNull(owner.state.value.connecting)
            assertEquals(WifiFailure.FAILED, owner.state.value.failure)
            owner.select(ap)
            assertEquals("", owner.passwordForSelection())
            assertNull(radio.removed) // Stock removes configuration only for authentication errors.
        } finally { owner.stop() }
    }

    @Test fun selectingAnotherNetworkReplacesAttemptWithoutOldTimeoutOrAuthenticationFailure() {
        val radio = Radio()
        val owner = WifiSettingsOwner(ApplicationProvider.getApplicationContext(), radio)
        val first = WifiAccessPoint("First", "[ESS]", -50)
        val next = WifiAccessPoint("Next", "[ESS]", -50)
        try {
            owner.start(); owner.select(first)
            radio.current = WifiConnection(first.ssid, false)
            radio.emit(WifiEvent.CONNECTION_STARTED)
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            owner.select(next)
            radio.emit(WifiEvent.WRONG_PASSWORD) // Previous attempt's late failure.
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            assertEquals(next.ssid, owner.state.value.connecting)
            assertNull(owner.state.value.failure)
            assertNull(radio.removed)
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            assertEquals(WifiFailure.TIMEOUT, owner.state.value.failure)
            assertEquals(2, radio.connects)
        } finally { owner.stop() }
    }

}
