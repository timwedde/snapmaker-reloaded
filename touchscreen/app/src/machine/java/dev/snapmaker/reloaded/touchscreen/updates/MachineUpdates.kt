package dev.snapmaker.reloaded.touchscreen.updates

import android.annotation.SuppressLint
import android.content.Context
import android.widget.Toast
import androidx.core.content.edit
import dev.snapmaker.reloaded.firmware.ControllerFlasher
import dev.snapmaker.reloaded.firmware.FirmwareFiles
import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintService
import dev.snapmaker.reloaded.touchscreen.updates.UpdateComponent.*
import java.io.File
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal enum class UpdateStep { CHECKING, DOWNLOADING, PREPARING, INSTALLING, FLASHING, RECONNECTING }
internal data class UpdateState(
    val release: ReleaseInfo? = null,
    val automatic: Boolean = false,
    val step: UpdateStep? = null,
    val percent: Int = 0,
    val message: Int? = null,
    val bootloader: ProductInfo? = null,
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

internal enum class RecoveryAction { RESTORE, REINSTALL, ROLLBACK }

internal fun recoveryAction(product: ProductInfo, target: String): RecoveryAction? {
    if (product.model != 3 || product.serialNumber !in 1L..0xfffffffeL) return null
    if (ControllerFlasher.isBootloader(product)) return RecoveryAction.RESTORE
    if (product.hardwareVersion == 255) return null
    return when (controllerComparison(product.firmwareVersion, target)) {
        0 -> RecoveryAction.REINSTALL
        1 -> RecoveryAction.ROLLBACK
        -1 -> RecoveryAction.RESTORE
        else -> null
    }
}

/** A bootloader has no running app version. Only a journaled upgrade can prove direction. */
internal fun ReleaseInfo.canResumeUpgrade(boot: ProductInfo, serial: Long, hash: String?, from: String?,
    target: String?): Boolean = ControllerFlasher.isBootloader(boot) && serial in 1L..0xfffffffeL &&
    boot.serialNumber == serial && hash == bundle.sha256 && target == controllerVersion &&
    controllerComparison(from.orEmpty(), controllerVersion) == -1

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
    val blocksConnection get() = flashing || current.value.bootloader != null ||
        current.value.step in setOf(UpdateStep.INSTALLING, UpdateStep.RECONNECTING)
    private val product get() = service.connection.state.value.snapshot?.product

    fun start() {
        val waiting = installer.status() == ApkInstallStatus.INSTALLING
        val startup = if (!flashing && !waiting) service.connectMachine() else null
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
            startup?.join()
            if (flashing || (startup != null && service.connection.state.value.connection == ConnectionState.ERROR))
                checkController(automatic = true)
            if (status == ApkInstallStatus.INSTALLED && !combined) notify(R.string.up_installed)
        }
        scope.launch {
            while (isActive) {
                delay(60_000)
                val elapsed = System.currentTimeMillis() - prefs.getLong("last", 0)
                if (state.value.automatic && !state.value.continuation && !blocksConnection &&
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
                // Until a bootloader has been identified, retain the interrupted release.
                val expected = prefs.getString("flash", null).takeIf { state.value.bootloader == null }
                client.importLocal(directory, expected, requireController = blocksConnection) { bytes, total ->
                    worker.ensureActive()
                    current.update { it.copy(percent = (100 * bytes / total).toInt()) }
                }
            }
            current.update { it.copy(release = release) }
            if (!service.connection.connected && state.value.bootloader == null) checkController()
        }
    }

    fun automatic(enabled: Boolean) {
        prefs.edit { putBoolean("automatic", enabled) }
        current.update { it.copy(automatic = enabled) }
    }

    private fun notify(message: Int) = Toast.makeText(service, message, Toast.LENGTH_LONG).show()

    fun checkLatest() {
        if (blocksConnection || state.value.step != null) return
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
        run(UpdateStep.DOWNLOADING) {
            val report = service.connection.state.value.controllerState
            if (blocksConnection || !service.updateUnclaimed() || expected == null || !service.connection.connected ||
                    report?.mode != ControllerMode.IDLE || report.motionQueued) {
                current.update { it.copy(message = R.string.up_blocked) }
                return@run
            }
            check(release.available(code, expected).containsAll(selected))
            val files = withContext(Dispatchers.IO) {
                val worker = coroutineContext
                val total = selected.sumOf { release.asset(it).size }
                var done = 0L
                selected.associateWith { part ->
                    val file = client.verifiedFile(release, part) ?: client.download(release, part) { bytes, _ ->
                        worker.ensureActive()
                        current.update { it.copy(percent = ((done + bytes) * 100 / total).toInt()) }
                    }
                    done += file.length()
                    file
                }
            }
            step(UpdateStep.PREPARING)
            val prepared = files[CONTROLLER]?.let { file ->
                withContext(Dispatchers.IO) { ControllerFlasher.prepareSigned(file.toPath(), release.controllerVersion, release.image.sha256) }
            }
            service.updateExclusively(expected) {
                if (TOUCHSCREEN in selected) {
                    step(UpdateStep.INSTALLING)
                    installer.install(files.getValue(TOUCHSCREEN), release.versionName, release.versionCode, release.apk.sha256) {
                        check(service.updateUnclaimed())
                        val next = release.bundle.sha256.takeIf { CONTROLLER in selected }
                        check(prefs.edit().putString("continue", next)
                            .putLong("continueSerial", expected.serialNumber).commit())
                    }
                    check(awaitInstaller() == ApkInstallStatus.INSTALLED)
                } else {
                    flash(expected, checkNotNull(prepared), release.bundle.sha256, upgrade = true)
                }
            }
        }
    }

    /** Signed USB rollback/reinstall and bootloader repair are deliberately separate from OTA. */
    fun recoverSigned(expected: ProductInfo, release: ReleaseInfo) {
        if (state.value.release != release || !canRepair(release, expected)) return
        recover(expected) {
            val file = checkNotNull(client.verifiedFile(release, CONTROLLER))
            ControllerFlasher.prepareSigned(file.toPath(), release.controllerVersion, release.image.sha256) to release.bundle.sha256
        }
    }

    fun canRepair(release: ReleaseInfo, expected: ProductInfo): Boolean {
        val action = recoveryAction(expected, release.controllerVersion) ?: return false
        if (ControllerFlasher.isBootloader(expected))
            return state.value.bootloader == expected && (release.localComponents?.contains(CONTROLLER) == true ||
                prefs.getString("flash", null) == release.bundle.sha256)
        return release.localComponents?.contains(CONTROLLER) == true && action != RecoveryAction.RESTORE
    }

    fun recoverStock(expected: ProductInfo, files: FirmwareFiles, path: Path) {
        recover(expected) { worker ->
            val snapshot = ControllerFlasher.prepareStock(files, path,
                { percent -> current.update { it.copy(percent = percent) } }, worker::ensureActive)
            snapshot to snapshot.sha256
        }
    }

    private fun recover(expected: ProductInfo, prepare: (Job) -> Pair<ControllerFlasher.Prepared, String>) {
        if (state.value.step != null) return
        dismissContinuation()
        run(UpdateStep.DOWNLOADING) {
            check(service.updateUnclaimed())
            val (snapshot, hash) = withContext(Dispatchers.IO) { prepare(coroutineContext.job) }
            step(UpdateStep.PREPARING)
            check(recoveryAction(expected, snapshot.image.version) != null)
            val boot = ControllerFlasher.isBootloader(expected)
            check(if (boot) state.value.bootloader == expected else !blocksConnection && product == expected)
            service.updateExclusively(expected.takeUnless { boot }) {
                flash(expected, snapshot, hash, upgrade = false)
            }
        }
    }

    private suspend fun flash(expected: ProductInfo, snapshot: ControllerFlasher.Prepared, hash: String, upgrade: Boolean) {
        check(expected.serialNumber in 1L..0xfffffffeL && service.updateUnclaimed())
        // Clearing retryFrom before a repair reaches the UART prevents loops across process death.
        check(prefs.edit().putString("flash", hash).putLong("serial", expected.serialNumber)
            .putString("target", snapshot.image.version).putString("retryFrom", expected.firmwareVersion.takeIf { upgrade })
            .remove("continue").commit())
        current.update { it.copy(bootloader = null, continuation = false) }
        step(UpdateStep.FLASHING)
        withContext(Dispatchers.IO) {
            service.withUpdateTransport { port ->
                ControllerFlasher.flash(port, snapshot, expected) { percent ->
                    current.update { it.copy(percent = percent) }
                }
            }
        }
        probeAfterRestart(interrupted = false)
    }

    fun retryProbe() {
        if (!service.connection.connected) run(UpdateStep.RECONNECTING) { checkController() }
    }

    private suspend fun checkController(automatic: Boolean = false) {
        step(UpdateStep.RECONNECTING)
        current.update { it.copy(bootloader = null) }
        withTimeoutOrNull(5000) { service.owner.busy.first { !it } }
        service.updateExclusively(null) {
            probeAfterRestart(interrupted = true)
            val boot = state.value.bootloader ?: return@updateExclusively
            val release = state.value.release ?: return@updateExclusively
            if (automatic && release.canResumeUpgrade(boot, prefs.getLong("serial", -1),
                    prefs.getString("flash", null), prefs.getString("retryFrom", null), prefs.getString("target", null))) {
                val snapshot = withContext(Dispatchers.IO) {
                    client.verifiedFile(release, CONTROLLER)?.let {
                        ControllerFlasher.prepareSigned(it.toPath(), release.controllerVersion, release.image.sha256)
                    }
                }
                if (snapshot != null) flash(boot, snapshot, release.bundle.sha256, upgrade = false)
            }
        }
    }

    private suspend fun probeAfterRestart(interrupted: Boolean) {
        step(UpdateStep.RECONNECTING)
        // Let normal boot complete (6s), or wait out an interrupted chunk request (10s).
        delay(if (interrupted) 14_000L else 8_000L)
        val info = withContext(Dispatchers.IO) { service.withUpdateTransport(ControllerFlasher::probe) }
        check(info.serialNumber in 1L..0xfffffffeL && (!flashing || info.serialNumber == prefs.getLong("serial", -1L)))
        if (ControllerFlasher.isBootloader(info)) {
            current.update { it.copy(bootloader = info, message = R.string.up_recovery) }
            return
        }
        if (!flashing) return
        val matches = controllerComparison(info.firmwareVersion, prefs.getString("target", null).orEmpty()) == 0
        check(prefs.edit().remove("flash").remove("serial").remove("target").remove("retryFrom").commit())
        current.update { it.copy(bootloader = null, message = if (matches) R.string.up_controller_done else R.string.up_wrong_version) }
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
                if (blocksConnection && scope.isActive) notify(R.string.up_recovery_hint)
                if (reconnect && !blocksConnection && scope.isActive && !service.connection.connected) service.connectMachine()
            }
        }
    }
}
