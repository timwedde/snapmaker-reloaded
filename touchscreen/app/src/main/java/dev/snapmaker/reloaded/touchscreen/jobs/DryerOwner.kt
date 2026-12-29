package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.control.DryerSession
import dev.snapmaker.reloaded.control.DryerState
import dev.snapmaker.reloaded.controller.DryerTemperature
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Retained, explicitly opened dryer session. Navigation never starts or stops heating. */
class DryerOwner(
    scope: CoroutineScope,
    private val controllerFactory: () -> ControllerLease,
    foreground: (Boolean) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : StateSessionOwner<DryerSession, DryerState>(
    scope = scope,
    foreground = foreground,
    initialState = DryerState(),
    stateOf = { it.state },
    isBusy = { it.busy },
    withBusy = { s, b -> s.copy(busy = b) },
    withError = { s, b, e -> s.copy(busy = b, error = e) },
    defaultActionError = "Dryer action failed",
    cleanupLabel = "Dryer cleanup failed",
) {
    fun connect() = attachOwnedLease(
        alreadyOpenMessage = "Close the dryer session before connecting again",
        createLease = controllerFactory,
        createSession = { DryerSession(scope, it.controller) },
        attachSession = { it.attach() },
    )

    fun setTemperature(temperature: DryerTemperature) = runAction { core().setTemperature(temperature) }
    fun setDuration(seconds: Int) = runAction { core().setDuration(seconds) }
    fun setHeating(enabled: Boolean) = runAction { core().setHeating(enabled) }

    /** Serializes explicit external fixture input with controller operations. */
    internal fun runFixture(mutate: suspend (DryerState) -> Unit) = runAction {
        val core = core()
        check(core.state.value.connected) { "Dryer is disconnected" }
        withContext(ioDispatcher) { mutate(core.state.value) }
        core.refresh()
    }

    override suspend fun detachOrClose(active: DryerSession) = active.detach()
    private fun core() = checkNotNull(currentSession) { "Connect the dryer first" }
}
