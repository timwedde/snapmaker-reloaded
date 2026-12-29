package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.EnclosureCommands
import dev.snapmaker.reloaded.controller.SystemCommands
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.machine.EmergencyObserver
import dev.snapmaker.reloaded.machine.EmergencyObservation
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class EmergencyStopPhase { DISCONNECTED, OBSERVING, RESTARTING, RECONNECT_REQUIRED, COMPLETE, UNKNOWN }
data class EmergencyStopState(
    val phase: EmergencyStopPhase = EmergencyStopPhase.DISCONNECTED,
    val connected: Boolean = false,
    val busy: Boolean = false,
    val pressed: Boolean? = null,
    val product: ProductInfo? = null,
    val controller: ControllerStateReport? = null,
    val error: String? = null,
)

/** Observes the physical input and owns one explicit restart. Release is not operator safety confirmation.
 * No print checkpoint is queried, erased or reconstructed by this workflow.
 */
class EmergencyStopSession(
    private val scope: CoroutineScope,
    private val leaseFactory: () -> ControllerLease,
) {
    constructor(scope: CoroutineScope, transportFactory: () -> ByteTransport,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO) : this(scope, leaseFactory = { ControllerLease.owned(scope, transportFactory, ioDispatcher) })
    private var lease: ControllerLease? = null
    private val lock = Any()
    private val mutableState = MutableStateFlow(EmergencyStopState())
    val state = mutableState.asStateFlow()
    private var session: ControllerSession? = null
    private var operation: Job? = null
    private var closed = false
    private var restartDispatched = false
    private var newEmergency = false
    private var expectedProduct: ProductInfo? = null
    private var emergencyFaults = emptySet<MachineFault>()
    private var faultVersion = 0L
    private var releaseVersion: Long? = null
    private val actions = Mutex()
    private val observations = Channel<Unit>(Channel.CONFLATED)
    // Existing controller-report cadence drives observation; no extra timer or automatic restart.
    private var observer: Job? = null

    private suspend fun startObserver() {
        val previous = synchronized(lock) { observer.also { observer = null } }
        previous?.cancelAndJoin()
        synchronized(lock) {
            if (closed) return
            observer = scope.launch {
                for (ignored in observations) {
                    try { action(observeOnly = true) { readButton(checkNotNull(session)) } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* The state retains the query failure; restart still requires fresh release. */ }
                }
            }
        }
    }

    private fun newSession(): ControllerSession {
        lateinit var wire: ControllerSession
        val reconnecting = restartDispatched
        val acquired = leaseFactory()
        lease = acquired
        wire = acquired.controller
        acquired.callbacks(
            onConnected = { synchronized(lock) {
                if (session === wire && !closed) mutableState.value = state.value.copy(connected = true)
            } },
            onLost = { reason -> synchronized(lock) {
                if (session === wire && !closed) {
                    releaseVersion = null
                    mutableState.value = state.value.copy(connected = false, pressed = null, controller = null,
                        phase = if (restartDispatched) EmergencyStopPhase.RECONNECT_REQUIRED else EmergencyStopPhase.UNKNOWN,
                        error = state.value.error ?: reason)
                }
            } },
            onControllerState = { report -> synchronized(lock) {
                if (session === wire && !closed) {
                    mutableState.value = state.value.copy(controller = report)
                    if (state.value.phase == EmergencyStopPhase.OBSERVING) observations.trySend(Unit)
                }
            } },
            onFaults = { faults -> synchronized(lock) {
                if (session === wire && !closed) {
                    val observed = faults.faults.filter { it.owner == 517 }.toSet()
                    if (observed != emergencyFaults) {
                        if (reconnecting && observed.isNotEmpty()) newEmergency = true
                        faultVersion++
                        releaseVersion = null
                        mutableState.value = state.value.copy(pressed = null, error = "Emergency input changed; waiting for a current button reading")
                    }
                    emergencyFaults = observed
                }
            } })
        wire.registerCompletion(checkNotNull(SystemCommands.restart().completion))
        synchronized(lock) { session = wire; emergencyFaults = emptySet(); releaseVersion = null }
        return wire
    }

    suspend fun connect() = action {
        check(session == null && state.value.phase == EmergencyStopPhase.DISCONNECTED) { "Close this workflow before connecting again" }
        startObserver()
        val wire = newSession()
        try {
            checkNotNull(lease).connect()
            val product = identify(wire)
            synchronized(lock) { expectedProduct = product }
            wire.subscribeControllerState()
            wire.nextControllerState()
            readButton(wire)
            publish(wire) { copy(phase = EmergencyStopPhase.OBSERVING, product = product) }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                val running = synchronized(lock) { observer.also { observer = null } }
                running?.cancelAndJoin()
                wire.abort()
            }
            throw failure
        }
    }

    suspend fun refresh() = action {
        check(!restartDispatched && state.value.phase == EmergencyStopPhase.OBSERVING)
        val wire = checkNotNull(session)
        requireEmergencyModule(wire)
        wire.nextControllerState()
        readButton(wire)
    }

    suspend fun restart() = action {
        check(!restartDispatched && state.value.phase == EmergencyStopPhase.OBSERVING) { "A dispatched restart cannot be replayed" }
        val wire = checkNotNull(session)
        requireEmergencyModule(wire)
        readButton(wire)
        try {
            // Power removal can precede mode11; native restart has no controller-mode prerequisite.
            val reply = wire.completedCommand(SystemCommands.restart(), guard = { synchronized(lock) {
                guard(wire)
                check(state.value.pressed == false && releaseVersion == faultVersion) { "Fresh released emergency input is required" }
            } }, beforeSend = { synchronized(lock) {
                check(!restartDispatched)
                restartDispatched = true
                mutableState.value = state.value.copy(phase = EmergencyStopPhase.RESTARTING)
            } })
            check(reply.result == 0) { "Controller rejected restart (${reply.result})" }
        } finally {
            if (restartDispatched) withContext(NonCancellable) {
                synchronized(lock) { if (session === wire) session = null }
                try { wire.abort() } finally { synchronized(lock) {
                    releaseVersion = null
                    mutableState.value = state.value.copy(connected = false, pressed = null, controller = null,
                        phase = EmergencyStopPhase.RECONNECT_REQUIRED)
                } }
            }
        }
    }

    /** Fresh product, virtual emergency module, idle state and GPIO observation are all required. */
    suspend fun reconnectAndVerify() = action {
        check(restartDispatched && session == null && state.value.phase == EmergencyStopPhase.RECONNECT_REQUIRED)
        synchronized(lock) { check(!newEmergency) { "A new emergency was observed; close this workflow before handling it" } }
        val wire = newSession()
        try {
            checkNotNull(lease).connect()
            val product = identify(wire)
            val expected = checkNotNull(expectedProduct)
            check(product.model == expected.model && product.hardwareVersion == expected.hardwareVersion &&
                product.serialNumber == expected.serialNumber && product.productSerialNumber == expected.productSerialNumber) {
                "Controller identity changed after restart"
            }
            wire.subscribeControllerState()
            val report = wire.nextControllerState()
            check(report.mode == ControllerMode.IDLE && !report.motionQueued) { "Fresh idle controller state is required after restart" }
            check(!readButton(wire)) { "A new emergency was observed after restart; close this guide before handling it" }
            // Stock restarts the app here; Enclosure.init() then sets lighting to 100%.
            for (module in wire.query(ReadOnlyCommands.modules()).filter { it.deviceId in setOf(5, 16) }) {
                check(module.status == 2) { "Enclosure is not online after restart" }
                val result = wire.immediateCommand(EnclosureCommands.light(module.key, 100)) {
                    synchronized(lock) { verifyRestart(wire) }
                }
                check(result == 0) { "Enclosure lighting restoration failed ($result)" }
                val enclosure = wire.query(ReadOnlyCommands.enclosureStatus(module.key))
                check(enclosure.status == 2 && enclosure.lightLevel == 100) { "Enclosure lighting was not restored" }
            }
            publish(wire) {
                verifyRestart(wire)
                copy(product = product, phase = EmergencyStopPhase.COMPLETE)
            }
        } catch (failure: Throwable) {
            synchronized(lock) { if (session === wire) session = null }
            withContext(NonCancellable) { wire.abort() }
            synchronized(lock) {
                releaseVersion = null
                mutableState.value = state.value.copy(connected = false, pressed = null, controller = null,
                    phase = if (newEmergency) EmergencyStopPhase.UNKNOWN else EmergencyStopPhase.RECONNECT_REQUIRED)
            }
            throw failure
        }
    }

    private fun verifyRestart(wire: ControllerSession) {
        guard(wire)
        check(!newEmergency && releaseVersion == faultVersion) { "A new emergency interrupted restart verification; close this workflow before handling it" }
        check(state.value.controller?.let { it.mode == ControllerMode.IDLE && !it.motionQueued } == true) {
            "Controller left idle during restart verification"
        }
    }

    private suspend fun identify(wire: ControllerSession): ProductInfo {
        val product = wire.query(ReadOnlyCommands.productInfo())
        check(product.model == 3) { "Emergency stop recovery requires Artisan model3" }
        requireEmergencyModule(wire)
        return product
    }
    private suspend fun requireEmergencyModule(wire: ControllerSession) {
        check(wire.query(ReadOnlyCommands.modules()).count { it.deviceId == 517 } == 1) { "Exactly one emergency stop module is required" }
    }
    private suspend fun readButton(wire: ControllerSession): Boolean {
        val version = synchronized(lock) { guard(wire); releaseVersion = null; faultVersion }
        try {
            val pressed = wire.query(ReadOnlyCommands.emergencyStopPressed())
            publish(wire) {
                check(version == faultVersion) { "Emergency input changed during observation; wait for a current button reading" }
                if (restartDispatched && pressed) newEmergency = true
                releaseVersion = version.takeUnless { pressed }
                scope.coroutineContext[EmergencyObserver]?.onEmergency?.invoke(EmergencyObservation(pressed))
                copy(pressed = pressed, error = null)
            }
            return pressed
        } catch (failure: Throwable) {
            synchronized(lock) {
                if (session === wire && !closed) mutableState.value = state.value.copy(pressed = null)
            }
            throw failure
        }
    }
    private fun guard(wire: ControllerSession) {
        check(!closed && session === wire && wire.connected && operation != null) { "Emergency stop connection is unavailable" }
    }
    private fun publish(wire: ControllerSession, change: EmergencyStopState.() -> EmergencyStopState) = synchronized(wire) {
        synchronized(lock) {
            guard(wire)
            mutableState.value = state.value.change()
        }
    }
    private suspend fun action(observeOnly: Boolean = false, block: suspend () -> Unit): Unit = actions.withLock {
        if (observeOnly && synchronized(lock) { closed || state.value.phase != EmergencyStopPhase.OBSERVING }) return@withLock
        val owner = checkNotNull(currentCoroutineContext()[Job])
        synchronized(lock) {
            check(!closed && operation == null) { "Emergency stop workflow is busy or closed" }
            operation = owner
            if (!observeOnly) mutableState.value = state.value.copy(busy = true, error = null)
        }
        try { block() }
        catch (failure: Throwable) {
            synchronized(lock) { mutableState.value = state.value.copy(error = failure.message ?: "Emergency stop action failed") }
            throw failure
        } finally { synchronized(lock) { operation = null; mutableState.value = state.value.copy(busy = false) } }
    }

    /** Disconnect only. Closing never restarts the machine or touches print recovery. */
    suspend fun close() {
        val (owner, wire, runningObserver) = synchronized(lock) {
            if (closed) return
            closed = true
            val obs = observer
            observer = null
            val owned = Triple(operation, session, obs)
            session = null
            releaseVersion = null
            mutableState.value = state.value.copy(connected = false, pressed = null, controller = null)
            owned
        }
        withContext(NonCancellable) {
            runningObserver?.cancel()
            if (owner != null) {
                owner.cancel(CancellationException("Emergency stop workflow closed"))
                wire?.abort()
                owner.join()
            } else lease?.close()
            runningObserver?.join()
            observations.close()
        }
    }
}
