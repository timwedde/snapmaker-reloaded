package dev.snapmaker.reloaded.touchscreen.settings

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import dev.snapmaker.reloaded.remote.RemoteSettings
import dev.snapmaker.reloaded.remote.RemoteSettingsStore
import dev.snapmaker.reloaded.touchscreen.ArtisanApplication
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** The remote server is stopped. Keep jobs, session journals, databases and update state intact. */
internal fun resetRemoteSettings(files: Path) {
    val remote = files.resolve("remote")
    check(!Files.exists(remote, NOFOLLOW_LINKS) || Files.isDirectory(remote, NOFOLLOW_LINKS))
    Files.deleteIfExists(remote.resolve("trusted-clients"))
    RemoteSettingsStore(remote.resolve("settings")).write(RemoteSettings())
}

@SuppressLint("UseKtx", "MissingPermission")
@Suppress("DEPRECATION")
internal fun resetTouchscreen(app: ArtisanApplication) {
    resetRemoteSettings(app.filesDir.toPath())
    for (name in listOf("welcome", "developer", "machine-name", "wifi-passwords", "bed-leveling",
        "nozzle-calibration", "fdm-setup-progress", "machining-setup", "camera-references")) {
        check(app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
    }
    // CameraStorage keeps one AtomicFile per head outside SharedPreferences.
    val photo = Regex("""camera-(2|14)-[0-9]+[.]jpg([.](bak|new))?""")
    for (file in checkNotNull(app.filesDir.listFiles())) {
        if (photo.matches(file.name) && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) Files.delete(file.toPath())
    }
    app.settingsLogs.clear()
    val wifi = app.getSystemService(WifiManager::class.java)
    val networks = checkNotNull(wifi.configuredNetworks)
    for (network in networks) {
        if (!wifi.removeNetwork(network.networkId)) wifi.disableNetwork(network.networkId)
    }
    check(checkNotNull(wifi.configuredNetworks).isEmpty())
    try {
        app.getSystemService(PowerManager::class.java).reboot(null)
    } catch (_: SecurityException) {
        // Some installations lack the platform reboot grant.
    }
}
