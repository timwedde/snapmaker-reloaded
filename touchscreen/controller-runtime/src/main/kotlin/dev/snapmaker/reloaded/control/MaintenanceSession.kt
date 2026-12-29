package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class PurifierAutomation(val autoStart: Boolean, val stopDelaySeconds: Int)

data class FdmAccessorySettings(
    val enclosure: EnclosureStatus?,
    val purifier: PurifierStatus?,
    val automation: Map<AccessoryWorkType, PurifierAutomation>,
) {
    val purifierAutoStart get() = automation[AccessoryWorkType.FDM]?.autoStart
    val purifierStopDelaySeconds get() = automation[AccessoryWorkType.FDM]?.stopDelaySeconds
}

/** Controller RAM readback, not physical calibration or durable module storage. */
data class FdmMaintenanceOffsets(
    val liveZ: Map<Extruder, FixedPoint>,
    val rightNozzle: Map<MotionAxis, FixedPoint>?,
)

data class MaintenanceState(
    val connected: Boolean = false,
    val busy: Boolean = false,
    val controller: ControllerStateReport? = null,
    val modules: List<ModuleInfo> = emptyList(),
    val head: ModuleInfo? = null,
    val fdm: FdmStatus? = null,
    val bed: BedStatus? = null,
    val coordinates: CoordinateInfo? = null,
    val error: String? = null,
    val lastResult: Int? = null,
    val faults: FaultObservation? = null,
    val accessories: FdmAccessorySettings? = null,
    val offsets: FdmMaintenanceOffsets? = null,
)

/** Exclusive idle FDM operations. Results describe controller software, not physical motion. */
class MaintenanceSession(
    private val scope: CoroutineScope,
    private val lease: ControllerLease,
) {
    constructor(scope: CoroutineScope, transportFactory: () -> ByteTransport,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO) : this(scope, ControllerLease.owned(scope, transportFactory, ioDispatcher))
    private val mutableState = MutableStateFlow(MaintenanceState())
    val state: StateFlow<MaintenanceState> = mutableState.asStateFlow()
    private val session = lease.controller
    private val gate = SessionActionGate(session, session::abort)
    private var confirmedFdm: FdmStatus? = null
    private var bedModule: ModuleInfo? = null
    private var accessoryModules: List<ModuleInfo>? = null
    private var offsetHead: ModuleInfo? = null
    init { lease.callbacks(
        onFaults = { faults -> mutableState.value = state.value.copy(faults = faults) },
        onConnected = { mutableState.value = mutableState.value.copy(connected = true) },
        onLost = { reason ->
            confirmedFdm = null
            bedModule = null
            accessoryModules = null
            offsetHead = null
            mutableState.value = mutableState.value.copy(connected = false, controller = null,
                modules = emptyList(), head = null, fdm = null, bed = null, coordinates = null, faults = null, accessories = null, offsets = null,
                error = if (gate.sent) "Operation outcome unknown: $reason" else mutableState.value.error ?: "Maintenance connection closed: $reason")
        }) }

    private var reportObserver: Job? = null

    init {
        session.registerCompletion(checkNotNull(MotionCommands.home(HomeAxis.ALL).completion))
        session.registerCompletion(checkNotNull(MotionCommands.move(listOf(AxisPosition(MotionAxis.X, FixedPoint(0))), 1800).completion))
        session.registerCompletion(checkNotNull(FdmCommands.selectExtruder(0, Extruder.LEFT).completion))
        session.registerCompletion(checkNotNull(CalibrationCommands.liveZOffset(0, Extruder.LEFT, FixedPoint(0)).completion))
    }

    private suspend fun startReportObserver() {
        reportObserver?.cancelAndJoin()
        reportObserver = scope.launch {
            launch {
                session.controllerReports.collect { report ->
                    synchronized(session) {
                        mutableState.value = state.value.copy(controller =
                            if (!gate.closed && session.connected) report?.records?.singleOrNull() else null)
                    }
                }
            }
            launch {
                session.bedReports.collect { packet ->
                    synchronized(session) {
                        if (packet != null && !gate.closed && session.connected && !state.value.busy) {
                            val module = bedModule
                            val report = packet.records.singleOrNull { it.key == module?.key }
                            mutableState.value = state.value.copy(bed =
                                report?.takeIf { module != null && validBed(module, it) })
                        }
                    }
                }
            }
            launch {
                session.fdmReports.collect { packet ->
                    synchronized(session) {
                        if (packet != null && !gate.closed && session.connected && !state.value.busy) {
                            val head = state.value.head
                            val report = packet.records.singleOrNull { it.key == head?.key }
                            val value = if (head != null && report != null && validExtruders(head, report.extruders))
                                confirmedFdm?.copy(extruders = report.extruders) else null
                            if (value != null) confirmedFdm = value
                            mutableState.value = state.value.copy(fdm = value)
                        }
                    }
                }
            }
        }
    }

    suspend fun connect() = action(requireConnected = false) {
        try {
            startReportObserver()
            lease.connect()
            session.subscribeControllerState()
            observe()
            if (state.value.coordinates?.coordinateSystem != 0) {
                freshIdle()
                immediate(MotionCommands.coordinateSystem(CoordinateSystem.MACHINE), emptySet())
                check(readCoordinates().coordinateSystem == 0) { "Machine coordinate selection was not confirmed" }
            }
            session.subscribeFdmTelemetry()
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                reportObserver?.cancelAndJoin()
                reportObserver = null
                lease.close()
            }
            throw failure
        }
    }

    suspend fun refresh() = action { observe() }

    suspend fun refreshOffsets() = offsetAction {
        val head = observe()
        freshIdle()
        val offsets = readOffsets(head)
        updateObservation { offsetHead = head; copy(offsets = offsets) }
    }

    suspend fun setLiveZOffset(extruder: Extruder, value: FixedPoint) = offsetAction {
        val commandHead = checkNotNull(offsetHead) { "Current offset readback is required before changing offsets" }
        val baseline = checkNotNull(state.value.offsets) { "Current offset readback is required before changing offsets" }
        val command = CalibrationCommands.liveZOffset(commandHead.key, extruder, value)
        val head = offsetWriteBaseline(commandHead, baseline)
        val previous = checkNotNull(baseline.liveZ[extruder]) { "No selected nozzle on this toolhead" }
        if (previous == value) return@offsetAction
        val initial = checkNotNull(state.value.coordinates)
        freshIdle()
        // This query is immediately before dispatch. Later telemetry must agree with its active nozzle.
        val reports = session.fdmReports.value
        val status = readFdm(head)
        val activeNozzle = active(status)
        val movesActiveNozzle = activeNozzle == extruder.wireValue
        if (movesActiveNozzle) validateJogCoordinates(initial)
        val reply = session.completedCommand(command, guard = {
            guardIdle(); guardRestrictions(if (movesActiveNozzle) setOf(0, 2, 8) else emptySet())
            guardActiveNozzle(head, activeNozzle, reports)
        }, beforeSend = { gate.sent = true })
        result(reply.result)
        checkNotNull(reply.value) { "Missing live Z completion" }
        val observed = readOffsets(head)
        check(observed == baseline.copy(liveZ = baseline.liveZ + (extruder to nativeOffsetReadback(value)))) {
            "Live Z offset readback mismatch"
        }
        check(active(readFdm(head)) == activeNozzle) { "Active nozzle changed during live Z write" }
        val coordinates = readCoordinates()
        if (movesActiveNozzle) {
            requireStableFrame(initial, coordinates)
            for (axis in listOf(MotionAxis.X, MotionAxis.Y, MotionAxis.Z)) {
                check(jogPosition(coordinates, axis) == jogPosition(initial, axis)) {
                    "Live Z write did not restore logical coordinates"
                }
            }
        }
        updateObservation { copy(offsets = observed) }
    }

    suspend fun setRightNozzleOffset(axis: MotionAxis, value: FixedPoint) = offsetAction {
        require(axis == MotionAxis.X || axis == MotionAxis.Y) { "Numeric right-nozzle offsets support X and Y only" }
        val expectedHead = checkNotNull(offsetHead) { "Current offset readback is required before changing offsets" }
        val baseline = checkNotNull(state.value.offsets) { "Current offset readback is required before changing offsets" }
        check(expectedHead.deviceId == 13) { "Right-nozzle offsets require a dual FDM toolhead" }
        val command = FdmCommands.rightNozzleOffset(expectedHead.key, axis, value)
        val head = offsetWriteBaseline(expectedHead, baseline)
        val previous = checkNotNull(baseline.rightNozzle)
        if (previous[axis] == value) return@offsetAction
        freshIdle()
        immediate(command, emptySet())
        val observed = readOffsets(head)
        check(observed == baseline.copy(rightNozzle = previous + (axis to nativeOffsetReadback(value)))) {
            "Right-nozzle offset readback mismatch"
        }
        updateObservation { copy(offsets = observed) }
    }

    private suspend fun offsetAction(block: suspend () -> Unit) = action {
        try { block() }
        catch (failure: Throwable) {
            update { offsetHead = null; copy(offsets = null) }
            throw failure
        }
    }

    private suspend fun offsetWriteBaseline(expectedHead: ModuleInfo, baseline: FdmMaintenanceOffsets): ModuleInfo {
        val head = observe()
        check(head == expectedHead) { "Toolhead identity changed; current offsets are unavailable" }
        check(readOffsets(head) == baseline) { "Offsets changed; the previous values cannot authorize this write" }
        return head
    }

    private suspend fun readOffsets(head: ModuleInfo): FdmMaintenanceOffsets {
        val reply = session.query(CalibrationCommands.liveZOffsets(head.key))
        check(reply.result == 0) { "Controller rejected live Z offset query (${reply.result})" }
        val live = checkNotNull(reply.value)
        val expected = if (head.deviceId == 13) listOf(0, 1) else listOf(0)
        check(live.map { it.extruder }.sorted() == expected && live.all { it.millimeters in -0.5..0.5 }) {
            "Invalid live Z offsets"
        }
        val right = if (head.deviceId == 13) session.query(ReadOnlyCommands.rightNozzleOffsets(head.key)).associate {
            MotionAxis.entries.single { axis -> axis.wireValue == it.axis } to FixedPoint.fromUnits(it.value)
        } else null
        check(session.query(ReadOnlyCommands.modules()).singleOrNull { it.status == 2 && it.deviceId in setOf(0, 13) } == head) {
            "Toolhead identity changed during offset readback"
        }
        return FdmMaintenanceOffsets(live.associate { Extruder.entries[it.extruder] to FixedPoint.fromUnits(it.millimeters) }, right)
    }

    private fun guardActiveNozzle(head: ModuleInfo, expected: Int, previous: TelemetryReport<FdmExtruderReport>?) {
        val current = session.fdmReports.value
        if (current !== previous) {
            val report = current?.records?.singleOrNull { it.key == head.key }
            check(report != null && validExtruders(head, report.extruders) &&
                report.extruders.single { it.activeStatus == 1 }.index == expected) {
                "Active nozzle changed before live Z dispatch"
            }
        }
    }

    /** Poll only while Control is visible. A read must never clear a rejected command or replay it. */
    suspend fun pollControl(accessoryId: Int?) = action(background = true) {
        val inventory = session.query(ReadOnlyCommands.modules())
        val bed = inventory.singleOrNull { it.status == 2 && it.deviceId == 515 }
        if (inventory != state.value.modules || bed != bedModule || state.value.head == null ||
            state.value.coordinates == null || state.value.fdm == null || bed != null && state.value.bed == null) {
            observe()
            session.subscribeFdmTelemetry()
        }
        val modules = onlineAccessories(state.value.modules)
        val current = state.value.accessories
        if (current == null || modules != accessoryModules) {
            val settings = readAccessories(modules)
            updateObservation { accessoryModules = modules; copy(accessories = settings) }
        } else {
            val module = modules.singleOrNull { it.deviceId == accessoryId } ?: return@action
            val settings = when (accessoryId) {
                7 -> current.copy(purifier = readPurifier(module))
                16 -> current.copy(enclosure = readEnclosure(module))
                else -> return@action
            }
            updateObservation { copy(accessories = settings) }
        }
    }

    suspend fun refreshAccessorySettings() = accessoryAction {
        val modules = accessoryInventory()
        val settings = readAccessories(modules)
        updateObservation { accessoryModules = modules; copy(accessories = settings) }
    }

    suspend fun setEnclosureLight(enabled: Boolean) = setAccessory(16,
        command = { EnclosureCommands.light(it.key, if (enabled) 100 else 0) },
        confirmed = { it.enclosure?.lightLevel == if (enabled) 100 else 0 })

    suspend fun setEnclosureFan(enabled: Boolean) = setAccessory(16,
        command = { EnclosureCommands.fan(it.key, if (enabled) 100 else 0) },
        confirmed = { it.enclosure?.fanSpeed == if (enabled) 100 else 0 })

    suspend fun setEnclosureDoorDetection(type: AccessoryWorkType, enabled: Boolean) = setAccessory(16,
        command = { EnclosureCommands.doorDetection(it.key, type, enabled) },
        confirmed = { it.enclosure?.doorChecks?.single { check -> check.workType == type.wireValue }?.enabled == enabled })

    suspend fun setPurifierEnabled(enabled: Boolean) = setAccessory(7,
        command = { PurifierCommands.enabled(it.key, enabled) },
        confirmed = { it.purifier?.fanWorking == enabled })

    suspend fun setPurifierGear(gear: PurifierGear) = setAccessory(7,
        command = {
            require(gear != PurifierGear.OFF) { "Use the power control to stop the purifier" }
            PurifierCommands.gear(it.key, gear)
        },
        confirmed = { it.purifier?.fanGear == gear.wireValue })

    suspend fun setPurifierAutoStart(enabled: Boolean, type: AccessoryWorkType = AccessoryWorkType.FDM) = setAccessory(7,
        command = { PurifierCommands.automaticStart(it.key, type, enabled) },
        confirmed = { it.automation[type]?.autoStart == enabled })

    suspend fun setPurifierStopDelay(seconds: Int, type: AccessoryWorkType = AccessoryWorkType.FDM) = setAccessory(7,
        command = { PurifierCommands.automaticStopDelay(it.key, type, seconds) },
        confirmed = { it.automation[type]?.stopDelaySeconds == seconds })

    private suspend fun accessoryAction(block: suspend () -> Unit) = action {
        try {
            block()
        } catch (failure: Throwable) {
            update { accessoryModules = null; copy(accessories = null) }
            throw failure
        }
    }

    private suspend fun setAccessory(deviceId: Int, command: (ModuleInfo) -> ControllerCommand<Unit>,
        confirmed: (FdmAccessorySettings) -> Boolean) = accessoryAction {
        val expected = checkNotNull(accessoryModules) { "Current accessory settings are required before changing them" }
            .singleOrNull { it.deviceId == deviceId } ?: error("Accessory is absent")
        val modules = accessoryInventory()
        val module = modules.singleOrNull { it.deviceId == deviceId }
        check(module == expected) { "Accessory module identity changed; current settings are unavailable" }
        val request = command(checkNotNull(module))
        // Settings have no native movement or heating restrictions.
        freshIdle()
        val manualFan = deviceId == 7 && request.commandId in 2..3
        if (manualFan) check(readPurifier(module).externalPower) { "Purifier external power disconnected" }
        immediate(request, emptySet())
        var settings = readAccessories(modules)
        // The blower ACK precedes the controller's 500 ms module sample. Never resend the write.
        if (manualFan) {
            for (attempt in 1..3) {
                if (confirmed(settings)) break
                delay(500)
                settings = settings.copy(purifier = readPurifier(module))
            }
        }
        check(confirmed(settings)) { "Accessory setting readback mismatch" }
        updateObservation { accessoryModules = modules; copy(accessories = settings) }
    }

    private suspend fun accessoryInventory(): List<ModuleInfo> {
        check(session.query(ReadOnlyCommands.productInfo()).model == 3) { "Maintenance requires Artisan model 3" }
        val modules = session.query(ReadOnlyCommands.modules())
        updateObservation { copy(modules = modules) }
        val head = modules.singleOnlineFdmHead()
        readFdm(head)
        updateObservation {
            if (offsetHead != head) offsetHead = null
            copy(head = head, offsets = offsets.takeIf { offsetHead == head })
        }
        return onlineAccessories(modules)
    }

    private fun onlineAccessories(modules: List<ModuleInfo>): List<ModuleInfo> {
        return listOf(16, 7).mapNotNull { id ->
            val matches = modules.filter { it.deviceId == id }
            if (matches.none { it.status == 2 }) null else {
                check(matches.size == 1 && matches.single().status == 2 &&
                    modules.count { it.key == matches.single().key } == 1) { "Invalid or ambiguous accessory module $id" }
                matches.single()
            }
        }
    }

    private suspend fun readEnclosure(module: ModuleInfo) =
        session.query(ReadOnlyCommands.enclosureStatus(module.key)).also { status ->
            check(status.status == 2 && status.lightLevel in 0..100 && status.fanSpeed in 0..100 &&
                status.doorChecks.map { it.workType }.sorted() == listOf(0, 1, 2)) {
                "Invalid enclosure status readback"
            }
        }

    private suspend fun readAccessories(modules: List<ModuleInfo>): FdmAccessorySettings {
        val enclosure = modules.singleOrNull { it.deviceId == 16 }?.let { readEnclosure(it) }
        val purifier = modules.singleOrNull { it.deviceId == 7 }?.let { readPurifier(it) }
        val automation = if (purifier == null) emptyMap() else AccessoryWorkType.entries.associateWith { type ->
            PurifierAutomation(
                accessoryQuery(PurifierCommands.readAutomaticStart(purifier.key, type)),
                accessoryQuery(PurifierCommands.readAutomaticStopDelay(purifier.key, type)),
            )
        }
        return FdmAccessorySettings(enclosure, purifier, automation)
    }

    private suspend fun readPurifier(module: ModuleInfo) =
        session.query(ReadOnlyCommands.purifierStatus(module.key)).also { status ->
            check(status.status == 2 && status.fanGear in 0..3 && status.filterLifetimeLevel in 0..3) {
                "Invalid purifier status readback"
            }
        }

    private suspend fun <T> accessoryQuery(query: ControllerQuery<ControllerReply<T>>): T {
        val reply = session.query(query)
        check(reply.result == 0) { "Controller rejected accessory query (${reply.result})" }
        return checkNotNull(reply.value) { "Missing accessory query value" }
    }

    suspend fun jog(axis: MotionAxis, distance: FixedPoint) = action {
        require(axis in listOf(MotionAxis.X, MotionAxis.Y, MotionAxis.Z)) { "Jogging supports XYZ only" }
        require(distance.milliunits in setOf(-100000, -10000, -1000, -100, 100, 1000, 10000, 100000)) {
            "Jog distance must be a signed stock step: 0.1, 1, 10 or 100 mm"
        }
        observe()
        val initial = checkNotNull(state.value.coordinates)
        validateJogCoordinates(initial)
        val current = jogPosition(initial, axis)
        val target = FixedPoint(Math.addExact(current.milliunits, distance.milliunits))
        freshIdle()
        val completion = completed(MotionCommands.move(listOf(AxisPosition(axis, target)), 1800), setOf(0, 2, 8))
        val readback = readCoordinates()
        for (coordinates in listOf(completion, readback)) requireStableFrame(initial, coordinates)
        // Native limits apply to the whole destination, including unrequested axes.
        // Compare controller observations, never assume requested-target arrival.
        for (observedAxis in listOf(MotionAxis.X, MotionAxis.Y, MotionAxis.Z)) {
            check(jogPosition(completion, observedAxis) == jogPosition(readback, observedAxis)) {
                "Jog completion/readback mismatch"
            }
        }
    }

    private fun jogPosition(coordinates: CoordinateInfo, axis: MotionAxis): FixedPoint = coordinates.fixedAxis(axis)

    private fun validateJogCoordinates(coordinates: CoordinateInfo) {
        check(coordinates.homed) { "All axes must be homed" }
        check(coordinates.hasMachineXyz()) { "A valid machine-coordinate XYZ report is required" }
    }

    private fun requireStableFrame(initial: CoordinateInfo, observed: CoordinateInfo) {
        validateJogCoordinates(observed)
        check(observed.coordinateSystem == initial.coordinateSystem && observed.sameMachineFrame(initial)) {
            "Jog coordinate frame changed"
        }
    }

    suspend fun home() = action {
        observe()
        freshIdle()
        completed(MotionCommands.home(HomeAxis.ALL), setOf(0, 2, 8, 14))
        check(readCoordinates().homed) { "Home result did not establish all-homed flags" }
    }

    /** Stock filament access position, in the machine frame (A400FilamentControlViewModel). */
    suspend fun parkToolheadAndBed() = action {
        observe()
        if (state.value.coordinates?.homed != true) {
            freshIdle()
            completed(MotionCommands.home(HomeAxis.ALL), setOf(0, 2, 8, 14))
            check(readCoordinates().homed) { "Home result did not establish all-homed flags" }
        }
        freshIdle()
        immediate(MotionCommands.coordinateSystem(CoordinateSystem.MACHINE), setOf(0, 2, 8))
        val initial = readCoordinates()
        validateJogCoordinates(initial)
        freshIdle()
        val completion = completed(MotionCommands.move(listOf(
            AxisPosition(MotionAxis.X, FixedPoint(200000)),
            AxisPosition(MotionAxis.Y, FixedPoint(400000)),
            AxisPosition(MotionAxis.Z, FixedPoint(250000)),
        ), 1800), setOf(0, 2, 8))
        val readback = readCoordinates()
        requireStableFrame(initial, completion)
        requireStableFrame(initial, readback)
        for (axis in listOf(MotionAxis.X, MotionAxis.Y, MotionAxis.Z)) {
            check(jogPosition(completion, axis) == jogPosition(readback, axis)) {
                "Park completion/readback mismatch"
            }
        }
    }

    suspend fun selectNozzle(extruder: Extruder) = action {
        val head = observe()
        check(head.deviceId == 13) { "Nozzle selection requires a dual FDM toolhead" }
        check(checkNotNull(state.value.coordinates).homed) { "Home all axes before selecting a nozzle" }
        requireNozzle(extruder)
        freshIdle()
        if (active(checkNotNull(state.value.fdm)) != extruder.wireValue) {
            completed(FdmCommands.selectExtruder(head.key, extruder))
        }
        val status = readFdm(head)
        check(active(status) == extruder.wireValue) { "Active nozzle readback mismatch" }
        readCoordinates()
    }

    private fun requireNozzle(extruder: Extruder) {
        val nozzle = checkNotNull(state.value.fdm).extruders.single { it.index == extruder.wireValue }
        check(IdleFilamentControls.recognized(nozzle)) { "Nozzle missing or unrecognized" }
    }

    /** Explicit Control exit only. Emergency teardown and calibration settings must never issue heater writes. */
    suspend fun coolIdleHeaters() = action {
        val report = withTimeoutOrNull(2500) { session.nextControllerState() }
            ?: error("No fresh controller state to confirm idle cooldown")
        if (report.mode != ControllerMode.IDLE || report.motionQueued) return@action
        val (head, bed) = requireModel3FdmHardware(session)
        check(head == state.value.head && bed == bedModule) { "Heater modules changed, refresh Control" }
        session.requireNoRecovery()

        // A rejected nozzle command must not prevent cooling the other heaters.
        var failure: Exception? = null
        suspend fun stop(command: ControllerCommand<Unit>) {
            check(withTimeoutOrNull(2500) { freshIdle() } != null) { "Lost idle confirmation during cooldown" }
            try { immediate(command, emptySet()) }
            catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                guardIdle()
                if (failure == null) failure = error
            }
        }
        stop(FdmCommands.temperature(head.key, Extruder.LEFT, 0))
        if (head.deviceId == 13) stop(FdmCommands.temperature(head.key, Extruder.RIGHT, 0))
        if (bed != null) stop(BedCommands.temperatureWithMode(bed.key, 0, null))
        val nozzlesOff = readFdm(head).extruders.all { it.targetTemperature == 0.0 }
        val bedOff = bed == null || readBed(bed).zones.all { it.targetTemperature == 0 }
        check(nozzlesOff && bedOff) { "Heater shutdown was not confirmed" }
        failure?.let { throw it }
    }

    suspend fun setTemperature(extruder: Extruder, celsius: Int) = action {
        val head = observe()
        require(extruder == Extruder.LEFT || head.deviceId == 13) { "No right nozzle on this toolhead" }
        if (celsius > 0) requireNozzle(extruder)
        val maximum = if (head.deviceId == 13) 300 else 275
        require(celsius == 0 || celsius in 160..maximum) { "Temperature must be 0 or 160–$maximum°C" }
        freshIdle()
        val command = FdmCommands.temperature(head.key, extruder, celsius)
        immediate(command, if (celsius > 0) setOf(0, 1, 10) else emptySet())
        val status = readFdm(head)
        check(status.extruders.single { it.index == extruder.wireValue }.targetTemperature == celsius.toDouble()) {
            "Nozzle target readback mismatch"
        }
    }

    suspend fun load(extruder: Extruder) = extrude(extruder, loading = true)
    suspend fun unload(extruder: Extruder) = extrude(extruder, loading = false)

    suspend fun setBedMode(mode: BedHeatMode) = action {
        observe()
        val bed = checkNotNull(state.value.bed) { "No valid online bed" }
        val center = bed.zones.single { it.index == 0 }.targetTemperature
        val target = center.coerceAtMost(if (mode == BedHeatMode.GLOBAL) 80 else 110)
        freshIdle()
        immediate(BedCommands.heatMode(bed.key, mode), if (target > 0) setOf(0, 4, 11) else emptySet())
        verifyBed(readBed(checkNotNull(bedModule)), mode.wireValue, target)
    }

    suspend fun setBedTemperature(celsius: Int) = action {
        observe()
        val bed = checkNotNull(state.value.bed) { "No valid online bed" }
        val maximum = if (bed.workMode == BedHeatMode.GLOBAL.wireValue) 80 else 110
        require(celsius in 0..maximum) { "Bed temperature must be 0–$maximum°C" }
        freshIdle()
        immediate(BedCommands.temperatureWithMode(bed.key, celsius, null), if (celsius > 0) setOf(0, 4, 11) else emptySet())
        verifyBed(readBed(checkNotNull(bedModule)), bed.workMode, celsius)
    }

    private fun verifyBed(bed: BedStatus, mode: Int, target: Int) {
        check(bed.workMode == mode && bed.zones.single { it.index == 0 }.targetTemperature == target &&
            bed.zones.single { it.index == 1 }.targetTemperature == (if (mode == 1) target else 0)) {
            "Bed mode or targets readback mismatch"
        }
    }

    private suspend fun immediate(command: ControllerCommand<Unit>, restrictions: Set<Int>) {
        result(session.immediateCommand(command) {
            synchronized(session) { guardIdle(); guardRestrictions(restrictions); gate.sent = true }
        })
    }

    private suspend fun extrude(extruder: Extruder, loading: Boolean) = action {
        val head = observe()
        check(IdleFilamentControls.canExtrude(checkNotNull(state.value.fdm), extruder)) {
            "Selected active nozzle must be at target ±3°C and at least 170°C"
        }
        freshIdle()
        completed(if (loading) IdleFilamentControls.load(head.key) else IdleFilamentControls.unload(head.key))
        val status = readFdm(head)
        check(active(status) == extruder.wireValue) { "Active nozzle changed during extrusion" }
    }

    /** Refresh all capabilities before every effect; earlier snapshots never authorize it. */
    private suspend fun observe(): ModuleInfo = try {
        check(session.query(ReadOnlyCommands.productInfo()).model == 3) { "Maintenance requires Artisan model 3" }
        val modules = session.query(ReadOnlyCommands.modules())
        updateObservation { copy(modules = modules) }
        val head = modules.singleOnlineFdmHead()
        updateObservation {
            if (offsetHead != head) offsetHead = null
            copy(head = head, offsets = offsets.takeIf { offsetHead == head })
        }
        readFdm(head)
        session.requireNoRecovery()
        val bed = modules.singleOrNull { it.status == 2 && it.deviceId == 515 }
        updateObservation { bedModule = bed; copy(bed = this.bed?.takeIf { it.key == bed?.key }) }
        if (bed != null) {
            // A missing or invalid optional bed must not disable nozzle maintenance.
            try {
                readBed(bed)
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (!session.connected) throw failure
            }
            try {
                session.subscribeBedTelemetry()
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (!session.connected) throw failure
                update { copy(bed = null) }
            }
        }
        readCoordinates()
        head
    } catch (failure: Throwable) {
        update { bedModule = null; offsetHead = null; copy(head = null, fdm = null, bed = null, coordinates = null, offsets = null) }
        throw failure
    }

    private suspend fun readCoordinates(): CoordinateInfo = try {
        val value = session.query(ReadOnlyCommands.coordinates())
        updateObservation { copy(coordinates = value) }
        value
    } catch (failure: Throwable) {
        update { copy(coordinates = null) }
        throw failure
    }

    private suspend fun readFdm(head: ModuleInfo): FdmStatus = try {
        val status = session.query(ReadOnlyCommands.fdmStatus(head.key))
        check(status.key == head.key && status.status == 2 && validExtruders(head, status.extruders)) {
            "Invalid FDM toolhead readback"
        }
        updateObservation { confirmedFdm = status; copy(fdm = status) }
        status
    } catch (failure: Throwable) {
        update { copy(fdm = null) }
        throw failure
    }

    private suspend fun readBed(module: ModuleInfo): BedStatus = try {
        val bed = session.query(ReadOnlyCommands.bedStatus(module.key))
        check(validBed(module, bed)) { "Invalid bed readback" }
        updateObservation { copy(bed = bed) }
        bed
    } catch (failure: Throwable) {
        update { copy(bed = null) }
        throw failure
    }

    private fun validBed(module: ModuleInfo, bed: BedStatus): Boolean =
        module.status == 2 && module.deviceId == 515 && validDualBed(bed, module.key)

    private fun validExtruders(head: ModuleInfo, extruders: List<ExtruderInfo>): Boolean =
        validDualExtruders(extruders, count = if (head.deviceId == 13) 2 else 1, checkFilamentAndActiveRange = true)

    private fun active(status: FdmStatus) = status.extruders.single { it.activeStatus == 1 }.index

    private suspend fun freshIdle() = session.freshModeCheck(session) { guardIdle() }

    private fun guardIdle() {
        check(!gate.closed && session.connected && state.value.connected) { "Maintenance connection is closed" }
        requireFreshIdleReport(session)
        check(gate.operation != null && state.value.busy) { "Maintenance operation is not reserved" }
    }

    private suspend fun <T> completed(command: ControllerCommand<T>, restrictions: Set<Int> = setOf(0, 1, 2, 8)): T {
        val reply = session.completedCommand(command,
            guard = { guardIdle(); guardRestrictions(restrictions) }, beforeSend = { gate.sent = true })
        result(reply.result)
        return checkNotNull(reply.value) { "Missing maintenance completion value" }
    }

    /** Null is unobserved, not permission: allowed only in the existing simulator/unwired scope.
     * Zero-target cooldown has no heating restriction, including for unknown ban codes.
     */
    private fun guardRestrictions(blocked: Set<Int>) {
        if (blocked.isEmpty()) return
        val observed = session.faults.value ?: return
        check(observed.restrictions.none { isRestrictionBlocked(it, blocked) }) {
            "Controller restrictions block maintenance: ${observed.restrictions}"
        }
    }

    private fun result(value: Int) {
        update { copy(lastResult = value) }
        check(value == 0) { "Controller reported maintenance failure ($value)" }
    }

    private fun updateObservation(block: MaintenanceState.() -> MaintenanceState) = synchronized(session) {
        check(!gate.closed && session.connected) { "Maintenance connection closed before readback" }
        mutableState.value = state.value.block()
    }

    private fun update(block: MaintenanceState.() -> MaintenanceState) = synchronized(session) {
        mutableState.value = mutableState.value.block()
    }

    private suspend fun action(requireConnected: Boolean = true, background: Boolean = false, block: suspend () -> Unit) = gate.run(
        checkStart = { if (requireConnected) check(session.connected) { "Maintenance is disconnected" } },
        onStarted = { if (!background) mutableState.value = state.value.copy(busy = true, error = null, lastResult = null) },
        onFailure = { failure ->
            if (background) update { accessoryModules = null; copy(accessories = null) }
            update { copy(error = if (gate.sent && !session.connected) "Operation outcome unknown: ${failure.message}" else failure.message ?: "Maintenance failed") }
        },
        onFinally = { mutableState.value = state.value.copy(busy = false) },
        block = block,
    )

    suspend fun abort() = gate.close("Maintenance aborted; controller motion and heater targets are unchanged", onFinally = {
        reportObserver?.cancelAndJoin()
        reportObserver = null
    })

    suspend fun close() = gate.close("Maintenance closed during pending operation", onFinally = { hadOperation ->
        reportObserver?.cancelAndJoin()
        reportObserver = null
        if (!hadOperation) lease.close()
    })
}
