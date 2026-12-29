package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.control.EmergencyStopPhase
import dev.snapmaker.reloaded.control.EmergencyStopSession
import dev.snapmaker.reloaded.control.EmergencyStopState
import dev.snapmaker.reloaded.machine.EmergencyObservation
import dev.snapmaker.reloaded.machine.EmergencyObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.plus

/** Retained exclusive emergency-stop lease. Fresh transports are opened only by explicit reconnect. */
class EmergencyStopOwner(
    scope: CoroutineScope,
    private val controllerFactory: () -> ControllerLease,
    foreground: (Boolean) -> Unit,
    private val verified: () -> Unit = {},
    private val observed: (EmergencyObservation) -> Unit = {},
) : StateSessionOwner<EmergencyStopSession, EmergencyStopState>(
    scope = scope,
    foreground = foreground,
    initialState = EmergencyStopState(),
    stateOf = { it.state },
    isBusy = { it.busy },
    withBusy = { s, b -> s.copy(busy = b) },
    withError = { s, b, e -> s.copy(busy = b, error = e) },
    defaultActionError = "Emergency-stop action failed",
    cleanupLabel = "Emergency-stop cleanup failed",
) {
    fun connect() = connectSession(
        alreadyOpenMessage = "Close emergency guidance before connecting again",
        createSession = {
            EmergencyStopSession(scope + EmergencyObserver { observation ->
                if (currentSession?.state?.value?.phase == EmergencyStopPhase.COMPLETE)
                    scope.coroutineContext[EmergencyObserver]?.onEmergency?.invoke(observation)
                else observed(observation)
            }, leaseFactory = controllerFactory)
        },
        startSession = { it.connect() },
    )

    fun refresh() = runAction { core().refresh() }
    fun restart() = runAction { core().restart() }
    fun reconnectAndVerify() = runAction { core().reconnectAndVerify(); verified() }

    internal fun perform(block: suspend (EmergencyStopSession) -> Unit) = runAction { block(core()) }

    override fun shouldInvokeOnClosed(): Boolean = state.value.error == null
    override suspend fun detachOrClose(active: EmergencyStopSession) = active.close()
    private fun core() = checkNotNull(currentSession) { "Connect emergency guidance first" }
}
