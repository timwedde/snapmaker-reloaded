package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class ModuleReplacementPhase {
    DISCONNECTED, UNLOAD, READY, VERIFY_ENTRY, REPLACE, RESTARTING, RECONNECT_REQUIRED, REVIEW, COMPLETE
}

data class ModuleReplacementState(
    val phase: ModuleReplacementPhase = ModuleReplacementPhase.DISCONNECTED,
    val busy: Boolean = false,
    val keepEnclosure: Boolean = false,
    val before: List<ModuleInfo> = emptyList(),
    val after: List<ModuleInfo> = emptyList(),
    val error: String? = null,
) {
    val canLeave get() = !busy && phase in setOf(ModuleReplacementPhase.DISCONNECTED,
        ModuleReplacementPhase.UNLOAD, ModuleReplacementPhase.READY, ModuleReplacementPhase.COMPLETE)
    val added get() = difference(after, before)
    val removed get() = difference(before, after)
    val newHead get() = added.singleOrNull { it.deviceId in headIds }
    val guideHead get() = newHead?.takeUnless { it.deviceId == 13 } ?: after.singleOrNull { it.deviceId in headIds && it.deviceId !in fdmHeadIds }
        ?.takeIf { (added + removed).any { module -> module.deviceId == 6 } }
    val printing get() = before.any { it.deviceId in fdmHeadIds }

    // Module keys are assigned at discovery. Match each physical module at most once.
    private fun difference(from: List<ModuleInfo>, other: List<ModuleInfo>): List<ModuleInfo> {
        val remaining = other.toMutableList()
        return from.filter { item ->
            val index = remaining.indexOfFirst { it.deviceId == item.deviceId && it.serialNumber == item.serialNumber }
            if (index >= 0) remaining.removeAt(index)
            index < 0
        }
    }
}

/** Service-owned actions run on the service dispatcher. Only explicit confirmations can cut power or restart. */
class ModuleReplacementSession(
    private val scope: CoroutineScope,
    private val borrow: () -> ControllerLease,
    private val foreground: (Boolean) -> Unit,
) {
    private val current = MutableStateFlow(ModuleReplacementState())
    val state = current.asStateFlow()
    private val lock = Any()
    private val gate = SessionActionGate(lock)
    private var lease: ControllerLease? = null
    private var product: ProductInfo? = null
    private var pending: Job? = null
    private val wire get() = checkNotNull(lease).controller
    private val home = MotionCommands.home(HomeAxis.ALL)
    private val position = MotionCommands.move(listOf(
        AxisPosition(MotionAxis.X, FixedPoint.fromUnits(200.0)),
        AxisPosition(MotionAxis.Y, FixedPoint.fromUnits(400.0)),
        AxisPosition(MotionAxis.Z, FixedPoint.fromUnits(250.0))), 1800)
    private val restart = SystemCommands.restart()

    @Volatile private var watcherCancelled = false
    private val scopeWatcher: Job = scope.launch {
        try { awaitCancellation() } finally {
            if (!watcherCancelled) withContext(NonCancellable) { close() }
        }
    }

    private fun action(expected: ModuleReplacementPhase, block: suspend () -> Unit): Job? {
        synchronized(lock) {
            if (gate.closed || gate.operation != null || state.value.busy || state.value.phase != expected) return null
            current.update { it.copy(busy = true, error = null) }
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                gate.run(
                    onFailure = { failure ->
                        if (failure is Exception && failure !is CancellationException)
                            current.update { it.copy(error = failure.message ?: "Module replacement failed") }
                    },
                    onFinally = { current.update { it.copy(busy = false) } },
                    block = block,
                )
            } catch (failure: Exception) {
                ensureActive()
            }
        }
        synchronized(lock) { pending = job }
        job.start()
        return job
    }

    private suspend fun attach() {
        lease?.close()
        lease = borrow()
        checkNotNull(lease).callbacks(
            onLost = { invalidateInstructions() },
            onControllerState = { if (it.mode != ControllerMode.REPLACING_PARTS || it.motionQueued) invalidateInstructions() },
            onFaults = { if (it.emergency != null || it.restrictions.isNotEmpty() || it.faults.isNotEmpty()) invalidateInstructions() })
        checkNotNull(lease).connect()
        listOf(home, position, restart).forEach { wire.registerCompletion(checkNotNull(it.completion)) }
        wire.subscribeControllerState()
        verifyProduct()
    }

    private suspend fun verifyProduct() {
        val found = wire.query(ReadOnlyCommands.productInfo())
        check(found.model == 3 && (product == null || product == found)) { "Expected the same Artisan controller" }
        product = found
    }

    private fun invalidateInstructions() {
        current.update { if (it.phase == ModuleReplacementPhase.REPLACE)
            it.copy(phase = ModuleReplacementPhase.VERIFY_ENTRY) else it }
    }

    fun connect() = action(ModuleReplacementPhase.DISCONNECTED) {
        foreground(true)
        try {
            attach()
            val modules = inventory()
            current.update { it.copy(phase = initialPhase(modules), before = modules) }
        } catch (failure: Throwable) {
            try { lease?.close() } finally { lease = null; product = null; foreground(false) }
            throw failure
        }
    }

    fun confirmUnloaded() = action(ModuleReplacementPhase.UNLOAD) {
        current.update { it.copy(phase = ModuleReplacementPhase.READY) }
    }

    private fun guard(mode: ControllerMode = ControllerMode.IDLE) {
        val packet = checkNotNull(wire.controllerReports.value) { "Missing controller status" }
        check(System.nanoTime() - packet.receivedAtNanos in 0..2_000_000_000L) { "Controller status is stale" }
        val report = packet.records.singleOrNull()
        check(wire.connected && report?.mode == mode && !report.motionQueued) { "Expected $mode without queued motion" }
        val faults = wire.faults.value
        check(faults?.emergency == null && faults?.restrictions.isNullOrEmpty() && faults?.faults.isNullOrEmpty()) { "Resolve controller restrictions first" }
    }

    private suspend fun fresh(mode: ControllerMode = ControllerMode.IDLE) {
        checkNotNull(withTimeoutOrNull(30_000) { wire.nextControllerState() }) { "Controller status unavailable" }
        guard(mode)
    }

    private fun initialPhase(modules: List<ModuleInfo>) =
        if (modules.onlyHead().deviceId in fdmHeadIds) ModuleReplacementPhase.UNLOAD else ModuleReplacementPhase.READY

    private suspend fun checkOutput(tool: ModuleInfo) {
        when (tool.deviceId) {
            in fdmHeadIds -> {
                val fdm = wire.query(ReadOnlyCommands.fdmStatus(tool.key))
                check(fdm.key == tool.key && fdm.status == 2 && validIndices(tool, fdm.extruders)) { "Invalid FDM readback" }
            }
            in cncHeadIds -> {
                val cnc = wire.query(ReadOnlyCommands.cncStatus(tool.key))
                check(cnc.status == 2 && cnc.runState == 0 && cnc.currentPower == 0 && cnc.currentRpm == 0L) {
                    "Stop the spindle first"
                }
            }
            else -> {
                val laser = wire.query(MachineInformationCommands.laserStatus(tool.key))
                check(laser.status == 2 && laser.currentPower == 0.0 && laser.targetPower == 0.0) {
                    "Stop laser output first"
                }
            }
        }
    }

    private suspend fun inventory(): List<ModuleInfo> {
        fresh()
        verifyProduct()
        val modules = wire.query(ReadOnlyCommands.modules())
        check(modules.map { it.key }.distinct().size == modules.size) { "Ambiguous module keys" }
        // base.h ModuleDeviceID. Entry deinitializes even unrelated modules on the same bus.
        check(modules.all { it.status == 2 && (it.deviceId in headIds ||
            it.deviceId in setOf(3, 4, 5, 6, 7, 8, 11, 12, 16, 17, 18, 24, 515, 516, 517, 2050)) }) {
            "Unrecognized or offline module"
        }
        check(modules.count { it.deviceId == 517 } <= 1)
        if (modules.any { it.deviceId == 517 }) check(!wire.query(ReadOnlyCommands.emergencyStopPressed())) {
            "Emergency stop is pressed"
        }
        val tool = modules.onlyHead()
        check(modules.count { it.deviceId == 6 } <= 1 && modules.count { it.deviceId in setOf(5, 16) } <= 1)
        val beds = modules.count { it.deviceId == 515 }
        check(beds <= 1 && (tool.deviceId !in fdmHeadIds || beds == 1)) { "Check the heated bed inventory" }
        checkOutput(tool)
        wire.requireNoRecovery()
        guard()
        return modules
    }

    private fun validIndices(tool: ModuleInfo, nozzles: List<ExtruderInfo>) =
        nozzles.map { it.index }.sorted() == (if (tool.deviceId == 13) listOf(0, 1) else listOf(0))

    fun moveToPosition() = action(ModuleReplacementPhase.READY) {
        check(inventory() == state.value.before) { "Inventory changed before positioning" }
        val tool = state.value.before.onlyHead()
        val enclosure = state.value.before.singleOrNull { it.deviceId in setOf(5, 16) }
        suspend fun prepareMotion() {
            if (tool.deviceId !in fdmHeadIds) checkOutput(tool)
            if (enclosure != null) {
                wire.subscribeEnclosureTelemetry()
                withTimeout(3000) {
                    wire.enclosureReports.filterNotNull().first {
                        System.nanoTime() - it.receivedAtNanos in 0..2_000_000_000L
                    }
                }
            }
        }
        fun guardMotion() {
            guard()
            if (enclosure != null) {
                val report = checkNotNull(wire.enclosureReports.value)
                val door = report.records.single()
                check(System.nanoTime() - report.receivedAtNanos in 0..2_000_000_000L &&
                    door.key == enclosure.key && door.status == 2 && !door.doorOpen) { "Check the enclosure door" }
            }
        }
        prepareMotion()
        check(wire.immediateCommand(MotionCommands.coordinateSystem(CoordinateSystem.MACHINE)) { guardMotion() } == 0)
        var coordinates = wire.query(ReadOnlyCommands.coordinates())
        if (!coordinates.homed) {
            prepareMotion()
            check(wire.completedCommand(home, guard = { guardMotion() }).result == 0) { "Homing failed" }
            fresh()
            coordinates = wire.query(ReadOnlyCommands.coordinates())
        }
        check(coordinates.homed && coordinates.hasMachineXyz()) { "Expected homed machine coordinates" }
        prepareMotion()
        val result = wire.completedCommand(position, guard = { guardMotion() })
        check(result.result == 0 && result.value?.hasMachineXyz() == true) { "Positioning failed" }
        fresh()
        val reached = wire.query(ReadOnlyCommands.coordinates())
        check(reached.homed && reached.hasMachineXyz() && reached.originOffsets == coordinates.originOffsets &&
            reached.coordinates == result.value?.coordinates) { "Position readback changed" }
    }

    fun enter(keepEnclosure: Boolean) = action(ModuleReplacementPhase.READY) {
        val modules = inventory()
        check(modules == state.value.before) { "Inventory changed before replacement" }
        val tool = modules.onlyHead()
        val bed = modules.singleOrNull { it.deviceId == 515 }
        val lastDryer = wire.dryerReports.value
        fun checkDryer(value: DryerReadings) {
            check(value.heating == 0 && value.chamberTemperature in 0..45 && value.heaterTemperature in 0..45) {
                "Stop the dryer and allow it to cool first"
            }
        }
        val dryers = modules.filter { it.deviceId == 17 }
        check(dryers.size <= 1) { "Ambiguous dryer inventory" }
        dryers.singleOrNull()?.let { dryer ->
            val status = wire.query(ReadOnlyCommands.dryerStatus(dryer.key))
            check(status.status == 2)
            checkDryer(status.readings)
        }
        val lastBed = wire.bedReports.value
        val zones = bed?.let { wire.query(ReadOnlyCommands.bedStatus(it.key)) }
        check(zones?.key == bed?.key)
        val lastFdm = wire.fdmReports.value
        val fdm = if (tool.deviceId in fdmHeadIds) wire.query(ReadOnlyCommands.fdmStatus(tool.key)).also {
            check(it.key == tool.key && it.status == 2)
        } else null
        check(wire.query(ReadOnlyCommands.modules()) == modules) { "Inventory changed before power cut" }
        if (fdm == null) checkOutput(tool)
        val command = SystemCommands.enterReplacement(keepEnclosure)
        val response = wire.request(command.commandSet, command.commandId, command.payload) {
            guard()
            val latestBed = wire.bedReports.value
            val latestFdm = wire.fdmReports.value
            val latestDryer = wire.dryerReports.value
            if (dryers.isNotEmpty() && latestDryer !== lastDryer) checkDryer(checkNotNull(latestDryer).records.single())
            if (bed != null) {
                val readings = if (latestBed === lastBed) checkNotNull(zones)
                    else checkNotNull(latestBed).records.single { it.key == bed.key }
                check(readings.zones.map { it.index }.sorted() == listOf(0, 1) &&
                    readings.zones.all { it.targetTemperature == 0 && it.currentTemperature in 0.0..45.0 }) {
                    "Turn off heating and allow every bed zone to cool to 45 °C or below"
                }
            }
            if (fdm != null) {
                val nozzles = if (latestFdm === lastFdm) fdm.extruders
                    else checkNotNull(latestFdm).records.single { it.key == tool.key }.extruders
                check(validIndices(tool, nozzles) && nozzles.all {
                    it.targetTemperature == 0.0 && it.currentTemperature in 0.0..45.0
                }) { "Turn off heating and allow every nozzle to cool to 45 °C or below" }
            }
            current.update { it.copy(phase = ModuleReplacementPhase.VERIFY_ENTRY, keepEnclosure = keepEnclosure) }
        }
        check(command.decodeImmediateResult(response) == 0) { "Controller rejected replacement mode" }
        verifyOffline()
    }

    private suspend fun verifyOffline() {
        fresh(ControllerMode.REPLACING_PARTS)
        verifyProduct()
        val tool = state.value.before.onlyHead()
        val modules = wire.query(ReadOnlyCommands.modules())
        // CNC rejects 11:01 offline. Laser 12:01 tries a CAN focal-length read.
        // Both deinit handlers publish MODULE_STATUS_OFFLINE in the retained inventory.
        check(modules.singleOrNull { it.deviceId in headIds } == tool.copy(status = 5)) { "Toolhead offline status unconfirmed" }
        if (tool.deviceId in fdmHeadIds) {
            val status = wire.query(ReadOnlyCommands.fdmStatus(tool.key))
            check(status.key == tool.key && status.status == 5) { "FDM power-down unconfirmed" }
        }
        for (enclosure in state.value.before.filter { it.deviceId in setOf(5, 16) }) {
            check(enclosure.copy(status = if (state.value.keepEnclosure) 2 else 5) in modules) { "Enclosure status changed" }
        }
        synchronized(wire) {
            guard(ControllerMode.REPLACING_PARTS)
            current.update { it.copy(phase = ModuleReplacementPhase.REPLACE) }
        }
    }

    fun verifyEntry() = action(ModuleReplacementPhase.VERIFY_ENTRY) {
        if (!wire.connected) attach()
        // Rejection can leave the machine idle. Never claim replacement or resend entry.
        if (wire.controllerReports.value?.records?.singleOrNull()?.mode == ControllerMode.IDLE) {
            val modules = inventory()
            check(modules == state.value.before) { "Unexpected module change before restart" }
            current.update { it.copy(phase = initialPhase(modules)) }
        } else verifyOffline()
    }

    fun confirmRestart() = action(ModuleReplacementPhase.REPLACE) {
        current.update { it.copy(phase = ModuleReplacementPhase.VERIFY_ENTRY) }
        verifyOffline()
        dispatchRestart(ControllerMode.REPLACING_PARTS)
    }

    fun retryRecognition() = action(ModuleReplacementPhase.REVIEW) {
        if (!wire.connected) attach()
        check(inventory() == state.value.after) { "Module inventory changed" }
        dispatchRestart(ControllerMode.IDLE)
    }

    private suspend fun dispatchRestart(mode: ControllerMode) {
        try {
            val reply = withTimeoutOrNull(30_000) {
                wire.completedCommand(restart, guard = { guard(mode) }, beforeSend = {
                    current.update { it.copy(phase = ModuleReplacementPhase.RESTARTING) }
                })
            } ?: error("No restart announcement. Verify the controller after reconnecting.")
            check(reply.result == 0) { "Restart failed" }
        } finally {
            if (state.value.phase == ModuleReplacementPhase.RESTARTING) withContext(NonCancellable) {
                try { wire.abort() } finally {
                    current.update { it.copy(phase = ModuleReplacementPhase.RECONNECT_REQUIRED, after = emptyList()) }
                }
            }
        }
    }

    fun reconnectAndVerify() = action(ModuleReplacementPhase.RECONNECT_REQUIRED) {
        attach()
        val modules = inventory()
        current.update { it.copy(phase = ModuleReplacementPhase.REVIEW, after = modules) }
    }

    fun confirmInventory() = action(ModuleReplacementPhase.REVIEW) {
        if (!wire.connected) attach()
        check(inventory() == state.value.after) { "Module inventory changed" }
        current.update { it.copy(phase = ModuleReplacementPhase.COMPLETE) }
    }

    suspend fun close() {
        var launched: Job? = null
        gate.close("Module replacement closed",
            onClosing = {
                watcherCancelled = true
                scopeWatcher.cancel()
                launched = pending; pending = null
            },
            onFinally = {
                launched?.cancelAndJoin()
                try { lease?.close() } finally {
                    if (lease != null) foreground(false)
                    lease = null
                    product = null
                    current.value = ModuleReplacementState()
                }
            },
        )
    }
}
