package dev.snapmaker.reloaded.touchscreen.settings

import android.annotation.SuppressLint
import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.SupplicantState
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat
import java.io.Closeable

data class WifiAccessPoint(val ssid: String, val capabilities: String, val signal: Int) {
    val encrypted: Boolean get() = capabilities.contains("WPA") || capabilities.contains("WEP")
}
data class WifiConnection(val ssid: String, val completed: Boolean)
enum class WifiEvent { SCAN_RESULTS, SCAN_FAILED, RADIO_CHANGED, CONNECTION_STARTED, CONNECTION_CHANGED, DISCONNECTED, WRONG_PASSWORD }

/** Narrow platform boundary; credentials never enter broadcasts, state or logs. */
interface WifiRadio {
    fun permissionGranted(): Boolean
    fun enabled(): Boolean
    fun setEnabled(enabled: Boolean): Boolean
    fun scan(): Boolean
    fun accessPoints(): List<WifiAccessPoint>
    fun connection(): WifiConnection?
    fun connect(ap: WifiAccessPoint, password: String): Boolean
    fun authenticationFailed(ssid: String)
    fun observe(callback: (WifiEvent) -> Unit): Closeable
}

/** Source-shaped WifiManager operations. Target/permission authority is supplied by the APK. */
// NETWORK_SETTINGS is the platform-signature alternative to runtime location permission.
// WifiSettingsOwner checks that authority and handles SecurityException from every radio operation.
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class AndroidWifiRadio(context: Context) : WifiRadio {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(WifiManager::class.java)

    override fun permissionGranted() = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, "android.permission.NETWORK_SETTINGS") == PackageManager.PERMISSION_GRANTED
    override fun enabled() = manager.isWifiEnabled
    override fun setEnabled(enabled: Boolean) = manager.setWifiEnabled(enabled)
    override fun scan() = manager.startScan()
    override fun accessPoints() = manager.scanResults.map { WifiAccessPoint(it.SSID, it.capabilities, it.level) }
    override fun connection(): WifiConnection? {
        val info = manager.connectionInfo ?: return null
        if (info.networkId < 0 || info.ssid == WifiManager.UNKNOWN_SSID) return null
        return WifiConnection(info.ssid.removeSurrounding("\""), info.supplicantState == SupplicantState.COMPLETED)
    }

    override fun connect(ap: WifiAccessPoint, password: String): Boolean {
        val quotedSsid = quoted(ap.ssid)
        val existing = manager.configuredNetworks?.firstOrNull { it.SSID == quotedSsid }
        val configuration = WifiConfiguration().apply {
            SSID = quotedSsid
            when {
                ap.capabilities.contains("WEP") -> {
                    wepKeys[0] = if (password.length in setOf(10, 26, 58) && password.matches(Regex("[0-9A-Fa-f]+"))) password else quoted(password)
                    allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.SHARED)
                    allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.OPEN)
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                    wepTxKeyIndex = 0
                }
                ap.capabilities.contains("WPA") -> {
                    preSharedKey = quoted(password)
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                }
                else -> allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
            }
        }
        val id = if (existing != null) {
            configuration.networkId = existing.networkId
            manager.updateNetwork(configuration)
        } else manager.addNetwork(configuration)
        if (id < 0) return false
        return manager.enableNetwork(id, true) && manager.saveConfiguration()
    }

    override fun authenticationFailed(ssid: String) {
        val config = manager.configuredNetworks?.firstOrNull { it.SSID == quoted(ssid) } ?: return
        manager.disableNetwork(config.networkId)
        manager.removeNetwork(config.networkId)
        manager.saveConfiguration()
    }

    override fun observe(callback: (WifiEvent) -> Unit): Closeable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    WifiManager.SCAN_RESULTS_AVAILABLE_ACTION -> callback(
                        if (intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)) WifiEvent.SCAN_RESULTS else WifiEvent.SCAN_FAILED)
                    WifiManager.WIFI_STATE_CHANGED_ACTION -> callback(WifiEvent.RADIO_CHANGED)
                    WifiManager.SUPPLICANT_STATE_CHANGED_ACTION -> {
                        val state = intent.getParcelableExtra<SupplicantState>(WifiManager.EXTRA_NEW_STATE)
                        callback(when {
                            intent.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, -1) == WifiManager.ERROR_AUTHENTICATING -> WifiEvent.WRONG_PASSWORD
                            state == SupplicantState.ASSOCIATING || state == SupplicantState.ASSOCIATED -> WifiEvent.CONNECTION_STARTED
                            state == SupplicantState.DISCONNECTED -> WifiEvent.DISCONNECTED
                            else -> WifiEvent.CONNECTION_CHANGED
                        })
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        return Closeable { context.unregisterReceiver(receiver) }
    }

    private fun quoted(value: String) = "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
}
