package dev.snapmaker.reloaded.touchscreen.updates

import android.annotation.SuppressLint
import android.content.Context
import android.widget.Toast
import androidx.core.content.edit
import dev.snapmaker.reloaded.firmware.ControllerFlasher
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintService
import dev.snapmaker.reloaded.touchscreen.updates.UpdateComponent.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal enum class UpdateStep { CHECKING, DOWNLOADING, PREPARING, INSTALLING, FLASHING, RECONNECTING }
internal data class UpdateState(
    val release: ReleaseInfo? = null,
    val automatic: Boolean = false,
    val step: UpdateStep? = null,
    val percent: Int = 0,
    val message: Int? = null,
    val recovery: Boolean = false,
    val continuation: Boolean = false,
)

private val controllerPattern = Regex("[vV]([0-9]+)[.]([0-9]+)[.]([0-9]+)(?:-[0-9]+)?")

/** The running controller includes a build suffix (V2.3.3-1210) omitted by the bundle header. */
internal fun controllerComparison(installed: String, offered: String): Int? {
    fun parts(value: String) = controllerPattern.matchEntire(value)?.groupValues?.drop(1)
    val a = parts(installed) ?: return null
    val b = parts(offered) ?: return null
    for (i in a.indices) {
        val delta = (a[i].toIntOrNull() ?: return null).compareTo(b[i].toIntOrNull() ?: return null)
        if (delta != 0) return delta
    }
    return 0
}

internal fun ReleaseInfo.available(code: Long, product: ProductInfo?): Set<UpdateComponent> = buildSet {
    if (versionCode > code && localComponents?.contains(TOUCHSCREEN) != false) add(TOUCHSCREEN)
    if (localComponents?.contains(CONTROLLER) != false && product?.model == 3 && !ControllerFlasher.isBootloader(product) &&
        controllerComparison(product.firmwareVersion, controllerVersion) == -1) add(CONTROLLER)
}

/** The bound machine service owns downloads, handover and the update journal across Activity recreation. */
@SuppressLint("UseKtx") // An interrupted flash must have a durable record before UART dispatch.
internal class MachineUpdates(private val service: MachinePrintService, private val scope: CoroutineScope) {
    private val prefs = service.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val client = ReleaseClient(service)
    private val installer = ApkInstaller(service)
    val code = service.packageManager.getPackageInfo(service.packageName, 0).longVersionCode
    private val current = MutableStateFlow(UpdateState(automatic = prefs.getBoolean("automatic", false)))
    val state = current.asStateFlow()
    private val flashing get() = prefs.contains("flash")
    val blocksConnection get() = flashing || current.value.step == UpdateStep.INSTALLING
    private val product get() = service.connection.state.value.snapshot?.product

    fun start() {
        val waiting = installer.status() == ApkInstallStatus.INSTALLING
        if (!flashing && !waiting) service.connectMachine()
        run(UpdateStep.CHECKING) {
            val status = awaitInstaller()
            val cached = withContext(Dispatchers.IO) { runCatching { client.cached() } }
            val release = cached.getOrNull()
            val combined = status != ApkInstallStatus.FAILED && release != null &&
                release.versionCode == code && prefs.getString("continue", null) == release.bundle.sha256
            current.update { it.copy(release = release, continuation = combined, message = when (status) {
                ApkInstallStatus.INSTALLED -> R.string.up_installed
                ApkInstallStatus.FAILED -> R.string.up_install_failed
                else -> if (cached.isFailure) R.string.up_invalid else null
            }) }
            if (status != ApkInstallStatus.NONE) installer.clearResult()
            if (!combined) prefs.edit { remove("continue"); remove("continueSerial") }
            if (flashing) checkController()
            if (status == ApkInstallStatus.INSTALLED && !combined) notify(R.string.up_installed)
        }
        scope.launch {
            while (isActive) {
                delay(60_000)
                val elapsed = System.currentTimeMillis() - prefs.getLong("last", 0)
                if (state.value.automatic && !state.value.continuation && !flashing &&
                    elapsed !in 0L until 24 * 60 * 60 * 1000L && service.updateUnclaimed() &&
                    service.connection.connected &&
                    service.connection.state.value.controllerState?.mode == ControllerMode.IDLE) {
                    checkLatest()
                }
            }
        }
    }

    private var download: Job? = null

    fun cancelDownload() {
        if (current.value.step == UpdateStep.DOWNLOADING) download?.cancel()
    }

    fun importLocal(directory: File) {
        if (state.value.step != null) return
        if (!service.updateUnclaimed()) {
            current.update { it.copy(message = R.string.up_blocked) }
            return
        }
        dismissContinuation()
        run(UpdateStep.DOWNLOADING) {
            val release = withContext(Dispatchers.IO) {
                val worker = coroutineContext
                client.importLocal(directory, prefs.getString("flash", null)) { bytes, total ->
                    worker.ensureActive()
                    current.update { it.copy(percent = (100 * bytes / total).toInt()) }
                }
            }
            current.update { it.copy(release = release) }
            if (flashing) checkController()
        }
    }

    fun automatic(enabled: Boolean) {
        prefs.edit { putBoolean("automatic", enabled) }
        current.update { it.copy(automatic = enabled) }
    }

    private fun notify(message: Int) = Toast.makeText(service, message, Toast.LENGTH_LONG).show()

    fun checkLatest() {
        if (flashing || state.value.step != null) return
        dismissContinuation()
        run(UpdateStep.CHECKING) {
            prefs.edit { putLong("last", System.currentTimeMillis()) }
            val release = withContext(Dispatchers.IO) { client.latest() }
            if (release.tag != current.value.release?.tag && release.available(code, product).isNotEmpty())
                notify(R.string.up_found)
            current.update { it.copy(release = release) }
        }
    }

    fun continueOn(product: ProductInfo) = prefs.getLong("continueSerial", -1) == product.serialNumber

    fun dismissContinuation() {
        if (!state.value.continuation) return
        prefs.edit { remove("continue"); remove("continueSerial") }
        current.update { it.copy(continuation = false) }
    }

    fun install(release: ReleaseInfo, selected: Set<UpdateComponent>) {
        if (state.value.release != release || selected.isEmpty() || state.value.step != null) return
        val expected = product
        val recovery = flashing
        run(UpdateStep.DOWNLOADING) {
            val report = service.connection.state.value.controllerState
            if (!service.updateUnclaimed() || (!recovery && (expected == null || !service.connection.connected ||
                    report?.mode != ControllerMode.IDLE || report.motionQueued))) {
                current.update { it.copy(message = R.string.up_blocked) }
                return@run
            }
            if (recovery) {
                check(state.value.recovery)
                check(selected == setOf(CONTROLLER) && prefs.getString("flash", null) == release.bundle.sha256)
            } else {
                check(expected != null && release.available(code, expected).containsAll(selected))
            }
            val files = withContext(Dispatchers.IO) {
                val worker = coroutineContext
                val total = selected.sumOf { release.asset(it).size }
                var done = 0L
                selected.associateWith { part ->
                    val file = client.verifiedFile(release, part) ?: client.download(release, part) { bytes, _ ->
                        worker.ensureActive()
                        current.update { it.copy(percent = ((done + bytes) * 100 / total).toInt()) }
                    }
                    if (part == CONTROLLER) ControllerFlasher.inspect(file.toPath(), release.controllerVersion, release.image.sha256)
                    done += file.length()
                    file
                }
            }
            step(UpdateStep.PREPARING)
            service.updateExclusively(if (recovery) null else expected) {
                if (TOUCHSCREEN in selected) {
                    step(UpdateStep.INSTALLING)
                    installer.install(files.getValue(TOUCHSCREEN), release.versionName, release.versionCode, release.apk.sha256) {
                        check(service.updateUnclaimed())
                        val next = release.bundle.sha256.takeIf { CONTROLLER in selected }
                        check(prefs.edit().putString("continue", next)
                            .putLong("continueSerial", checkNotNull(expected).serialNumber).commit())
                    }
                    check(awaitInstaller() == ApkInstallStatus.INSTALLED)
                } else {
                    val serial = if (recovery) prefs.getLong("serial", -1L) else checkNotNull(expected).serialNumber
                    check(serial >= 0)
                    check(prefs.edit().putString("flash", release.bundle.sha256).putLong("serial", serial)
                        .putString("target", release.controllerVersion).remove("continue").commit())
                    step(UpdateStep.FLASHING)
                    withContext(Dispatchers.IO) {
                        service.withUpdateTransport { port ->
                            ControllerFlasher.flash(port, files.getValue(CONTROLLER).toPath(), release.controllerVersion,
                                release.image.sha256, recovery = recovery, expectedSerialNumber = serial) { percent ->
                                current.update { it.copy(percent = percent) }
                            }
                        }
                    }
                    probeAfterRestart(interrupted = false)
                }
            }
        }
    }

    fun retryProbe() {
        if (flashing) run(UpdateStep.RECONNECTING) { checkController() }
    }

    private suspend fun checkController() {
        withTimeoutOrNull(5000) { service.owner.busy.first { !it } }
        service.updateExclusively(null) { probeAfterRestart(interrupted = true) }
    }

    private suspend fun probeAfterRestart(interrupted: Boolean) {
        step(UpdateStep.RECONNECTING)
        // During the bootloader's initial six seconds even an identity query can prevent the normal jump.
        // An interrupted bootloader can also be retrying the previous chunk for ten seconds.
        delay(if (interrupted) 14_000L else 8_000L)
        val info = withContext(Dispatchers.IO) { service.withUpdateTransport(ControllerFlasher::probe) }
        check(info.model == 3 && info.serialNumber == prefs.getLong("serial", -1L))
        if (ControllerFlasher.isBootloader(info)) {
            current.update { it.copy(recovery = true, message = R.string.up_recovery) }
            return
        }
        val matches = controllerComparison(info.firmwareVersion, prefs.getString("target", null).orEmpty()) == 0
        check(prefs.edit().remove("flash").remove("serial").remove("target").commit())
        current.update { it.copy(recovery = false, message = if (matches) R.string.up_controller_done else R.string.up_wrong_version) }
    }

    private suspend fun awaitInstaller(): ApkInstallStatus {
        while (true) {
            val status = installer.status()
            if (status != ApkInstallStatus.INSTALLING) return status
            step(UpdateStep.INSTALLING)
            delay(1000)
        }
    }

    private fun step(step: UpdateStep) = current.update { it.copy(step = step, percent = 0) }

    private fun run(initial: UpdateStep, action: suspend () -> Unit) {
        if (current.value.step != null) return
        current.update { it.copy(step = initial, message = null, percent = 0) }
        scope.launch {
            if (initial == UpdateStep.DOWNLOADING) download = coroutineContext.job
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.e("ReloadedUpdate", "Update failed during ${current.value.step}", e)
                val error = when {
                    flashing -> R.string.up_interrupted
                    e is ReleaseUnavailableException -> R.string.up_unavailable
                    e is ReleaseVerificationException -> R.string.up_invalid
                    current.value.step == UpdateStep.INSTALLING -> R.string.up_install_failed
                    current.value.step == UpdateStep.PREPARING -> R.string.up_blocked
                    e is IOException -> R.string.up_network
                    else -> R.string.up_invalid
                }
                current.update { it.copy(message = error) }
            } finally {
                download = null
                val reconnect = current.value.step in setOf(UpdateStep.INSTALLING, UpdateStep.RECONNECTING, UpdateStep.PREPARING)
                current.update { it.copy(step = null) }
                if (flashing && scope.isActive) notify(R.string.up_recovery_hint)
                if (reconnect && !flashing && scope.isActive && !service.connection.connected) service.connectMachine()
            }
        }
    }
}
