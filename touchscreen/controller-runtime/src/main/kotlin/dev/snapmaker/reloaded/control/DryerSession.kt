package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private fun DryerReadings.hasStockTargets() =
    DryerTemperature.entries.any { it.celsius == targetTemperature } &&
        targetSeconds in 1800L..86400L && targetSeconds % 1800L == 0L

data class DryerState(
    val connected: Boolean = false,
    val busy: Boolean = false,
    val module: ModuleInfo? = null,
    val dryer: DryerStatus? = null,
    val controller: ControllerStateReport? = null,
    val faults: FaultObservation? = null,
    val requestedHeating: Boolean? = null,
    val lastResult: Int? = null,
    val error: String? = null,
) {
    val canControl: Boolean get() = connected && !busy && module?.status == 2 && dryer?.status == 2 &&
        dryer.readings.heaterPower == 1 && faults?.faults?.none { it.owner == 17 } != false &&
        controller?.let { it.mode == ControllerMode.IDLE && !it.motionQueued } == true
    val canSetTargets: Boolean get() = canControl && dryer?.readings?.heating == 0 && requestedHeating == null
    val canStart: Boolean get() = canSetTargets && dryer?.readings?.hasStockTargets() == true
}

/** Keyless telemetry triggers fresh inventory/query observations, never output writes.
 * Acceptance is distinct from heating feedback. Leaving does not stop the dryer.
 */
class DryerSession(private val scope: CoroutineScope, private val session: ControllerSession) {
    private val mutableState = MutableStateFlow(DryerState())
    val state: StateFlow<DryerState> = mutableState.asStateFlow()
    private val serial = Mutex()
    private val gate = SessionActionGate(session, session::abort)
    private var observer: Job? = null
    private var attached = false
    private var expectedModule: ModuleInfo? = null
    private var reportsBeforeReadback: TelemetryReport<DryerReadings>? = null
    private val events = ControllerSession.Events(
        onLost = { reason -> update { copy(connected = false, module = null, dryer = null,
            controller = null, faults = null, error = "Connection lost: $reason") } },
        onControllerState = { report -> update { copy(controller = report) } },
        onFaults = { faults -> update { copy(faults = faults) } },
    )

    suspend fun attach() = action(attaching = true) {
        session.attachStage(events, isAttached = { attached }, onAttach = {
            synchronized(session) {
                attached = true
                check(!gate.closed && session.connected) { "Dryer disconnected during attachment" }
                mutableState.value = state.value.copy(connected = true, faults = session.faults.value)
            }
        }, rollback = {
            observer?.cancelAndJoin()
            attached = false; update { copy(connected = false) }
        }) {
            session.subscribeControllerState()
            readback()
            session.subscribeDryerTelemetry()
            observer = scope.launch {
                session.dryerReports.collect { packet ->
                    if (packet != null) serial.withLock {
                        if (synchronized(session) { attached && !gate.closed && session.connected }) {
                            try {
                                // Multiple keyless blocks cannot authorize a single module.
                                check(packet.records.size == 1) { "Ambiguous dryer telemetry" }
                                val reported = packet.records[0]
                                val unchanged = synchronized(session) {
                                    val current = state.value
                                    current.module != null && current.dryer != null &&
                                        current.requestedHeating == null && reported == current.dryer.readings
                                }
                                if (unchanged) synchronized(session) { reportsBeforeReadback = packet }
                                else readback()
                            } catch (failure: Exception) {
                                if (failure is CancellationException) throw failure
                                update { copy(module = null, dryer = null, error = failure.message ?: "Dryer observation failed") }
                            }
                        }
                    }
                }
            }
        }
    }

    suspend fun refresh() = action { readback() }

    suspend fun setTemperature(temperature: DryerTemperature) = action {
        write(DryerCommands.temperature(prepareWrite(target = true), temperature), target = true)
        check(state.value.dryer?.readings?.targetTemperature == temperature.celsius) { "Dryer temperature readback mismatch" }
    }

    suspend fun setDuration(seconds: Int) = action {
        require(seconds in 1800..86400 && seconds % 1800 == 0) { "Dryer duration must be 0.5–24 hours in half-hour steps" }
        write(DryerCommands.duration(prepareWrite(target = true), seconds), target = true)
        check(state.value.dryer?.readings?.targetSeconds == seconds.toLong()) { "Dryer duration readback mismatch" }
    }

    suspend fun setHeating(enabled: Boolean) = action {
        check(state.value.requestedHeating != enabled) { "Heating request is still awaiting controller feedback" }
        val key = prepareWrite(target = false, heating = enabled)
        write(DryerCommands.heating(key, enabled), target = false, heating = enabled)
    }

    private suspend fun prepareWrite(target: Boolean, heating: Boolean? = null): Int {
        readback()
        session.nextControllerState()
        synchronized(session) { guard(target, heating) }
        return checkNotNull(state.value.module).key
    }

    private suspend fun write(command: ControllerCommand<Unit>, target: Boolean, heating: Boolean? = null) {
        val result = session.immediateCommand(command) {
            synchronized(session) {
                guard(target, heating)
                if (heating == true) {
                    val readings = checkNotNull(state.value.dryer).readings
                    check(readings.heating == 0 && state.value.requestedHeating == null &&
                        readings.hasStockTargets()) {
                        "Confirm stopped heating and stock temperature/duration settings before starting"
                    }
                }
                gate.sent = true
                if (heating != null) mutableState.value = state.value.copy(requestedHeating = heating)
            }
        }
        update { copy(lastResult = result, requestedHeating = if (result != 0 && heating != null) null else requestedHeating) }
        // A failed target CAN send can still alter controller RAM. Observe even on rejection.
        readback()
        check(result == 0) { "Controller rejected dryer operation ($result)" }
    }

    private fun guard(target: Boolean, heating: Boolean?) {
        check(attached && !gate.closed && session.connected && gate.operation != null) { "Dryer attachment is unavailable" }
        requireFreshIdleReport(session)
        val current = state.value
        check(session.faults.value?.faults?.none { it.owner == 17 } != false) { "Observed dryer fault blocks control" }
        check(current.module?.status == 2 && current.dryer?.status == 2 && current.dryer.key == current.module.key) { "Fresh online dryer identification required" }
        check(current.dryer.readings.heaterPower == 1) { "Dryer heater power is unavailable" }
        val latest = session.dryerReports.value
        if (latest !== reportsBeforeReadback && latest != null) {
            // Keyless feedback may revoke permission, but never supplies identity or grants it.
            val reported = checkNotNull(latest.records.singleOrNull()) { "Ambiguous dryer telemetry" }
            val observed = current.dryer.readings
            check(reported.heaterPower == 1 && reported.heating in 0..1 && reported.cover in 0..1 &&
                (!(target || heating == true) || reported.heating == observed.heating &&
                    reported.targetTemperature == observed.targetTemperature && reported.targetSeconds == observed.targetSeconds)) {
                "Dryer feedback changed during preparation; wait for current readings"
            }
        }
        if (target) check(current.dryer.readings.heating == 0 && current.requestedHeating == null) { "Stop and confirm dryer heating before changing targets" }
    }

    private suspend fun readback() {
        val reports = session.dryerReports.value
        try {
            check(session.query(ReadOnlyCommands.productInfo()).model == 3) { "Dryer controls require Artisan model3" }
            val modules = session.query(ReadOnlyCommands.modules())
            val module = checkNotNull(modules.filter { it.deviceId == 17 }.singleOrNull()) { "Exactly one dryer is required" }
            check(modules.count { it.key == module.key } == 1) { "Ambiguous dryer module key" }
            check(module.status == 2) { "Dryer is offline" }
            check(expectedModule == null || module == expectedModule) { "Dryer identity changed" }
            val dryer = session.query(ReadOnlyCommands.dryerStatus(module.key))
            check(dryer.key == module.key && dryer.status == 2) { "Dryer query identity or online status mismatch" }
            check(dryer.readings.heating in 0..1 && dryer.readings.cover in 0..1 && dryer.readings.heaterPower in 0..1) {
                "Unknown dryer heating, cover or power feedback"
            }
            synchronized(session) {
                check(attached && !gate.closed && session.connected) { "Dryer observation is no longer owned" }
                expectedModule = module
                reportsBeforeReadback = reports
                val pending = state.value.requestedHeating
                val confirmed = pending != null && dryer.readings.heating == if (pending) 1 else 0
                mutableState.value = state.value.copy(module = module, dryer = dryer,
                    controller = session.controllerReports.value?.records?.singleOrNull(),
                    requestedHeating = if (confirmed) null else pending)
            }
        } catch (failure: Exception) {
            update { copy(module = null, dryer = null) }
            throw failure
        }
    }

    private fun update(change: DryerState.() -> DryerState) = synchronized(session) { mutableState.value = state.value.change() }

    private suspend fun action(attaching: Boolean = false, block: suspend () -> Unit) = gate.run(
        checkStart = {
            check(session.connected) { "Dryer closed, disconnected or another action pending" }
            check(if (attaching) !attached else attached) { "Dryer attachment mismatch" }
        },
        onStarted = { mutableState.value = state.value.copy(busy = true, error = null, lastResult = null) },
        onFailure = { failure -> update { copy(error = failure.message ?: "Dryer operation failed") } },
        onFinally = { mutableState.value = state.value.copy(busy = false) },
        block = { serial.withLock { block() } },
    )

    suspend fun detach() = gate.close("Dryer detached during operation", onFinally = {
        observer?.cancelAndJoin()
        if (synchronized(session) { attached }) session.detach(events)
        update { attached = false; copy(connected = false, module = null, dryer = null, controller = null, faults = null, requestedHeating = null) }
    })
}
