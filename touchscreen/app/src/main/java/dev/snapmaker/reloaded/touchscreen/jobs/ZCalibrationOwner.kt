package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.control.ZCalibrationProcedure
import dev.snapmaker.reloaded.control.ZCalibrationSession
import dev.snapmaker.reloaded.control.ZCalibrationState
import dev.snapmaker.reloaded.controller.FixedPoint
import kotlinx.coroutines.CoroutineScope

/** Service-owned, explicitly opened idle session; never persisted or reconnected. */
class ZCalibrationOwner(
    scope: CoroutineScope,
    private val controllerFactory: () -> ControllerLease,
    foreground: (Boolean) -> Unit,
) : StateSessionOwner<ZCalibrationSession, ZCalibrationState>(
    scope = scope,
    foreground = foreground,
    initialState = ZCalibrationState(),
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
        createSession = { ZCalibrationSession(it.controller) },
        attachSession = { it.attach() },
    )

    fun begin(procedure: ZCalibrationProcedure) = runAction { core().begin(procedure) }
    fun next() = runAction { core().next() }
    fun adjustZ(delta: FixedPoint) = runAction { core().adjustZ(delta) }
    fun save() = runAction { core().save() }
    fun cancel() = runAction { core().cancel() }

    override suspend fun detachOrClose(active: ZCalibrationSession) = active.detach()
    private fun core() = checkNotNull(currentSession) { "Connect calibration first" }
}
