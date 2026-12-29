package dev.snapmaker.reloaded.touchscreen.settings

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable

enum class WifiFailure { FAILED, WRONG_PASSWORD, TIMEOUT }
@Immutable
data class WifiSettingsState(
    val enabled: Boolean? = null,
    val scanning: Boolean = false,
    val permissionRequired: Boolean = false,
    val accessPoints: List<WifiAccessPoint> = emptyList(),
    val selected: WifiAccessPoint? = null,
    val connecting: String? = null,
    val connected: String? = null,
    val retry: WifiAccessPoint? = null,
    val failure: WifiFailure? = null,
)

/** Connection attempts survive activity recreation. Screen scanning is a separate lifetime. */
class WifiSettingsOwner @JvmOverloads constructor(application: Application, private val radio: WifiRadio = AndroidWifiRadio(application)) : AndroidViewModel(application) {
    private val mutableState = MutableStateFlow(WifiSettingsState())
    val state = mutableState.asStateFlow()
    private val passwords = application.getSharedPreferences("wifi-passwords", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private var observation: Closeable? = null
    private var visible = false
    private var attempt: WifiAccessPoint? = null
    private var associating = false
    private var scanned = emptyList<WifiAccessPoint>()
    private val timeout = Runnable { if (state.value.connecting != null) finish(WifiFailure.TIMEOUT) }
    // NetworkController checks connection state every 5s; this is not an automatic scan interval.
    private val poll = object : Runnable {
        override fun run() {
            refresh()
            if (visible || state.value.connecting != null) handler.postDelayed(this, 5000)
        }
    }

    fun start() {
        visible = true
        refresh()
        if (state.value.permissionRequired) return
        observe()
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, 5000)
        if (state.value.enabled == true) scan()
    }

    fun stop() {
        visible = false
        if (state.value.connecting == null) stopObservation()
    }

    fun permissionResult(granted: Boolean) {
        mutableState.value = state.value.copy(permissionRequired = !granted)
        if (granted && visible) start()
    }

    fun setEnabled(enabled: Boolean) {
        if (!runCatching { radio.setEnabled(enabled) }.getOrDefault(false)) {
            mutableState.value = state.value.copy(failure = WifiFailure.FAILED)
            return
        }
        if (!enabled) clearRadioState()
        refresh()
    }

    fun scan() {
        if (state.value.permissionRequired || state.value.enabled != true) return
        val accepted = runCatching { radio.scan() }.getOrDefault(false)
        mutableState.value = state.value.copy(scanning = accepted, failure = if (accepted) null else WifiFailure.FAILED)
    }

    fun select(ap: WifiAccessPoint) {
        if (ap.ssid == state.value.connecting || ap.ssid == state.value.connected) return
        mutableState.value = state.value.copy(selected = ap, failure = null, retry = null)
        arrange()
        if (!ap.encrypted) connect("")
    }

    fun passwordForSelection(): String = state.value.selected?.let { passwords.getString(it.ssid, "") }.orEmpty()
    fun dismissSelection() { mutableState.value = state.value.copy(selected = null); arrange() }

    fun connect(password: String) {
        val ap = state.value.selected ?: return
        require(!ap.encrypted || password.length in 8..63)
        handler.removeCallbacks(timeout)
        associating = false
        attempt = ap
        mutableState.value = state.value.copy(selected = null, connecting = ap.ssid, failure = null)
        observe()
        val accepted = runCatching { radio.connect(ap, password) }.getOrDefault(false)
        if (!accepted) {
            finish(WifiFailure.FAILED)
            return
        }
        if (ap.encrypted) passwords.edit { putString(ap.ssid, password) }
        arrange()
        handler.postDelayed(timeout, 20000) // WifiConnectionViewModel's stock 20-second timeout.
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, 5000)
        refresh()
    }

    fun refresh() {
        val permission = radio.permissionGranted()
        val enabled = runCatching { radio.enabled() }.getOrNull()
        val connected = if (permission && enabled == true) runCatching { radio.connection() }.getOrNull()?.takeIf { it.completed }?.ssid else null
        if (enabled == false) clearRadioState()
        mutableState.value = state.value.copy(enabled = enabled, permissionRequired = !permission, connected = connected)
        arrange()
        if (connected != null && connected == state.value.connecting) finish(null)
    }

    private fun observe() {
        if (observation != null) return
        observation = radio.observe { event ->
            when (event) {
                WifiEvent.SCAN_FAILED -> mutableState.value = state.value.copy(scanning = false, failure = WifiFailure.FAILED)
                WifiEvent.SCAN_RESULTS -> {
                    refresh()
                    scanned = runCatching { radio.accessPoints() }.getOrElse { mutableState.value = state.value.copy(failure = WifiFailure.FAILED); emptyList() }
                        .filter { it.ssid.isNotBlank() }.distinctBy { it.ssid.trim() }
                    mutableState.value = state.value.copy(scanning = false)
                    arrange()
                }
                WifiEvent.RADIO_CHANGED -> {
                    val wasEnabled = state.value.enabled
                    refresh()
                    if (visible && wasEnabled != true && state.value.enabled == true) scan()
                }
                WifiEvent.CONNECTION_STARTED -> {
                    if (runCatching { radio.connection()?.ssid }.getOrNull() == state.value.connecting) associating = true
                    refresh()
                }
                WifiEvent.CONNECTION_CHANGED -> refresh()
                WifiEvent.DISCONNECTED -> {
                    refresh()
                    if (associating) state.value.connecting?.let {
                        passwords.edit { remove(it) }
                        finish(WifiFailure.FAILED)
                    }
                }
                WifiEvent.WRONG_PASSWORD -> if (associating) state.value.connecting?.let { ssid ->
                    runCatching { radio.authenticationFailed(ssid) }
                    passwords.edit { remove(ssid) }
                    finish(WifiFailure.WRONG_PASSWORD)
                }
            }
        }
    }

    private fun clearRadioState() {
        scanned = emptyList()
        mutableState.value = state.value.copy(scanning = false, selected = null, connected = null)
        finish(null)
    }

    private fun arrange() {
        val active = setOfNotNull(state.value.connected, state.value.connecting, state.value.selected?.ssid)
        val ordered = ArrayList<WifiAccessPoint>()
        if (state.value.enabled == true) scanned.forEach { ap ->
            if (ap.ssid in active) ordered.add(0, ap) else ordered.add(ap)
        }
        mutableState.value = state.value.copy(accessPoints = ordered)
    }

    private fun finish(failure: WifiFailure?) {
        handler.removeCallbacks(timeout)
        associating = false
        mutableState.value = state.value.copy(connecting = null, failure = failure, retry = attempt?.takeIf { failure != null })
        attempt = null
        arrange()
        if (!visible) stopObservation()
    }

    private fun stopObservation() {
        handler.removeCallbacks(poll)
        observation?.close()
        observation = null
    }

    override fun onCleared() {
        handler.removeCallbacks(timeout)
        stopObservation()
    }
}
