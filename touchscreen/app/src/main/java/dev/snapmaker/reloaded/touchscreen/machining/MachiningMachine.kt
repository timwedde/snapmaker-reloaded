package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.ControllerCommand
import dev.snapmaker.reloaded.machine.*
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

private class MachiningFailure(val label: Int, val arguments: Array<out Any> = emptyArray()) : IllegalStateException()

internal fun machiningCheck(condition: Boolean, label: Int, vararg arguments: Any) {
    if (!condition) throw MachiningFailure(label, arguments)
}

@Composable
internal fun MachiningMachine.errorText(): String? = when (val failure = error) {
    null -> null
    is MachiningFailure -> stringResource(failure.label, *failure.arguments)
    is TimeoutCancellationException -> stringResource(R.string.mc_timeout)
    else -> failure.message ?: stringResource(R.string.mc_failed)
}

internal val cncHeads = setOf(1, 15)
internal val laserHeads = setOf(2, 14, 19, 20, 23)
internal val machiningHeads = cncHeads + laserHeads
private val supportedHeads = machiningHeads + setOf(0, 13)

internal fun List<ModuleInfo>.activeHead(): ModuleInfo? =
    singleOrNull { it.deviceId in supportedHeads }?.takeIf { it.status == 2 }

/** One service-owned, non-printing workflow. Never rebind a confirmation to another head. */
@Stable
internal class MachiningMachine(
    private val scope: CoroutineScope,
    private val wire: ControllerSession,
    private val dashboard: StateFlow<DashboardState>,
    private val admitted: () -> Boolean,
    private val refresh: () -> Unit,
) {
    var snapshot by mutableStateOf(checkNotNull(dashboard.value.snapshot))
        private set
    private val inventory = snapshot.modules
    val modules get() = inventory
    val head = checkNotNull(inventory.activeHead()).also { require(it.deviceId in machiningHeads) }
    val rotary = inventory.singleOrNull { it.deviceId == 6 && it.status == 2 }
    var mode by mutableStateOf(dashboard.value.controllerState?.mode)
        private set
    var error by mutableStateOf<Exception?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var valid by mutableStateOf(true)
        private set
    private var operation: Job? = null
    private var monitor: Job? = null
    private var shutdown by mutableStateOf<(suspend (ControllerSession) -> Unit)?>(null)
    val spindleArmed get() = shutdown != null && head.deviceId in cncHeads
    private var aiming by mutableStateOf<AtomicBoolean?>(null)
    val guardedLaserOutput get() = wire.hasVersionedInventory
    val laserArmed get() = aiming != null
    private var pendingStop: (suspend (ControllerSession) -> Unit)? = null
    private var closing = false
    val idle get() = valid && mode == ControllerMode.IDLE && !busy && shutdown == null
    val canLeave get() = !busy && shutdown == null && (mode == null || mode == ControllerMode.IDLE || !valid)

    private val observer = scope.launch {
        dashboard.collect { state ->
            mode = state.controllerState?.mode
            val current = state.snapshot
            if (state.connection != ConnectionState.CONNECTED || current == null ||
                current.product != snapshot.product || current.modules != inventory) {
                valid = false
                error = MachiningFailure(R.string.mc_inventory)
                stopSpindleOnExit()
            } else snapshot = current
        }
    }

    private fun freshState(modes: Set<ControllerMode>) {
        val report = checkNotNull(wire.controllerReports.value)
        val state = report.records.single()
        machiningCheck(System.nanoTime() - report.receivedAtNanos in 0..2_000_000_000L &&
            state.mode in modes && !state.motionQueued, R.string.mc_wait)
        wire.faults.value?.let {
            machiningCheck(it.faults.isEmpty() && it.restrictions.isEmpty() && it.emergency == null, R.string.mc_faults)
        }
    }

    // Repeated inside the UART writer after any queued telemetry requests.
    fun guard(modes: Set<ControllerMode> = setOf(ControllerMode.IDLE), stopping: Boolean = false) {
        machiningCheck(wire.connected && (admitted() || stopping && laserArmed), R.string.mc_connection)
        val state = dashboard.value
        machiningCheck(state.snapshot?.modules?.activeHead() == head, R.string.mc_head)
        if (stopping) return
        check(!closing && valid && state.snapshot?.modules == inventory && pendingStop == null)
        freshState(modes)
        aiming?.let { laserGuard(wire, it) }
        if (inventory.any { it.deviceId in setOf(5, 16) }) {
            val report = wire.enclosureReports.value ?: throw MachiningFailure(R.string.mc_feedback)
            val enclosure = report.records.single()
            machiningCheck(System.nanoTime() - report.receivedAtNanos in 0..2_000_000_000L &&
                enclosure.status == 2 && !enclosure.doorOpen &&
                inventory.single { it.deviceId in setOf(5, 16) }.key == enclosure.key, R.string.mc_door)
            if (spindleArmed) check(enclosure.doorChecks.singleOrNull { it.workType == 2 }?.enabled == true)
        }
    }

    private suspend fun preflight(modes: Set<ControllerMode>) {
        machiningCheck(inventory.count { it.deviceId == 6 } == if (rotary == null) 0 else 1, R.string.mc_rotary)
        check(snapshot.product.model == 3 && wire.query(ReadOnlyCommands.productInfo()) == snapshot.product)
        machiningCheck(wire.query(ReadOnlyCommands.modules()) == inventory, R.string.mc_modules)
        if (inventory.any { it.deviceId == 517 }) {
            check(inventory.single { it.deviceId == 517 }.status == 2 && !wire.query(ReadOnlyCommands.emergencyStopPressed()))
        }
        wire.requireNoRecovery()
        if (head.deviceId in cncHeads) {
            machiningCheck(wire.query(ReadOnlyCommands.cncStatus(head.key)).stopped(), R.string.mc_spindle)
        } else {
            val output = wire.query(MachineInformationCommands.laserStatus(head.key))
            machiningCheck(output.outputZero(), R.string.mc_laser)
        }
        // The controller starts reporting at 500 ms, the enclosure at 1000 ms.
        // On first entry, wait for that first sample before doing the final checks.
        withTimeout(3000) {
            if (inventory.any { it.deviceId in setOf(5, 16) && it.status == 2 }) {
                wire.enclosureReports.first { it != null }
            }
            wire.nextControllerState()
        }
        guard(modes)
    }

    suspend fun unlockAtStartup(password: String, visible: AtomicBoolean) {
        preflight(setOf(ControllerMode.IDLE))
        unlockLaser(wire, password, visible)
    }

    fun perform(modes: Set<ControllerMode> = setOf(ControllerMode.IDLE), stopping: Boolean = false,
        block: suspend (ControllerSession) -> Unit) {
        if (closing || !admitted() && !(stopping && laserArmed)) return
        if (busy) {
            if (stopping) pendingStop = shutdown ?: block
            return
        }
        if (!stopping && (shutdown != null || !valid)) return
        busy = true
        error = null
        operation = scope.launch {
            try {
                if (stopping) guard(stopping = true) else preflight(modes)
                block(wire)
            } catch (failure: Exception) {
                ensureActive()
                error = failure
            } finally {
                busy = false
                refresh()
                val stop = pendingStop
                pendingStop = null
                if (stop != null) perform(stopping = true, block = stop)
            }
        }
    }

    fun monitorSpindle(controller: ControllerSession, stop: suspend (ControllerSession) -> Unit) {
        check(controller === wire && shutdown == null && head.deviceId in cncHeads)
        monitorOutput(stop)
    }

    fun monitorLaser(controller: ControllerSession, visible: AtomicBoolean) {
        check(controller === wire && shutdown == null && head.deviceId in aimingHeads)
        aiming = visible
        monitorOutput { stopLaser(it) }
    }

    private fun monitorOutput(stop: suspend (ControllerSession) -> Unit) {
        shutdown = stop
        monitor = scope.launch {
            val started = System.nanoTime()
            while (isActive) {
                delay(200)
                val expired = laserArmed && System.nanoTime() - started >= 10_000_000_000L
                if (expired || runCatching { guard() }.isFailure) {
                    stopSpindleOnExit()
                    if (!laserArmed) break
                }
            }
        }
    }

    fun stopSpindleOnExit() {
        val stop = shutdown
        if (stop != null) perform(stopping = true, block = stop)
        else if (busy && head.deviceId in aimingHeads) {
            // Back during laser preflight must invalidate the queued write too.
            pendingStop = { stopLaser(it) }
        }
    }

    fun spindleStopped() {
        monitor?.cancel()
        monitor = null
        shutdown = null
        aiming = null
        pendingStop = null
    }

    suspend fun close() {
        closing = true
        monitor?.cancel()
        observer.cancel()
        operation?.join()
        if (wire.connected) shutdown?.invoke(wire)
        spindleStopped()
    }
}

internal suspend fun MachiningMachine.send(wire: ControllerSession, command: ControllerCommand<Unit>,
    modes: Set<ControllerMode> = setOf(ControllerMode.IDLE), stopping: Boolean = false,
    beforeWrite: () -> Unit = {}) {
    require(command.completion == null)
    val result = command.decodeImmediateResult(wire.request(command.commandSet, command.commandId, command.payload) {
        guard(modes, stopping)
        beforeWrite()
    })
    machiningCheck(result == 0, R.string.mc_command, result)
}
