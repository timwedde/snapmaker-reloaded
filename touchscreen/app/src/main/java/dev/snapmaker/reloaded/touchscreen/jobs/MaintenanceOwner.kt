package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.control.MaintenanceSession
import dev.snapmaker.reloaded.control.MaintenanceState
import dev.snapmaker.reloaded.controller.AccessoryWorkType
import dev.snapmaker.reloaded.controller.BedHeatMode
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.controller.PurifierGear
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

interface AccessoryControls {
    fun setEnclosureLight(enabled: Boolean)
    fun setEnclosureFan(enabled: Boolean)
    fun setEnclosureDoorDetection(type: AccessoryWorkType, enabled: Boolean)
    fun setPurifierEnabled(enabled: Boolean)
    fun setPurifierGear(gear: PurifierGear)
    fun setPurifierAutoStart(enabled: Boolean, type: AccessoryWorkType)
    fun setPurifierStopDelay(seconds: Int, type: AccessoryWorkType = AccessoryWorkType.FDM)
}

/** Service-owned, explicitly opened idle session; never persisted or reconnected. */
class MaintenanceOwner(
    scope: CoroutineScope,
    private val controllerFactory: () -> ControllerLease,
    foreground: (Boolean) -> Unit,
    private val onCooldownError: (String) -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : StateSessionOwner<MaintenanceSession, MaintenanceState>(
    scope = scope,
    foreground = foreground,
    initialState = MaintenanceState(),
    stateOf = { it.state },
    isBusy = { it.busy },
    withBusy = { s, b -> s.copy(busy = b) },
    withError = { s, b, e -> s.copy(busy = b, error = e) },
    defaultActionError = "Maintenance action failed",
    cleanupLabel = "Maintenance cleanup failed",
), AccessoryControls {
    private var poll: Job? = null

    private val mutableExiting = MutableStateFlow(false)
    val exiting = mutableExiting.asStateFlow()
    private var reconnect = false

    suspend fun awaitExit() { exiting.first { !it } }

    fun connect() {
        if (exiting.value) {
            reconnect = true
            return
        }
        openSession()
    }

    private fun openSession() = connectSession(
        alreadyOpenMessage = "Close maintenance before connecting again",
        createSession = { MaintenanceSession(scope, controllerFactory()) },
        startSession = {
            it.connect()
            it.refreshAccessorySettings()
        },
    )

    fun exitControl() {
        reconnect = false
        if (closing || action == null && !hasSession.value) return
        closing = true
        mutableExiting.value = true
        onCloseStart()
        scope.launch {
            var cooldownError: String? = null
            try {
                // Return to navigation even on Main.immediate. Let any accepted action finish first.
                yield()
                action?.join()
                poll?.join()
                currentSession?.takeIf { it.state.value.connected }?.coolIdleHeaters()
            } catch (failure: Exception) {
                ensureActive()
                cooldownError = failure.message ?: "Heater cooldown failed"
            } finally {
                withContext(NonCancellable) { cleanup(cancelPending = false) }
                closing = false
                onCloseFinished()
                cooldownError?.let {
                    publishForegroundError(it)
                    onCooldownError(it)
                }
                if (reconnect && isActive) openSession()
                mutableExiting.value = false
            }
        }
    }

    fun pollControl(accessoryId: Int?) {
        if (closing || action != null || poll?.isActive == true || !state.value.connected) return
        poll = scope.launch {
            try { core().pollControl(accessoryId) }
            catch (failure: Exception) { ensureActive() } // The session publishes read failures.
        }
    }

    suspend fun observeSettings(offsets: Boolean) {
        action?.join()
        runAction {
            if (offsets) core().refreshOffsets() else core().refreshAccessorySettings()
        }
    }

    fun setLiveZOffset(extruder: Extruder, value: FixedPoint) = runAction { core().setLiveZOffset(extruder, value) }
    fun setRightNozzleOffset(axis: MotionAxis, value: FixedPoint) = runAction { core().setRightNozzleOffset(axis, value) }
    override fun setEnclosureLight(enabled: Boolean) = runAction { core().setEnclosureLight(enabled) }
    override fun setEnclosureFan(enabled: Boolean) = runAction { core().setEnclosureFan(enabled) }
    override fun setEnclosureDoorDetection(type: AccessoryWorkType, enabled: Boolean) = runAction { core().setEnclosureDoorDetection(type, enabled) }
    override fun setPurifierEnabled(enabled: Boolean) = runAction { core().setPurifierEnabled(enabled) }
    override fun setPurifierGear(gear: PurifierGear) = runAction { core().setPurifierGear(gear) }
    override fun setPurifierAutoStart(enabled: Boolean, type: AccessoryWorkType) = runAction { core().setPurifierAutoStart(enabled, type) }
    override fun setPurifierStopDelay(seconds: Int, type: AccessoryWorkType) = runAction { core().setPurifierStopDelay(seconds, type) }
    fun jog(axis: MotionAxis, distance: FixedPoint) = runAction { core().jog(axis, distance) }
    fun home() = runAction { core().home() }
    fun parkToolheadAndBed() = runAction { core().parkToolheadAndBed() }
    fun selectNozzle(extruder: Extruder) = runAction { core().selectNozzle(extruder) }
    fun setTemperature(extruder: Extruder, celsius: Int) = runAction { core().setTemperature(extruder, celsius) }
    fun setBedMode(mode: BedHeatMode) = runAction { core().setBedMode(mode) }
    fun setBedTemperature(celsius: Int) = runAction { core().setBedTemperature(celsius) }
    fun load(extruder: Extruder) = runAction { core().load(extruder) }
    fun unload(extruder: Extruder) = runAction { core().unload(extruder) }

    /** Keeps explicit fixture mutations serialized with controller operations. */
    internal fun runFixture(mutate: suspend (MaintenanceState) -> Unit) = runAction {
        val core = core()
        check(core.state.value.connected) { "Maintenance is disconnected" }
        withContext(ioDispatcher) { mutate(core.state.value) }
        core.refresh()
    }

    override suspend fun onBeforeAction() { poll?.join() }
    override suspend fun onBeforeCleanup() { poll?.cancelAndJoin(); poll = null }
    override suspend fun detachOrClose(active: MaintenanceSession) = active.close()
    private fun core() = checkNotNull(currentSession) { "Connect maintenance first" }
}
