package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class FdmSetupStage { DISCONNECTED, LOADING, Z, BED, XY, COMPLETE }
data class FdmSetupState(
    val connected: Boolean = false,
    val busy: Boolean = false,
    val stage: FdmSetupStage = FdmSetupStage.DISCONNECTED,
    val completedMilestone: FdmSetupMilestone = FdmSetupMilestone.NONE,
    val uncertain: Boolean = false,
    val error: String? = null,
)

/** One explicitly opened connection and ordered, single-use stages. Durable guide history, no effect replay.
 * Stage completion means confirmed software outcomes, never physical calibration quality.
 */
class FdmSetupSession(
    private val scope: CoroutineScope,
    private val lease: ControllerLease,
    private val progress: FdmSetupProgressStore,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    beforeJobAction: suspend (JobAction, JobIdentity) -> Unit = { _, _ -> },
) {
    constructor(scope: CoroutineScope, transportFactory: () -> ByteTransport,
        progress: FdmSetupProgressStore, ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        beforeJobAction: suspend (JobAction, JobIdentity) -> Unit = { _, _ -> }) :
        this(scope, ControllerLease.owned(scope, transportFactory, ioDispatcher), progress, ioDispatcher, beforeJobAction)

    private val mutableState = MutableStateFlow(FdmSetupState())
    val state = mutableState.asStateFlow()
    private var operation: Job? = null
    private var closed = false
    private var opened = false
    private var active: FdmSetupStage? = null
    private var identity: Identity? = null
    private data class Identity(val product: ProductInfo, val head: ModuleInfo, val bed: ModuleInfo,
        val nozzles: List<Pair<Int, Double>>) {
        val key get() = FdmSetupKey(product.serialNumber, head.serialNumber)
    }
    private val controller = lease.controller

    // Register every completion before opening the connection; dormant stages have no observers.
    val loading = FdmSetupLoadingSession(scope, controller)
    val z = ZCalibrationSession(controller)
    val bed = AutoBedCalibrationSession(scope, controller)
    val xy = XyCalibrationSession(scope, controller, ioDispatcher, beforeJobAction)

    private val observers = scope.launch {
        launch { controller.connectionStatus.dropWhile { !it }.collect { connected ->
            if (opened && !connected) update { copy(connected = false, uncertain = !closed, error = error ?: "Controller disconnected") }
        } }
        launch { loading.state.collect {
            if (it.phase == FdmSetupLoadingPhase.UNKNOWN) interrupt(FdmSetupStage.LOADING, it.error)
        } }
        launch { z.state.collect {
            if (it.phase == ZCalibrationPhase.UNKNOWN) interrupt(FdmSetupStage.Z, it.error)
        } }
        launch { bed.state.collect {
            if (it.phase in setOf(AutoBedCalibrationPhase.UNKNOWN, AutoBedCalibrationPhase.FAILED))
                interrupt(FdmSetupStage.BED, it.error)
        } }
        launch { xy.state.collect {
            if (it.phase == XyCalibrationPhase.UNKNOWN) interrupt(FdmSetupStage.XY, it.error)
        } }
    }

    suspend fun connect(startOver: Boolean = false) = action(requireConnected = false) {
        synchronized(controller) {
            check(!opened) { "Setup instances cannot reconnect or resume" }
            opened = true
        }
        try {
            lease.connect()
            controller.subscribeControllerState()
            val initial = readIdentity()
            check(initial.product.serialNumber != 0L) { "Setup progress requires a nonzero machine serial" }
            freshIdle()
            controller.requireNoRecovery()
            val milestone = if (startOver) {
                progress.write(initial.key, FdmSetupMilestone.NONE)
                FdmSetupMilestone.NONE
            } else progress.read(initial.key)
            val stage = when (milestone) {
                FdmSetupMilestone.NONE -> FdmSetupStage.LOADING
                FdmSetupMilestone.LOADED -> FdmSetupStage.Z
                FdmSetupMilestone.Z_AND_BED -> FdmSetupStage.XY
                FdmSetupMilestone.COMPLETE -> FdmSetupStage.COMPLETE
            }
            synchronized(controller) {
                check(!closed && controller.connected && !state.value.uncertain)
                identity = initial
                active = stage.takeUnless { it == FdmSetupStage.COMPLETE }
            }
            attach(stage)
            requireIdentity()
            freshIdle()
            update { check(controller.connected && !uncertain && !closed)
                copy(connected = true, stage = stage, completedMilestone = milestone) }
        } catch (failure: Throwable) {
            invalidate(failure.message ?: "Setup connection failed")
            withContext(NonCancellable) {
                active?.let { detach(it) }
                active = null
                if (lease.ownsConnection || failure is CancellationException) controller.abort()
            }
            throw failure
        }
    }

    /** Navigation and initial ACKs never authorize a handoff. No next stage begins an effect here. */
    suspend fun advance() = action {
        val previous = checkNotNull(active)
        val next = nextStage(previous)
        fun confirmStage() = synchronized(controller) {
            check(!childBusy() && !state.value.uncertain && nextStage(previous) == next) { "Setup stage changed before handoff" }
            val childError = when (previous) {
                FdmSetupStage.LOADING -> loading.state.value.error
                FdmSetupStage.Z -> z.state.value.error
                FdmSetupStage.BED -> bed.state.value.error
                FdmSetupStage.XY -> xy.state.value.error
                else -> null
            }
            if (childError != null) { invalidate(childError); error("Setup stage has an unresolved error") }
        }
        try {
            requireIdentity()
            freshIdle()
            confirmStage()
            // Existing stage observers remain authoritative until their detach has joined them.
            detach(previous)
            confirmStage()
            synchronized(controller) { active = null; check(!closed && controller.connected && !state.value.uncertain) }
            requireIdentity()
            freshIdle()
            controller.requireNoRecovery()
            val milestone = when (previous) {
                FdmSetupStage.LOADING -> FdmSetupMilestone.LOADED
                FdmSetupStage.BED -> FdmSetupMilestone.Z_AND_BED
                FdmSetupStage.XY -> FdmSetupMilestone.COMPLETE
                else -> null
            }
            if (milestone != null) {
                progress.write(checkNotNull(identity).key, milestone)
                update { check(controller.connected && !uncertain && !closed); copy(completedMilestone = milestone) }
            }
            if (next != FdmSetupStage.COMPLETE) {
                update { active = next; copy(stage = next) }
                attach(next)
            }
            update { check(controller.connected && !uncertain && !closed); copy(stage = next) }
        } catch (failure: Throwable) {
            invalidate(failure.message ?: "Setup handoff interrupted")
            throw failure
        }
    }

    private fun nextStage(previous: FdmSetupStage): FdmSetupStage = when (previous) {
        FdmSetupStage.LOADING -> {
            check(loading.state.value.phase == FdmSetupLoadingPhase.COMPLETE) { "Confirm both loaded nozzles first" }
            FdmSetupStage.Z
        }
        FdmSetupStage.Z -> {
            check(z.state.value.phase == ZCalibrationPhase.ACCEPTED &&
                z.state.value.procedure == ZCalibrationProcedure.AUTOMATIC) { "Save automatic Z calibration first" }
            FdmSetupStage.BED
        }
        FdmSetupStage.BED -> {
            check(bed.state.value.phase == AutoBedCalibrationPhase.SAVED &&
                bed.state.value.requestedBedTemperature == 65) { "Save setup bed calibration at65°C first" }
            FdmSetupStage.XY
        }
        FdmSetupStage.XY -> {
            check(xy.state.value.phase == XyCalibrationPhase.FINISHED) { "Finish XY visual review first" }
            FdmSetupStage.COMPLETE
        }
        FdmSetupStage.COMPLETE -> error("Setup is already complete")
        else -> error("Setup has no active stage")
    }

    /** Explicit setup target, rather than replacing a user's general bed-calibration preference. */
    suspend fun prepareBed(grid: Int) = action {
        check(active == FdmSetupStage.BED) { "Bed calibration is not the active setup stage" }
        requireIdentity()
        freshIdle()
        bed.prepare(grid, 65)
    }

    private suspend fun readIdentity(): Identity {
        val product = controller.query(ReadOnlyCommands.productInfo())
        check(product.model == 3) { "Setup requires Artisan model3" }
        val modules = controller.query(ReadOnlyCommands.modules())
        val head = checkNotNull(modules.filter { it.deviceId in setOf(0, 13) && it.status == 2 }.singleOrNull()) {
            "Setup requires exactly one online FDM toolhead"
        }
        check(head.deviceId == 13) { "Setup requires the dual-FDM toolhead" }
        val bed = checkNotNull(modules.filter { it.deviceId == 515 && it.status == 2 }.singleOrNull()) {
            "Setup requires exactly one online heated bed"
        }
        check(modules.count { it.key == head.key } == 1 && modules.count { it.key == bed.key } == 1) {
            "Ambiguous setup module keys"
        }
        val fdm = controller.query(ReadOnlyCommands.fdmStatus(head.key))
        check(fdm.key == head.key && fdm.status == 2 && fdm.extruders.map { it.index }.sorted() == listOf(0, 1) &&
            fdm.extruders.count { it.activeStatus == 1 } == 1 && fdm.extruders.all {
                it.currentTemperature.isFinite() && it.targetTemperature.isFinite() &&
                    (it.nozzleType == 2 && it.nozzleDiameter == 0.4 ||
                        it.nozzleType == 1 && it.nozzleDiameter in listOf(0.2, 0.4, 0.6, 0.8))
            }) { "Invalid or unavailable setup nozzle identity" }
        return Identity(product, head, bed, fdm.extruders.sortedBy { it.index }.map { it.nozzleType to it.nozzleDiameter })
    }

    private suspend fun requireIdentity() {
        try { check(readIdentity() == checkNotNull(identity)) { "Setup machine, module or nozzle identity changed" } }
        catch (failure: Throwable) { invalidate(failure.message ?: "Setup identity unavailable"); throw failure }
    }

    private suspend fun freshIdle() {
        controller.nextControllerState()
        synchronized(controller) {
            check(!closed && controller.connected && !state.value.uncertain) { "Setup connection is unavailable" }
            val current = controller.controllerReports.value?.records?.singleOrNull()
            check(current?.mode == ControllerMode.IDLE && !current.motionQueued) { "Setup handoff requires fresh idle with no queued motion" }
        }
    }

    private fun childBusy() = when (active) {
        FdmSetupStage.LOADING -> loading.state.value.busy
        FdmSetupStage.Z -> z.state.value.busy
        FdmSetupStage.BED -> bed.state.value.busy
        FdmSetupStage.XY -> xy.state.value.busy
        else -> false
    }

    private fun interrupt(stage: FdmSetupStage, reason: String?) = synchronized(controller) {
        if (!closed && active == stage) invalidate(reason ?: "Setup stage outcome unknown")
    }
    private fun invalidate(reason: String) = update { copy(uncertain = true, error = error ?: reason) }
    private fun update(block: FdmSetupState.() -> FdmSetupState) = synchronized(controller) {
        mutableState.value = state.value.block()
    }

    private suspend fun action(requireConnected: Boolean = true, block: suspend () -> Unit) {
        val owner = checkNotNull(currentCoroutineContext()[Job])
        synchronized(controller) {
            check(!closed && operation == null && !childBusy()) { "Setup or its active stage is busy or closed" }
            check(!state.value.uncertain) { "Setup outcome is uncertain; close without replaying" }
            if (requireConnected) check(controller.connected && state.value.connected)
            operation = owner
            mutableState.value = state.value.copy(busy = true, error = null)
        }
        try { block() }
        catch (failure: Throwable) {
            update { copy(error = error ?: failure.message ?: "Setup action failed") }
            throw failure
        } finally { update { operation = null; copy(busy = false) } }
    }

    private suspend fun detach(stage: FdmSetupStage) = when (stage) {
        FdmSetupStage.LOADING -> loading.detach()
        FdmSetupStage.Z -> z.detach()
        FdmSetupStage.BED -> bed.detach()
        FdmSetupStage.XY -> xy.detach()
        else -> Unit
    }

    private suspend fun attach(stage: FdmSetupStage) = when (stage) {
        FdmSetupStage.LOADING -> loading.attach()
        FdmSetupStage.Z -> z.attach()
        FdmSetupStage.BED -> bed.attach()
        FdmSetupStage.XY -> xy.attach()
        FdmSetupStage.COMPLETE -> Unit
        else -> error("Invalid setup attachment")
    }

    /** Connection teardown only; no implicit physical cancel, save, motion or cooldown. */
    suspend fun close() {
        val owner = synchronized(controller) {
            if (closed) return
            closed = true
            operation
        }
        withContext(NonCancellable) {
            try {
                if (owner != null) { owner.cancel(); owner.join() }
                active?.let { detach(it) }
            } finally {
                try { lease.close() }
                finally {
                    observers.cancelAndJoin()
                    update { active = null; copy(connected = false) }
                }
            }
        }
    }
}
