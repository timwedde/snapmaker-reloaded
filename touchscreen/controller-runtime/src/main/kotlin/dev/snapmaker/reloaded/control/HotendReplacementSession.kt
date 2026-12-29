package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.channels.Channel

enum class HotendReplacementPhase {
    DISCONNECTED, READY, POSITIONING, SET_TEMPERATURES, HEATING, FILAMENT_REMOVAL,
    COOLING, ENTERING_REPLACEMENT, REPLACE_HOTEND, RESTARTING, RECONNECT_REQUIRED,
    COMPLETE, CANCELLED, UNKNOWN,
}

data class HotendReplacementState(
    val phase: HotendReplacementPhase = HotendReplacementPhase.DISCONNECTED,
    val connected: Boolean = false,
    val busy: Boolean = false,
    val powerCutAttempted: Boolean = false,
    val leftTemperature: Int = 200,
    val rightTemperature: Int = 200,
    val controller: ControllerStateReport? = null,
    val product: ProductInfo? = null,
    val head: ModuleInfo? = null,
    val fdm: FdmStatus? = null,
    val dimensions: MachineDimensions? = null,
    val coordinates: CoordinateInfo? = null,
    val faults: FaultObservation? = null,
    val error: String? = null,
    val lastResult: Int? = null,
) {
    val heatingReady: Boolean get() = fdm?.let { value ->
        value.status == 2 && value.extruders.map { it.index }.sorted() == listOf(0, 1) && value.extruders.all {
            val target = if (it.index == 0) leftTemperature else rightTemperature
            it.targetTemperature == target.toDouble() && it.currentTemperature >= target - 5
        }
    } == true
    val coolingReady: Boolean get() = fdm?.let { value ->
        value.status == 2 && value.extruders.map { it.index }.sorted() == listOf(0, 1) && value.extruders.all {
            it.targetTemperature == 0.0 && it.currentTemperature.isFinite() && it.currentTemperature in 0.0..45.0
        }
    } == true
}

private val EXTRUSION_RESTRICTIONS = setOf(0, 1, 2, 8)
private val HOME_RESTRICTIONS = movementRestrictions + 14
private val FILAMENT_REMOVAL_RESTRICTIONS = heatingRestrictions + EXTRUSION_RESTRICTIONS
private val ENTERING_OR_UNKNOWN_PHASES = setOf(HotendReplacementPhase.ENTERING_REPLACEMENT, HotendReplacementPhase.UNKNOWN)
private val IDLE_OR_REPLACING_MODES = setOf(ControllerMode.IDLE, ControllerMode.REPLACING_PARTS)
private val REPLACING_MODES = setOf(ControllerMode.REPLACING_PARTS)
private val IDLE_MODES = setOf(ControllerMode.IDLE)
private val SUPPORTED_BRASS_DIAMETERS = setOf(0.2, 0.4, 0.6, 0.8)

/** Exclusive, operator-driven replacement. Closing never restores power or restarts the controller. */
class HotendReplacementSession(
    private val scope: CoroutineScope,
    private val leaseFactory: () -> ControllerLease,
) {
    constructor(scope: CoroutineScope, transportFactory: () -> ByteTransport,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO) : this(scope, leaseFactory = { ControllerLease.owned(scope, transportFactory, ioDispatcher) })
    private var lease: ControllerLease? = null
    private val lock = Any()
    private val mutableState = MutableStateFlow(HotendReplacementState())
    val state: StateFlow<HotendReplacementState> = mutableState.asStateFlow()
    private var session: ControllerSession? = null
    private var telemetryObserver: Job? = null
    private val gate = SessionActionGate(lock, { session?.abort() })
    private var motionInFlight = false
    private var authorizedFdmReport: Int? = null
    private var interrupted = false
    private var restartDispatched = false
    private var expectedProduct: ProductInfo? = null
    private var expectedHead: ModuleInfo? = null
    private var restrictions = emptySet<Int>()
    private val observations = Channel<Unit>(Channel.CONFLATED)
    private var replacementObserver: Job? = null

    private suspend fun startReplacementObserver() {
        val previous = synchronized(lock) { replacementObserver.also { replacementObserver = null } }
        previous?.cancelAndJoin()
        synchronized(lock) {
            if (gate.closed) return
            replacementObserver = scope.launch {
                for (ignored in observations) {
                    try { action(observeOnly = true) { verifyReplacement(wire()) } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Retain failed readback; the next controller report may resolve it. */ }
                }
            }
        }
    }

    private suspend fun newSession(restartProbe: Boolean = false): ControllerSession {
        lateinit var wire: ControllerSession
        val acquired = leaseFactory()
        lease = acquired
        wire = acquired.controller
        acquired.callbacks(
            onConnected = { synchronized(lock) {
                if (session === wire && !gate.closed) mutableState.value = state.value.copy(connected = true)
            } },
            onLost = { reason -> synchronized(lock) {
                if (session === wire && !gate.closed) {
                    interrupted = !restartDispatched
                    mutableState.value = state.value.copy(connected = false, controller = null,
                        fdm = null, coordinates = null, faults = null,
                        phase = if (restartDispatched) HotendReplacementPhase.RECONNECT_REQUIRED else HotendReplacementPhase.UNKNOWN,
                        error = state.value.error ?: "Connection lost: $reason")
                }
            } },
            onControllerState = { report -> synchronized(lock) {
                if (session === wire && !gate.closed) {
                    val permitted = if (state.value.powerCutAttempted && !restartProbe) {
                        if (state.value.phase in ENTERING_OR_UNKNOWN_PHASES) IDLE_OR_REPLACING_MODES else REPLACING_MODES
                    } else IDLE_MODES
                    if ((!restartDispatched || restartProbe) && (report.mode !in permitted || report.motionQueued && !motionInFlight)) interrupted = true
                    mutableState.value = state.value.copy(controller = report,
                        phase = if (interrupted) HotendReplacementPhase.UNKNOWN else state.value.phase)
                    if (state.value.powerCutAttempted && !restartDispatched && state.value.phase == HotendReplacementPhase.UNKNOWN)
                        observations.trySend(Unit)
                }
            } },
            onFaults = { faults -> synchronized(lock) {
                if (session === wire && !gate.closed) {
                    val phaseRestrictions = when (state.value.phase) {
                        HotendReplacementPhase.READY, HotendReplacementPhase.POSITIONING -> movementRestrictions
                        HotendReplacementPhase.HEATING, HotendReplacementPhase.COOLING, HotendReplacementPhase.ENTERING_REPLACEMENT -> heatingRestrictions
                        HotendReplacementPhase.FILAMENT_REMOVAL -> FILAMENT_REMOVAL_RESTRICTIONS
                        else -> emptySet()
                    }
                    if (blocked(faults, restrictions) || blocked(faults, phaseRestrictions)) interrupted = true
                    mutableState.value = state.value.copy(faults = faults,
                        phase = if (interrupted) HotendReplacementPhase.UNKNOWN else state.value.phase)
                }
            } })
        listOf(MotionCommands.home(HomeAxis.ALL),
            MotionCommands.move(listOf(AxisPosition(MotionAxis.X, FixedPoint(0))), 6000),
            FdmCommands.selectExtruder(0, Extruder.LEFT), SystemCommands.restart())
            .forEach { wire.registerCompletion(checkNotNull(it.completion)) }
        val previousTelemetry = synchronized(lock) { telemetryObserver.also { telemetryObserver = null } }
        previousTelemetry?.cancelAndJoin()
        synchronized(lock) {
            session = wire
            authorizedFdmReport = null
            telemetryObserver = scope.launch {
                wire.fdmReports.collect { packet -> synchronized(lock) {
                    if (!gate.closed && session === wire && wire.connected && packet != null && !state.value.powerCutAttempted && !restartDispatched) {
                        val base = state.value.fdm
                        val report = packet.records.singleOrNull { it.key == state.value.head?.key }
                        val value = if (base != null && report != null) base.copy(extruders = report.extruders) else null
                        mutableState.value = state.value.copy(fdm = value?.takeIf(::validFdm))
                    }
                } }
            }
        }
        return wire
    }

    suspend fun connect() = action(connected = false) {
        check(session == null && state.value.phase == HotendReplacementPhase.DISCONNECTED) { "Use explicit reconnect after restart" }
        startReplacementObserver()
        val wire = newSession()
        try {
            checkNotNull(lease).connect()
            val product = wire.query(ReadOnlyCommands.productInfo())
            check(product.model == 3) { "Hotend replacement requires Artisan model3" }
            val head = onlineHead(wire.query(ReadOnlyCommands.modules()))
            synchronized(lock) { expectedProduct = product; expectedHead = head }
            publish(wire) { copy(product = product, head = head) }
            wire.requireNoRecovery()
            wire.subscribeControllerState()
            freshMode(wire, ControllerMode.IDLE)
            readFdm(wire)
            wire.subscribeFdmTelemetry()
            publish(wire) { copy(phase = HotendReplacementPhase.READY) }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                val runningTelemetry = synchronized(lock) { telemetryObserver.also { telemetryObserver = null } }
                val runningReplacement = synchronized(lock) { replacementObserver.also { replacementObserver = null } }
                runningTelemetry?.cancelAndJoin()
                runningReplacement?.cancelAndJoin()
                wire.abort()
            }
            throw failure
        }
    }

    suspend fun prepare() = action {
        check(state.value.phase == HotendReplacementPhase.READY) { "Replacement was already prepared" }
        val wire = wire()
        synchronized(lock) { restrictions = movementRestrictions }
        readOnlineHead(wire)
        wire.requireNoRecovery()
        // The typed size decoder requires positive unique XYZ lengths and offset words.
        val dimensions = wire.query(ReadOnlyCommands.machineDimensions())
        val destinations = dimensions.lengths.associate { it.axis to it.value / 2.0 }
        publish(wire) { copy(dimensions = dimensions, phase = HotendReplacementPhase.POSITIONING) }
        freshMode(wire, ControllerMode.IDLE)
        var coordinates = wire.query(ReadOnlyCommands.coordinates())
        if (!coordinates.homed) {
            synchronized(lock) { restrictions = HOME_RESTRICTIONS }
            completed(wire, MotionCommands.home(HomeAxis.ALL), ControllerMode.IDLE)
            synchronized(lock) { restrictions = movementRestrictions }
        }
        freshMode(wire, ControllerMode.IDLE)
        ensureMachineCoordinateSystem(wire) { immediate(wire, it) }
        readCoordinates(wire)
        move(wire, listOf(MotionAxis.X, MotionAxis.Y).map { AxisPosition(it, FixedPoint.fromUnits(checkNotNull(destinations[it.wireValue]))) }, 6000)
        move(wire, listOf(AxisPosition(MotionAxis.Z, FixedPoint.fromUnits(checkNotNull(destinations[2])))), 2400)
        publish(wire) { copy(phase = HotendReplacementPhase.SET_TEMPERATURES) }
    }

    suspend fun heat(leftCelsius: Int = 200, rightCelsius: Int = 200) = action {
        check(state.value.phase == HotendReplacementPhase.SET_TEMPERATURES)
        require(listOf(leftCelsius, rightCelsius).all { it in 160..300 && it % 5 == 0 }) { "Unloading temperatures must be160..300°C in5°C increments" }
        val wire = wire()
        synchronized(lock) { restrictions = heatingRestrictions }
        readOnlineHead(wire)
        readFdm(wire)
        freshMode(wire, ControllerMode.IDLE)
        publish(wire) { copy(leftTemperature = leftCelsius, rightTemperature = rightCelsius, phase = HotendReplacementPhase.HEATING) }
        temperature(wire, Extruder.LEFT, leftCelsius)
        temperature(wire, Extruder.RIGHT, rightCelsius)
        val fdm = readFdm(wire)
        check(fdm.extruders.all { it.targetTemperature == (if (it.index == 0) leftCelsius else rightCelsius).toDouble() }) {
            "Unloading target readback mismatch"
        }
    }

    suspend fun confirmHeated() = action {
        check(state.value.phase == HotendReplacementPhase.HEATING)
        val wire = wire()
        synchronized(lock) { restrictions = heatingRestrictions }
        freshMode(wire, ControllerMode.IDLE)
        readOnlineHead(wire)
        readFdm(wire)
        synchronized(lock) {
            check(thermalReadback(wire).extruders.all {
                val target = if (it.index == 0) state.value.leftTemperature else state.value.rightTemperature
                it.targetTemperature == target.toDouble() && it.currentTemperature >= target - 5
            }) { "Both nozzles must freshly reach their selected targets−5°C" }
            publish(wire) { copy(phase = HotendReplacementPhase.FILAMENT_REMOVAL) }
        }
    }

    suspend fun unload(extruder: Extruder) = action {
        check(state.value.phase == HotendReplacementPhase.FILAMENT_REMOVAL)
        val wire = wire()
        synchronized(lock) { restrictions = EXTRUSION_RESTRICTIONS }
        readOnlineHead(wire)
        var fdm = readFdm(wire)
        fun ready() {
            val nozzle = fdm.extruders.single { it.index == extruder.wireValue }
            val target = if (extruder == Extruder.LEFT) state.value.leftTemperature else state.value.rightTemperature
            check(nozzle.targetTemperature == target.toDouble() && nozzle.currentTemperature >= 170 && nozzle.currentTemperature >= target - 5) {
                "Assisted unloading requires a fresh selected nozzle at target−5°C and at least170°C"
            }
        }
        ready()
        freshMode(wire, ControllerMode.IDLE)
        if (fdm.extruders.single { it.index == extruder.wireValue }.activeStatus != 1)
            completed(wire, FdmCommands.selectExtruder(head().key, extruder), ControllerMode.IDLE)
        fdm = readFdm(wire)
        ready()
        check(fdm.extruders.single { it.index == extruder.wireValue }.activeStatus == 1) { "Selected nozzle is not active" }
        freshMode(wire, ControllerMode.IDLE)
        completed(wire, FdmCommands.extrude(head().key, ExtrusionOrder.EXTRUDE_THEN_RETRACT,
            ExtrusionStep(50, 200), ExtrusionStep(100, 150)), ControllerMode.IDLE, readiness = {
                val fresh = thermalReadback(wire).extruders.single { it.index == extruder.wireValue }
                val target = if (extruder == Extruder.LEFT) state.value.leftTemperature else state.value.rightTemperature
                check(fresh.activeStatus == 1 && fresh.targetTemperature == target.toDouble() &&
                    fresh.currentTemperature >= 170 && fresh.currentTemperature >= target - 5) { "Nozzle readiness changed before extrusion dispatch" }
            })
        readFdm(wire)
    }

    /** Operator confirmation is separate from assisted extrusion completion or filament sensor state. */
    suspend fun confirmFilamentCleared() = action {
        check(state.value.phase == HotendReplacementPhase.FILAMENT_REMOVAL && !state.value.powerCutAttempted)
        val wire = wire()
        requestCooling(wire)
    }

    suspend fun enterReplacement() = action {
        check(state.value.phase == HotendReplacementPhase.COOLING && !state.value.powerCutAttempted)
        val wire = wire()
        freshMode(wire, ControllerMode.IDLE)
        readOnlineHead(wire)
        check(readFdm(wire).let { cooled(it) && moduleFans(it, 255) }) { "Both nozzles must be cool with zero targets and module fans enabled" }
        fans(wire, 0)
        val fdm = readFdm(wire)
        check(cooled(fdm) && moduleFans(fdm, 0)) { "Fresh cooldown and fans-off confirmation required" }
        immediate(wire, SystemCommands.enterReplacement(true), readiness = {
            check(cooled(thermalReadback(wire))) { "Nozzle cooldown changed before power-cut dispatch" }
        }, beforeSend = {
            check(!state.value.powerCutAttempted)
            mutableState.value = state.value.copy(phase = HotendReplacementPhase.ENTERING_REPLACEMENT, powerCutAttempted = true)
        })
        verifyReplacement(wire)
    }

    /** A fresh probe may resolve an uncertain entry; it never repeats the power command. */
    suspend fun refresh() = action {
        val wire = wire()
        if (state.value.powerCutAttempted && !restartDispatched) verifyReplacement(wire)
        else { freshMode(wire, ControllerMode.IDLE); readOnlineHead(wire); readFdm(wire) }
    }

    /** This explicit operator confirmation sends restart once. Reconnect remains a separate action. */
    suspend fun confirmReplacementAndRestart() = action {
        check(state.value.phase == HotendReplacementPhase.REPLACE_HOTEND && !restartDispatched)
        val wire = wire()
        verifyReplacement(wire)
        try {
            completed(wire, SystemCommands.restart(), ControllerMode.REPLACING_PARTS, beforeSend = {
                check(!restartDispatched)
                restartDispatched = true
                mutableState.value = state.value.copy(phase = HotendReplacementPhase.RESTARTING)
            })
        } finally {
            if (restartDispatched) {
                synchronized(lock) {
                    if (session === wire) session = null
                    mutableState.value = state.value.copy(connected = false, controller = null, fdm = null,
                        coordinates = null, faults = null, phase = HotendReplacementPhase.RECONNECT_REQUIRED)
                }
                withContext(NonCancellable) { wire.abort() }
            }
        }
    }

    /** Caller must arrange a new transport explicitly. Announcement/cached inventory cannot complete replacement. */
    suspend fun reconnectAndVerify() = action(connected = false) {
        check(restartDispatched && session == null && state.value.phase == HotendReplacementPhase.RECONNECT_REQUIRED)
        val wire = newSession(restartProbe = true)
        try {
            synchronized(lock) { interrupted = false }
            checkNotNull(lease).connect()
            val product = wire.query(ReadOnlyCommands.productInfo())
            check(sameProduct(checkNotNull(expectedProduct), product)) { "Controller identity changed after restart" }
            val head = onlineHead(wire.query(ReadOnlyCommands.modules()))
            check(sameHead(checkNotNull(expectedHead), head)) { "FDM identity changed after restart" }
            publish(wire) { copy(product = product, head = head) }
            wire.requireNoRecovery()
            wire.subscribeControllerState()
            freshMode(wire, ControllerMode.IDLE)
            readFdm(wire)
            publish(wire) { copy(phase = HotendReplacementPhase.COMPLETE) }
        } catch (failure: Throwable) {
            synchronized(lock) {
                if (session === wire) session = null
                mutableState.value = state.value.copy(connected = false, fdm = null, controller = null,
                    phase = HotendReplacementPhase.RECONNECT_REQUIRED)
            }
            withContext(NonCancellable) { wire.abort() }
            throw failure
        }
    }

    suspend fun cancel() = action {
        check(!state.value.powerCutAttempted && !restartDispatched) { "Power has been cut or its outcome is unknown; cancellation cannot restore it" }
        val wire = wire()
        requestCooling(wire, allowInterrupted = true)
        if (cooled(checkNotNull(state.value.fdm))) {
            fans(wire, 0, allowInterrupted = true)
            check(readFdm(wire, allowInterrupted = true).let { cooled(it) && moduleFans(it, 0) }) { "Cancelled cooldown readback changed" }
        }
        synchronized(lock) {
            guard(wire, ControllerMode.IDLE, allowInterrupted = true)
            interrupted = false
            publish(wire) { copy(phase = HotendReplacementPhase.CANCELLED) }
        }
    }

    private suspend fun requestCooling(wire: ControllerSession, allowInterrupted: Boolean = false) {
        synchronized(lock) { restrictions = emptySet() }
        readOnlineHead(wire)
        freshMode(wire, ControllerMode.IDLE, allowInterrupted)
        publish(wire, allowInterrupted) { copy(phase = HotendReplacementPhase.COOLING) }
        fans(wire, 255, allowInterrupted)
        temperature(wire, Extruder.LEFT, 0, allowInterrupted)
        temperature(wire, Extruder.RIGHT, 0, allowInterrupted)
        check(readFdm(wire, allowInterrupted).let { it.extruders.all { nozzle -> nozzle.targetTemperature == 0.0 } && moduleFans(it, 255) }) {
            "Heater-off and cooling fan readback mismatch"
        }
    }

    private suspend fun verifyReplacement(wire: ControllerSession) {
        synchronized(lock) { restrictions = emptySet() }
        freshMode(wire, ControllerMode.REPLACING_PARTS, allowInterrupted = true)
        val retained = wire.query(ReadOnlyCommands.modules()).singleOrNull { sameHead(head(), it) }
        check(retained != null && retained.status == 5 && retained.key == head().key) { "Powered-down FDM must remain registered and offline" }
        val fdm = wire.query(ReadOnlyCommands.fdmStatus(retained.key))
        check(fdm.status == 5) { "Replacement mode requires an offline FDM readback" }
        synchronized(lock) {
            guard(wire, ControllerMode.REPLACING_PARTS, allowInterrupted = true)
            interrupted = false
            mutableState.value = state.value.copy(head = retained, fdm = fdm, phase = HotendReplacementPhase.REPLACE_HOTEND)
        }
    }

    /** Native logical movement may clamp to soft limits; its completion owns the reached position. */
    private suspend fun move(wire: ControllerSession, positions: List<AxisPosition>, speed: Int) {
        freshMode(wire, ControllerMode.IDLE)
        val before = readCoordinates(wire)
        val result = completed(wire, MotionCommands.move(positions, speed), ControllerMode.IDLE)
        check(result.hasMachineXyz() && result.homed) { "Valid homed machine XYZ movement completion required" }
        unchangedOrigins(before, result)
        // Native clamping applies to the whole destination, including unrequested axes.
        val readback = readCoordinates(wire)
        check(result.coordinates.filter { it.axis in 0..2 }.all { axis ->
            readback.coordinates.single { it.axis == axis.axis }.value == axis.value
        }) { "Fresh movement XYZ readback differs from native completion" }
    }

    private fun unchangedOrigins(before: CoordinateInfo, observed: CoordinateInfo) {
        check(observed.sameOriginOffsets(before)) {
            "Machine coordinate origins changed during replacement positioning"
        }
    }

    private suspend fun readCoordinates(wire: ControllerSession): CoordinateInfo = wire.query(ReadOnlyCommands.coordinates()).also {
        check(it.hasMachineXyz() && it.homed) { "Valid homed machine XYZ coordinates are required" }
        state.value.coordinates?.let { previous -> unchangedOrigins(previous, it) }
        publish(wire) { copy(coordinates = it) }
    }
    private suspend fun readOnlineHead(wire: ControllerSession) {
        check(onlineHead(wire.query(ReadOnlyCommands.modules())) == head()) { "FDM changed or went offline" }
    }
    private fun onlineHead(modules: List<ModuleInfo>): ModuleInfo = modules.singleOnlineFdmHead().also {
        check(it.deviceId == 13) { "Replacement requires dual head13" }
    }
    private fun head() = checkNotNull(state.value.head)
    private fun sameHead(a: ModuleInfo, b: ModuleInfo) = a.deviceId == b.deviceId && a.subIndex == b.subIndex &&
        a.serialNumber == b.serialNumber && a.hardwareVersion == b.hardwareVersion
    private fun sameProduct(a: ProductInfo, b: ProductInfo) = a.model == b.model && a.hardwareVersion == b.hardwareVersion &&
        a.serialNumber == b.serialNumber && a.productSerialNumber == b.productSerialNumber
    private fun validFdm(fdm: FdmStatus) = fdm.key == head().key && fdm.status == 2 &&
        validDualExtruders(fdm.extruders, checkFilamentAndActiveRange = true) &&
        fdm.extruders.all { it.currentTemperature >= 0 && it.targetTemperature in 0.0..300.0 &&
            (it.nozzleType == 2 && it.nozzleDiameter == 0.4 || it.nozzleType == 1 && it.nozzleDiameter in SUPPORTED_BRASS_DIAMETERS) }
    private fun cooled(fdm: FdmStatus) = fdm.extruders.all { it.targetTemperature == 0.0 && it.currentTemperature <= 45 }
    private fun moduleFans(fdm: FdmStatus, speed: Int) = listOf(0, 1).all { index ->
        fdm.fans.singleOrNull { it.index == index && it.type == index }?.speed == speed
    }
    private suspend fun readFdm(wire: ControllerSession, allowInterrupted: Boolean = false): FdmStatus {
        val previousReport = wire.fdmReports.value?.sequence
        val value = wire.query(ReadOnlyCommands.fdmStatus(head().key))
        check(validFdm(value)) { "Valid fresh online dual-nozzle identification is required" }
        synchronized(lock) {
            publish(wire, allowInterrupted) { copy(fdm = value) }
            authorizedFdmReport = previousReport
        }
        return value
    }
    /** Dispatch guards inspect reports received after the authorizing full query began. */
    private fun thermalReadback(wire: ControllerSession): FdmStatus {
        var value = checkNotNull(state.value.fdm)
        val packet = wire.fdmReports.value
        if (packet != null && (authorizedFdmReport == null || isNewerSequence(packet.sequence, checkNotNull(authorizedFdmReport)))) {
            val report = checkNotNull(packet.records.singleOrNull { it.key == head().key }) { "Invalid fresh nozzle telemetry" }
            value = value.copy(extruders = report.extruders)
        }
        check(validFdm(value)) { "Fresh nozzle telemetry invalidates thermal authorization" }
        return value
    }
    private suspend fun temperature(wire: ControllerSession, extruder: Extruder, celsius: Int, allowInterrupted: Boolean = false) =
        immediate(wire, FdmCommands.temperature(head().key, extruder, celsius), allowInterrupted = allowInterrupted,
            readiness = { if (celsius > 0) thermalReadback(wire) })
    private suspend fun fans(wire: ControllerSession, speed: Int, allowInterrupted: Boolean = false) {
        for (fan in listOf(FdmFan.LEFT_MODULE, FdmFan.RIGHT_MODULE))
            immediate(wire, FdmCommands.fan(head().key, fan, speed), allowInterrupted = allowInterrupted)
    }
    private fun blocked(faults: FaultObservation?, codes: Set<Int>) = faults.hasBlockedRestriction(codes)
    private suspend fun freshMode(wire: ControllerSession, mode: ControllerMode, allowInterrupted: Boolean = false) {
        wire.nextControllerState()
        synchronized(lock) { guard(wire, mode, allowInterrupted) }
    }
    private fun guard(wire: ControllerSession, mode: ControllerMode, allowInterrupted: Boolean = false) {
        check(!gate.closed && session === wire && wire.connected && gate.operation != null) { "Replacement connection is not reserved" }
        check(allowInterrupted || !interrupted) { "Replacement outcome unknown after interruption" }
        check(!blocked(state.value.faults, restrictions)) { "Controller restrictions block replacement" }
        check(state.value.controller?.let { it.mode == mode && !it.motionQueued } == true) { "Controller must report ${mode.name} without queued motion" }
    }
    private suspend fun immediate(wire: ControllerSession, command: ControllerCommand<Unit>,
        allowInterrupted: Boolean = false, readiness: () -> Unit = {}, beforeSend: () -> Unit = {}) {
        result(wire.immediateCommand(command) {
            synchronized(lock) { guard(wire, ControllerMode.IDLE, allowInterrupted); readiness(); gate.sent = true; beforeSend() }
        })
    }
    private suspend fun <T> completed(wire: ControllerSession, command: ControllerCommand<T>, mode: ControllerMode, readiness: () -> Unit = {}, beforeSend: () -> Unit = {}): T {
        val reply = wire.completedCommand(command,
            guard = { synchronized(lock) { guard(wire, mode); readiness() } },
            beforeSend = { synchronized(lock) {
                gate.sent = true
                motionInFlight = command.commandSet == 1 && (command.commandId == 0x34 || command.commandId == 0x35) ||
                    command.commandSet == 0x10 && (command.commandId == 5 || command.commandId == 9)
                beforeSend()
            } })
        synchronized(lock) { motionInFlight = false }
        result(reply.result)
        return checkNotNull(reply.value) { "Missing replacement command completion" }
    }
    private fun result(value: Int) {
        synchronized(lock) { mutableState.value = state.value.copy(lastResult = value) }
        check(value == 0) { "Controller rejected replacement operation ($value)" }
    }
    private fun wire() = checkNotNull(session)
    private fun publish(wire: ControllerSession, allowInterrupted: Boolean = false, change: HotendReplacementState.() -> HotendReplacementState) = synchronized(lock) {
        check(!gate.closed && session === wire && wire.connected && (allowInterrupted || !interrupted)) { "Replacement readback is no longer owned" }
        mutableState.value = state.value.change()
    }
    private suspend fun action(connected: Boolean = true, observeOnly: Boolean = false, block: suspend () -> Unit) {
        var previousPhase = HotendReplacementPhase.DISCONNECTED
        if (observeOnly && synchronized(lock) {
            gate.closed || gate.operation != null || session?.connected != true ||
                !state.value.powerCutAttempted || restartDispatched || state.value.phase != HotendReplacementPhase.UNKNOWN
        }) return
        gate.run(
            checkStart = {
                if (connected) check(session?.connected == true) { "Replacement is disconnected" }
                previousPhase = state.value.phase
            },
            onStarted = { restrictions = emptySet(); mutableState.value = state.value.copy(busy = true, error = null, lastResult = null) },
            onFailure = { failure ->
                synchronized(lock) {
                    if (gate.sent && !restartDispatched) interrupted = true
                    mutableState.value = state.value.copy(error = failure.message ?: "Replacement failed",
                        phase = if (restartDispatched && state.value.phase != HotendReplacementPhase.COMPLETE) HotendReplacementPhase.RECONNECT_REQUIRED
                            else if (interrupted) HotendReplacementPhase.UNKNOWN
                            else if (!gate.sent) previousPhase else state.value.phase)
                }
            },
            onFinally = { motionInFlight = false; restrictions = emptySet(); mutableState.value = state.value.copy(busy = false) },
            block = block,
        )
    }

    /** Disconnect only. Even after power cut, no command here restores power or retries restart. */
    suspend fun close() {
        var wire: ControllerSession? = null
        var runningTelemetry: Job? = null
        var runningReplacement: Job? = null
        gate.close("Hotend replacement closed during operation",
            onClosing = {
                runningTelemetry = telemetryObserver; telemetryObserver = null
                runningReplacement = replacementObserver; replacementObserver = null
                runningReplacement?.cancel()
                wire = session; session = null
                mutableState.value = state.value.copy(connected = false, controller = null, fdm = null, coordinates = null)
            },
            onAbort = { wire?.abort() },
            onFinally = { hadOperation ->
                runningTelemetry?.cancelAndJoin()
                if (!hadOperation) lease?.close()
                runningReplacement?.join(); observations.close()
            },
        )
    }
}
