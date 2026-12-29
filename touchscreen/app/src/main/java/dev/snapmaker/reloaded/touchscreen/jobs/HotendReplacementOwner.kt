package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.control.HotendReplacementSession
import dev.snapmaker.reloaded.control.HotendReplacementState
import dev.snapmaker.reloaded.controller.Extruder
import kotlinx.coroutines.CoroutineScope

/** Retained exclusive replacement lease. Fresh transports are opened only by explicit reconnect. */
class HotendReplacementOwner(
    scope: CoroutineScope,
    private val controllerFactory: () -> ControllerLease,
    foreground: (Boolean) -> Unit,
) : StateSessionOwner<HotendReplacementSession, HotendReplacementState>(
    scope = scope,
    foreground = foreground,
    initialState = HotendReplacementState(),
    stateOf = { it.state },
    isBusy = { it.busy },
    withBusy = { s, b -> s.copy(busy = b) },
    withError = { s, b, e -> s.copy(busy = b, error = e) },
    defaultActionError = "Replacement action failed",
    cleanupLabel = "Replacement cleanup failed",
) {
    fun connect() = connectSession(
        alreadyOpenMessage = "Close replacement before connecting again",
        createSession = { HotendReplacementSession(scope, leaseFactory = controllerFactory) },
        startSession = { it.connect() },
    )

    fun prepare() = runAction { core().prepare() }
    fun heat(left: Int, right: Int) = runAction { core().heat(left, right) }
    fun confirmHeated() = runAction { core().confirmHeated() }
    fun unload(extruder: Extruder) = runAction { core().unload(extruder) }
    fun confirmFilamentCleared() = runAction { core().confirmFilamentCleared() }
    fun enterReplacement() = runAction { core().enterReplacement() }
    fun confirmReplacementAndRestart() = runAction { core().confirmReplacementAndRestart() }
    fun reconnectAndVerify() = runAction { core().reconnectAndVerify() }
    fun cancel() = runAction { core().cancel() }

    internal fun perform(block: suspend (HotendReplacementSession) -> Unit) = runAction { block(core()) }

    override fun shouldInvokeOnClosed(): Boolean = state.value.error == null
    override suspend fun detachOrClose(active: HotendReplacementSession) = active.close()
    private fun core() = checkNotNull(currentSession) { "Connect replacement first" }
}
