package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.control.ManualBedCalibrationSession
import dev.snapmaker.reloaded.control.ManualBedCalibrationState
import dev.snapmaker.reloaded.controller.FixedPoint
import kotlinx.coroutines.CoroutineScope

/** Service-owned, explicitly opened idle session; never persisted or reconnected. */
class ManualCalibrationOwner(
    scope: CoroutineScope,
    private val controllerFactory: () -> ControllerLease,
    foreground: (Boolean) -> Unit,
) : StateSessionOwner<ManualBedCalibrationSession, ManualBedCalibrationState>(
    scope = scope,
    foreground = foreground,
    initialState = ManualBedCalibrationState(),
    stateOf = { it.state },
    isBusy = { it.busy },
    withBusy = { s, b -> s.copy(busy = b) },
    withError = { s, b, e -> s.copy(busy = b, error = e) },
    defaultActionError = "Calibration action failed",
    cleanupLabel = "Calibration cleanup failed",
) {
    fun connect() = connectSession(
        alreadyOpenMessage = "Close calibration before connecting again",
        createSession = { ManualBedCalibrationSession(scope, controllerFactory()) },
        startSession = { it.connect() },
    )

    fun begin(grid: Int) = runAction { core().begin(grid) }
    fun nextPoint() = runAction { core().nextPoint() }
    fun adjustZ(delta: FixedPoint) = runAction { core().adjustZ(delta) }
    fun save() = runAction { core().save() }
    fun cancel() = runAction { core().cancel() }

    override suspend fun detachOrClose(active: ManualBedCalibrationSession) = active.close()
    private fun core() = checkNotNull(currentSession) { "Connect calibration first" }
}
