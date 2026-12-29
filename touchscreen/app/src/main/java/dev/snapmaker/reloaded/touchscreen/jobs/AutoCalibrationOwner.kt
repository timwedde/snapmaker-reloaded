package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.control.AutoBedCalibrationSession
import dev.snapmaker.reloaded.control.AutoBedCalibrationState
import dev.snapmaker.reloaded.control.ControllerLease
import kotlinx.coroutines.CoroutineScope

/** Service-owned, explicitly opened idle session; never persisted or reconnected. */
class AutoCalibrationOwner(
    scope: CoroutineScope,
    private val controllerFactory: () -> ControllerLease,
    foreground: (Boolean) -> Unit,
) : StateSessionOwner<AutoBedCalibrationSession, AutoBedCalibrationState>(
    scope = scope,
    foreground = foreground,
    initialState = AutoBedCalibrationState(),
    stateOf = { it.state },
    isBusy = { it.busy },
    withBusy = { s, b -> s.copy(busy = b) },
    withError = { s, b, e -> s.copy(busy = b, error = e) },
    defaultActionError = "Calibration action failed",
    cleanupLabel = "Calibration cleanup failed",
) {
    fun connect() = attachOwnedLease(
        alreadyOpenMessage = "Close calibration before connecting again",
        createLease = controllerFactory,
        createSession = { AutoBedCalibrationSession(scope, it.controller) },
        attachSession = { it.attach() },
    )

    fun prepare(grid: Int, bedTemperature: Int) = runAction { core().prepare(grid, bedTemperature) }
    fun startProbing() = runAction { core().startProbing() }
    fun save() = runAction { core().save() }
    fun cancel() = runAction { core().cancel() }
    fun refresh() = runAction { core().refresh() }

    override suspend fun detachOrClose(active: AutoBedCalibrationSession) = active.detach()
    private fun core() = checkNotNull(currentSession) { "Connect calibration first" }
}
