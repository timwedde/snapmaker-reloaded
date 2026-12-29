package dev.snapmaker.reloaded.touchscreen.jobs

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.controller.SystemCommands
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.touchscreen.FlameRestart
import dev.snapmaker.reloaded.touchscreen.isFlame
import dev.snapmaker.reloaded.job.FdmSetupStage
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobWire
import dev.snapmaker.reloaded.job.XyCalibrationPhase
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.touchscreen.updates.*
import dev.snapmaker.reloaded.touchscreen.ArtisanApplication
import dev.snapmaker.reloaded.touchscreen.Connections
import dev.snapmaker.reloaded.touchscreen.MachineConnection
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.machining.LaserIdentity
import dev.snapmaker.reloaded.touchscreen.machining.MachiningMachine
import java.util.concurrent.atomic.AtomicBoolean
import dev.snapmaker.reloaded.touchscreen.machining.activeHead
import dev.snapmaker.reloaded.touchscreen.remote.LubanOwner
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Immutable
internal data class MachineWorkspaceGate(
    val activeRoutes: List<String> = emptyList(),
    val canChangeWorkflow: Boolean = false,
    val printBusy: Boolean = true,
    val printHasRecord: Boolean = false,
    val printConnected: Boolean = false,
    val printIdle: Boolean = true,
)

/** Binding restores local records; the resumed Activity initiates the shared startup connection. */
open class MachinePrintService : BasePrintService() {
    lateinit var moduleReplacement: ModuleReplacementSession
        private set
    internal lateinit var workspaceGate: StateFlow<MachineWorkspaceGate>
        private set

    private enum class Lease {
        MACHINING, PRINT, EMERGENCY_STOP, MAINTENANCE, DRYER,
        Z_CALIBRATION, AUTO_CALIBRATION, MANUAL_CALIBRATION, XY_CALIBRATION,
        HOTEND_REPLACEMENT, MODULE_REPLACEMENT, SETUP,
    }

    private val activeLease = MutableStateFlow<Lease?>(null)
    private var lease: Lease?
        get() = activeLease.value
        set(value) { activeLease.value = value }
    private val routing = Mutex()
    private val mutableRouteError = MutableStateFlow<String?>(null)
    val routeError = mutableRouteError.asStateFlow()
    private var wakeLock: PowerManager.WakeLock? = null
    private var startupAttempted = false
    internal val updates by lazy { MachineUpdates(this, scope) }
    @Volatile private var updating = false
    private val binder = LocalBinder()
    inner class LocalBinder : Binder() { val service: MachinePrintService get() = this@MachinePrintService }

    override fun onCreate() {
        super.onCreate()
        connection = MachineConnection(this, scope, ::openTransport, ::connectionForeground, ::closeCurrentWorkflow) {
            updating || updates.blocksConnection
        }
        (application as ArtisanApplication).machineConnection.value = connection
        owner = createPrintOwner(
            controllerFactory = connection::borrow,
            foreground = { foreground(Lease.PRINT, it) },
            guardMachining = { review ->
                guardMachiningInventory(lease == Lease.PRINT, connection.state.value.snapshot?.modules, review)
            },
        )
        luban = LubanOwner(this, scope, owner, headId = {
            checkNotNull(connection.state.value.snapshot?.modules?.activeHead()).deviceId
        }) { activate("files") }
        val leaseByRoute = mapOf(
            "maintenance" to Lease.MAINTENANCE,
            "dryer" to Lease.DRYER,
            "zCalibration" to Lease.Z_CALIBRATION,
            "automatic" to Lease.AUTO_CALIBRATION,
            "manual" to Lease.MANUAL_CALIBRATION,
            "xyCalibration" to Lease.XY_CALIBRATION,
            "hotendReplacement" to Lease.HOTEND_REPLACEMENT,
            "setup" to Lease.SETUP,
            "emergency" to Lease.EMERGENCY_STOP,
        )
        initWorkflowOwners(
            leaseFactory = { connection::borrow },
            onCooldownError = ::reportError,
            foregroundFor = { route, active -> foreground(leaseByRoute.getValue(route), active) },
        )
        moduleReplacement = ModuleReplacementSession(scope, connection::borrow) { foreground(Lease.MODULE_REPLACEMENT, it) }
        fun currentGate() = MachineWorkspaceGate(
            activeRoutes = listOfNotNull(
                "maintenance".takeIf { maintenance.hasSession.value || maintenance.state.value.busy },
                "dryer".takeIf { dryer.hasSession.value || dryer.state.value.busy },
                "zCalibration".takeIf { zCalibration.hasSession.value || zCalibration.state.value.busy },
                "automatic".takeIf { autoCalibration.hasSession.value || autoCalibration.state.value.busy },
                "manual".takeIf { manualCalibration.hasSession.value || manualCalibration.state.value.busy },
                "xyCalibration".takeIf { xyCalibration.hasSession.value || xyCalibration.state.value.busy },
                "moduleReplacement".takeIf { moduleReplacement.state.value.let { it.busy || it.phase != ModuleReplacementPhase.DISCONNECTED } },
                "hotendReplacement".takeIf { hotendReplacement.hasSession.value || hotendReplacement.state.value.busy },
                "setup".takeIf { setup.hasSession.value || setup.busy.value },
                "emergency".takeIf { emergencyStop.hasSession.value || emergencyStop.state.value.busy },
            ),
            canChangeWorkflow = maintenance.exiting.value || canChangeWorkflow,
            printBusy = owner.busy.value,
            printHasRecord = owner.hasRecord.value,
            printConnected = owner.state.value.connected,
            printIdle = owner.state.value.identity == null,
        )
        workspaceGate = combine(
            listOf<Flow<Any?>>(
                activeLease,
                currentMachine,
                owner.busy,
                owner.hasRecord,
                owner.recoveryMode,
                owner.state.map { Triple(it.phase, it.connected, it.identity == null) }.distinctUntilChanged(),
                maintenance.exiting,
                maintenance.hasSession,
                maintenance.state.map { it.busy }.distinctUntilChanged(),
                dryer.hasSession,
                dryer.state.map { it.busy }.distinctUntilChanged(),
                zCalibration.hasSession,
                zCalibration.state.map { it.busy to it.phase }.distinctUntilChanged(),
                autoCalibration.hasSession,
                autoCalibration.state.map { it.busy to it.phase }.distinctUntilChanged(),
                manualCalibration.hasSession,
                manualCalibration.state.map { it.busy to it.phase }.distinctUntilChanged(),
                xyCalibration.hasSession,
                xyCalibration.state.map { it.busy to it.phase }.distinctUntilChanged(),
                moduleReplacement.state.map { (it.busy || it.phase != ModuleReplacementPhase.DISCONNECTED) to it.canLeave }.distinctUntilChanged(),
                hotendReplacement.hasSession,
                hotendReplacement.state.map { it.busy to it.phase }.distinctUntilChanged(),
                setup.hasSession,
                setup.busy,
                setup.session,
                emergencyStop.hasSession,
                emergencyStop.state.map { it.busy to it.phase }.distinctUntilChanged(),
            ),
        ) { currentGate() }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, currentGate())
    }

    suspend fun closeForEmergency() {
        val app = application as ArtisanApplication
        val request = app.emergency.state.value.request
        if (request == 0L || app.emergency.state.value.observation == null || emergencyHandoff == request) return
        luban.server.disconnectClient()
        closeCurrentWorkflow()
        emergencyHandoff = request
    }

    val canChangeWorkflow: Boolean get() = when (lease) {
        null -> !owner.hasRecord.value && !owner.busy.value
        Lease.PRINT -> !owner.busy.value && !owner.recoveryMode.value && owner.state.value.phase in
            setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.COMPLETED, JobPhase.STOPPED)
        Lease.MACHINING -> currentMachine.value?.canLeave == true
        Lease.MAINTENANCE -> !maintenance.state.value.busy
        Lease.DRYER -> !dryer.state.value.busy
        Lease.AUTO_CALIBRATION -> !autoCalibration.state.value.busy && autoCalibration.state.value.phase in
            setOf(AutoBedCalibrationPhase.READY, AutoBedCalibrationPhase.SAVED, AutoBedCalibrationPhase.CANCELLED)
        Lease.MANUAL_CALIBRATION -> !manualCalibration.state.value.busy && manualCalibration.state.value.phase in
            setOf(ManualBedCalibrationPhase.READY, ManualBedCalibrationPhase.SAVED, ManualBedCalibrationPhase.CANCELLED)
        Lease.Z_CALIBRATION -> !zCalibration.state.value.busy && zCalibration.state.value.phase in
            setOf(ZCalibrationPhase.READY, ZCalibrationPhase.ACCEPTED, ZCalibrationPhase.CANCELLED)
        Lease.XY_CALIBRATION -> !xyCalibration.state.value.busy && xyCalibration.state.value.phase in
            setOf(XyCalibrationPhase.READY, XyCalibrationPhase.FINISHED, XyCalibrationPhase.CANCELLED)
        Lease.MODULE_REPLACEMENT -> moduleReplacement.state.value.canLeave
        Lease.HOTEND_REPLACEMENT -> !hotendReplacement.state.value.busy && hotendReplacement.state.value.phase in
            setOf(HotendReplacementPhase.READY, HotendReplacementPhase.COMPLETE, HotendReplacementPhase.CANCELLED)
        Lease.SETUP -> !setup.busy.value && setup.session.value?.let { core -> when (core.state.value.stage) {
            FdmSetupStage.LOADING -> core.loading.state.value.phase in setOf(FdmSetupLoadingPhase.READY, FdmSetupLoadingPhase.COMPLETE)
            FdmSetupStage.Z -> core.z.state.value.phase in setOf(ZCalibrationPhase.READY, ZCalibrationPhase.ACCEPTED, ZCalibrationPhase.CANCELLED)
            FdmSetupStage.BED -> core.bed.state.value.phase in setOf(AutoBedCalibrationPhase.READY, AutoBedCalibrationPhase.SAVED, AutoBedCalibrationPhase.CANCELLED)
            FdmSetupStage.XY -> core.xy.state.value.phase in setOf(XyCalibrationPhase.READY, XyCalibrationPhase.FINISHED, XyCalibrationPhase.CANCELLED)
            FdmSetupStage.COMPLETE, FdmSetupStage.DISCONNECTED -> true
        } } == true
        Lease.EMERGENCY_STOP -> !emergencyStop.state.value.busy && emergencyStop.state.value.phase in
            setOf(EmergencyStopPhase.OBSERVING, EmergencyStopPhase.COMPLETE)
    }

    val canDisconnect: Boolean get() = lease == null || (!connection.connected && lease != Lease.MODULE_REPLACEMENT) || canChangeWorkflow || when (lease) {
        Lease.PRINT -> owner.state.value.phase in setOf(JobPhase.UNKNOWN, JobPhase.FAILED)
        Lease.AUTO_CALIBRATION -> autoCalibration.state.value.phase in setOf(AutoBedCalibrationPhase.UNKNOWN, AutoBedCalibrationPhase.FAILED)
        Lease.MANUAL_CALIBRATION -> manualCalibration.state.value.phase in setOf(ManualBedCalibrationPhase.UNKNOWN, ManualBedCalibrationPhase.FAILED)
        Lease.Z_CALIBRATION -> zCalibration.state.value.phase == ZCalibrationPhase.UNKNOWN
        Lease.XY_CALIBRATION -> xyCalibration.state.value.phase == XyCalibrationPhase.UNKNOWN
        Lease.HOTEND_REPLACEMENT -> hotendReplacement.state.value.phase == HotendReplacementPhase.UNKNOWN
        Lease.SETUP -> setup.session.value?.state?.value?.uncertain == true
        Lease.EMERGENCY_STOP -> emergencyStop.state.value.phase == EmergencyStopPhase.UNKNOWN
        else -> false
    }

    private val mutableFlameRestart = MutableStateFlow(FlameRestart.READY)
    internal val flameRestart = mutableFlameRestart.asStateFlow()

    internal fun dismissFlameResult() {
        if (flameRestart.value != FlameRestart.RUNNING) mutableFlameRestart.value = FlameRestart.READY
    }

    /** Reject busy admission immediately. Never queue a restart behind another workflow. */
    internal fun restartAfterFlame(observed: FaultObservation) {
        if (!mutableFlameRestart.compareAndSet(FlameRestart.READY, FlameRestart.RUNNING)) return
        scope.launch {
            if (!routing.tryLock()) {
                mutableFlameRestart.value = FlameRestart.BLOCKED
                return@launch
            }
            var dispatched = false
            var stoppedServer = false
            fun unclaimed() = !destroying && lease == null && recoveryProbe?.isActive != true &&
                !updating && !updates.blocksConnection && updateUnclaimed()
            try {
                check(unclaimed())
                val flame = observed.faults.single()
                check(flame.isFlame() && observed.emergency == null)
                val product = checkNotNull(connection.state.value.snapshot).product
                val wire = connection.borrow().controller
                check(wire.faults.value === observed)
                luban.server.stop()
                stoppedServer = true
                val restart = SystemCommands.restart()
                wire.registerCompletion(checkNotNull(restart.completion))
                withTimeout(10_000) {
                    wire.requireIdleHardware(product, flame.owner)
                    val reply = wire.completedCommand(restart, guard = {
                        check(unclaimed() && connection.borrow().controller === wire && wire.faults.value === observed)
                        val report = checkNotNull(wire.controllerReports.value).records.single()
                        check(report.mode == ControllerMode.IDLE && !report.motionQueued)
                    }, beforeSend = { dispatched = true })
                    check(reply.result == 0)
                }
                // 01:04 announces reset. Drop the old UART before checking a fresh inventory.
                wire.abort()
                connection.disconnectAndAwait()
                check(connection.state.value.error == null && unclaimed())
                // Allow the controller to leave its reset handler before opening the new link.
                withContext(Dispatchers.Default) { delay(2_000) }
                val result = withTimeout(15_000) {
                    check(unclaimed())
                    connection.connectAndAwait()
                    val fresh = connection.borrow().controller
                    check(fresh !== wire)
                    fresh.requireIdleHardware(product, flame.owner)
                    fresh.requireNoReportedFaults()
                    val report = checkNotNull(fresh.controllerReports.value).records.single()
                    check(report.mode == ControllerMode.IDLE && !report.motionQueued)
                    check(unclaimed() && connection.borrow().controller === fresh)
                    if (fresh.hasVersionedInventory) FlameRestart.VERIFIED else FlameRestart.RECONNECTED
                }
                mutableFlameRestart.value = result
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                mutableFlameRestart.value = if (dispatched) FlameRestart.UNVERIFIED else FlameRestart.BLOCKED
            } finally {
                routing.unlock()
                if (stoppedServer && !destroying && connection.connected) luban.start()
                if (stoppedServer && !destroying && !connection.connected) connectionForeground(false)
            }
        }
    }

    internal suspend fun unlockAtStartup(expected: LaserIdentity, password: String, visible: AtomicBoolean) {
        check(routing.tryLock())
        try {
            fun unclaimed() = !destroying && lease == null && recoveryProbe?.isActive != true &&
                !updating && !updates.blocksConnection && updateUnclaimed() && connection.connected
            check(unclaimed())
            val machine = MachiningMachine(scope, connection.borrow().controller, connection.state,
                admitted = ::unclaimed, refresh = connection::refresh)
            try {
                check(LaserIdentity(machine.snapshot.product, machine.head) == expected)
                machine.unlockAtStartup(password, visible)
            } finally {
                machine.close()
                connection.refresh()
            }
        } finally {
            routing.unlock()
        }
    }

    internal suspend fun factoryReset(expected: ControllerSession): Int =
        withContext(Dispatchers.Main.immediate) {
            if (!routing.tryLock()) return@withContext R.string.reset_blocked
            try {
                dev.snapmaker.reloaded.touchscreen.settings.performFactoryReset(this@MachinePrintService, expected) {
                    lease == null && !destroying && recoveryProbe?.isActive != true && !updating && !updates.blocksConnection
                }
            } finally { routing.unlock() }
        }

    fun reportError(message: String) { mutableRouteError.value = message }

    suspend fun activate(route: String) = withContext(Dispatchers.Main.immediate) { routing.withLock {
        mutableRouteError.value = null
        maintenance.awaitExit()
        val next = when (route) {
            "machining" -> Lease.MACHINING
            "maintenance" -> Lease.MAINTENANCE
            "dryer" -> Lease.DRYER
            "automatic" -> Lease.AUTO_CALIBRATION
            "manual" -> Lease.MANUAL_CALIBRATION
            "zCalibration" -> Lease.Z_CALIBRATION
            "xyCalibration" -> Lease.XY_CALIBRATION
            "moduleReplacement" -> Lease.MODULE_REPLACEMENT
            "hotendReplacement" -> Lease.HOTEND_REPLACEMENT
            "setup" -> Lease.SETUP
            "emergency" -> Lease.EMERGENCY_STOP
            else -> null
        }
        if (lease == next && next != Lease.MACHINING || next == null && lease == Lease.PRINT) return@withLock
        check(!updating && !updates.blocksConnection) { "Update in progress" }
        if (lease == Lease.MACHINING && next == lease && currentMachine.value?.valid == true &&
            currentMachine.value?.snapshot?.modules == connection.state.value.snapshot?.modules) return@withLock
        check(connection.connected) { "Connect the machine first" }
        check(canChangeWorkflow) { "Finish or cancel the active workflow before opening another" }
        check(luban.server.state.value.client == null) { "Disconnect the Luban client before changing workflows" }
        val newDualHead = lease == Lease.MODULE_REPLACEMENT && moduleReplacement.state.value.newHead?.deviceId == 13
        closeCurrentWorkflow()
        when (next) {
            Lease.MACHINING -> {
                val laser = connection.state.value.snapshot?.modules?.activeHead()?.deviceId in
                    dev.snapmaker.reloaded.touchscreen.machining.aimingHeads
                val machine = MachiningMachine(scope, connection.borrow().controller, connection.state,
                    admitted = {
                        lease == Lease.MACHINING && !destroying && luban.server.state.value.client == null &&
                            (!laser || !luban.server.state.value.hasClient &&
                                (application as ArtisanApplication).emergency.state.value.observation == null)
                    },
                    refresh = connection::refresh)
                foreground(Lease.MACHINING, true)
                currentMachine.value = machine
            }
            Lease.MAINTENANCE -> maintenance.connect()
            Lease.DRYER -> dryer.connect()
            Lease.AUTO_CALIBRATION -> autoCalibration.connect()
            Lease.MANUAL_CALIBRATION -> manualCalibration.connect()
            Lease.Z_CALIBRATION -> zCalibration.connect()
            Lease.XY_CALIBRATION -> xyCalibration.connect()
            Lease.HOTEND_REPLACEMENT -> hotendReplacement.connect()
            Lease.MODULE_REPLACEMENT -> moduleReplacement.connect()
            Lease.SETUP -> setup.connect(startOver = newDualHead)
            Lease.EMERGENCY_STOP -> emergencyStop.connect()
            else -> Unit
        }
    } }

    // The probe belongs to the service. Leaving Home must not cancel an in-flight UART read.
    private var recoveryProbe: Job? = null
    fun checkHomeRecovery() {
        if (updating || updates.blocksConnection) return
        val saved = owner.state.value
        val identity = saved.identity ?: return
        // AC07 invalidates a record when queried with the wrong tool type.
        val head = connection.state.value.snapshot?.modules?.activeHead()?.deviceId
        if (identity.workType != WorkType.FDM && head !in (if (identity.workType == WorkType.CNC)
                setOf(1, 15) else setOf(14, 19, 20, 23))) return
        fun eligible(): Boolean {
            val report = connection.state.value.controllerState ?: return false
            return connection.connected && report.mode == ControllerMode.IDLE &&
                !report.motionQueued && lease == null && !owner.busy.value && !owner.recoveryMode.value &&
                !saved.connected && saved.phase == JobPhase.UNKNOWN && owner.state.value == saved &&
                luban.server.state.value.client == null && (application as ArtisanApplication).emergency.state.value.observation == null
        }
        if (!eligible() || recoveryProbe?.isActive == true) return
        recoveryProbe = scope.launch {
            val request = JobWire.recoveryInfo()
            val info = try {
                JobWire.decodeRecoveryInfo(connection.borrow().controller.request(
                    request.commandSet, request.commandId, request.payload))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { reportError(failure.message ?: "Recovery check failed"); return@launch }
            if (eligible() && info.result == 0 && info.md5 == identity.originalMd5 && info.fileName == identity.fileName) {
                owner.inspectRecovery()
            }
        }
    }

    fun startMachine() {
        if (startupAttempted) return
        startupAttempted = true
        updates.start()
    }

    /** Platform-signed appliance handover, invoked only while our Activity is resumed. */
    protected open fun stopStockApplication() {
        val manager = getSystemService(android.app.ActivityManager::class.java)
        android.app.ActivityManager::class.java.getMethod("forceStopPackage", String::class.java)
            .invoke(manager, "com.snapmaker.fabscreena400")
    }

    fun connectMachine() = scope.launch {
        if (updating || flameRestart.value == FlameRestart.RUNNING || updates.blocksConnection || connection.connected) return@launch
        mutableRouteError.value = null
        try { stopStockApplication() }
        catch (failure: Exception) {
            mutableRouteError.value = "Could not stop the stock app: ${failure.cause?.message ?: failure.message}"
            return@launch
        }
        if (emergencyStop.state.value.busy || hotendReplacement.state.value.busy || moduleReplacement.state.value.busy) return@launch
        val verifyingRestart = lease == Lease.MODULE_REPLACEMENT && !moduleReplacement.state.value.canLeave ||
            lease == Lease.EMERGENCY_STOP && emergencyStop.state.value.phase == EmergencyStopPhase.RECONNECT_REQUIRED ||
            lease == Lease.HOTEND_REPLACEMENT && hotendReplacement.state.value.phase == HotendReplacementPhase.RECONNECT_REQUIRED
        if (!connection.connected && !verifyingRestart) closeCurrentWorkflow()
        connection.connectAndAwait()
        if (connection.connected) luban.start()
        if (connection.connected) when (lease) {
            Lease.EMERGENCY_STOP -> if (emergencyStop.state.value.phase == EmergencyStopPhase.RECONNECT_REQUIRED) emergencyStop.reconnectAndVerify()
            Lease.MODULE_REPLACEMENT -> when (moduleReplacement.state.value.phase) {
                ModuleReplacementPhase.RECONNECT_REQUIRED -> moduleReplacement.reconnectAndVerify()
                ModuleReplacementPhase.VERIFY_ENTRY -> moduleReplacement.verifyEntry()
                else -> Unit
            }
            Lease.HOTEND_REPLACEMENT -> if (hotendReplacement.state.value.phase == HotendReplacementPhase.RECONNECT_REQUIRED) hotendReplacement.reconnectAndVerify()
            else -> Unit
        }
    }

    /** Hold foreground ownership across the gap between dashboard and bootloader transports. */
    internal suspend fun updateExclusively(expected: ProductInfo?, action: suspend () -> Unit) {
        val app = application as ArtisanApplication
        routing.withLock {
            fun unclaimed() = !destroying && lease == null && recoveryProbe?.isActive != true && updateUnclaimed()
            check(unclaimed() && !updating)
            check(app.artifactMutation.tryLock())
            updating = true
            try {
                if (expected == null) {
                    check(updates.blocksConnection && !connection.connected)
                    stopStockApplication()
                    connectionForeground(true)
                } else {
                    check(connection.connected)
                    luban.server.stop()
                    val wire = connection.borrow().controller
                    wire.updatePreflight(expected)
                    check(unclaimed() && connection.connected && connection.borrow().controller === wire)
                    connection.disconnectAndAwait()
                    check(connection.state.value.error == null)
                }
                check(unclaimed() && app.controllerAccess.available.value)
                action()
            } finally {
                updating = false
                app.artifactMutation.unlock()
                if (!destroying && connection.connected) luban.start()
                else connectionForeground(false)
            }
        }
    }

    internal fun <T> withUpdateTransport(action: (ByteTransport) -> T): T {
        check(updating && !connection.connected)
        return (application as ArtisanApplication).controllerAccess.open(::openTransport).use(action)
    }

    fun disconnectMachine() {
        if (updating || flameRestart.value == FlameRestart.RUNNING) return
        if (!canDisconnect) {
            mutableRouteError.value = "Finish or cancel the active workflow before disconnecting"
            return
        }
        scope.launch { luban.server.disconnectClient(); connection.disconnectAndAwait() }
    }

    private suspend fun closeCurrentWorkflow() {
        when (lease) {
            Lease.MACHINING -> {
                try { currentMachine.value?.close() }
                finally { currentMachine.value = null; foreground(Lease.MACHINING, false) }
            }
            Lease.PRINT -> { owner.close(); owner.busy.first { !it } }
            Lease.MAINTENANCE -> { maintenance.close(); maintenance.hasSession.first { !it } }
            Lease.DRYER -> { dryer.close(); dryer.hasSession.first { !it } }
            Lease.AUTO_CALIBRATION -> { autoCalibration.close(); autoCalibration.hasSession.first { !it } }
            Lease.MANUAL_CALIBRATION -> { manualCalibration.close(); manualCalibration.hasSession.first { !it } }
            Lease.Z_CALIBRATION -> { zCalibration.close(); zCalibration.hasSession.first { !it } }
            Lease.XY_CALIBRATION -> { xyCalibration.close(); xyCalibration.hasSession.first { !it } }
            Lease.MODULE_REPLACEMENT -> moduleReplacement.close()
            Lease.HOTEND_REPLACEMENT -> { hotendReplacement.close(); hotendReplacement.hasSession.first { !it } }
            Lease.SETUP -> { setup.close(); setup.hasSession.first { !it } }
            Lease.EMERGENCY_STOP -> { emergencyStop.close(); emergencyStop.hasSession.first { !it } }
            null -> Unit
        }
        activeLease.first { it == null }
    }

    protected open fun openTransport(): ByteTransport = Connections.profiles.single().open()
    override fun onBind(intent: Intent): IBinder = binder

    private fun foreground(kind: Lease, active: Boolean) {
        if (!active) {
            if (lease == kind) lease = null
            if (!destroying && !connection.connected) connectionForeground(false)
            return
        }
        check(flameRestart.value != FlameRestart.RUNNING) { "Controller restart in progress" }
        check(!destroying && connection.connected) { "Connect the machine first" }
        check(lease == null || lease == kind) { "Finish or cancel the current workflow first" }
        lease = kind
    }

    @SuppressLint("WakelockTimeout") // Explicit Disconnect or joined teardown releases the connection lock.
    private fun connectionForeground(active: Boolean) {
        if (!active) {
            if ((updating || flameRestart.value == FlameRestart.RUNNING) && !destroying) return
            if (!destroying && lease in setOf(Lease.EMERGENCY_STOP, Lease.HOTEND_REPLACEMENT, Lease.MODULE_REPLACEMENT)) return
            if (!destroying) releaseConnectionOwnership()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        try {
            startPrintForegroundNotification(
                MachinePrintService::class.java,
                CHANNEL,
                NOTIFICATION,
                R.string.machine_print_channel,
                R.string.machine_print_notification,
                R.string.machine_print_notification_detail,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
            if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Artisan:controller").apply { setReferenceCounted(false) }
            if (wakeLock?.isHeld != true) wakeLock?.acquire()
        } catch (failure: Throwable) {
            releaseConnectionOwnership()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            throw failure
        }
    }

    private fun releaseConnectionOwnership() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        // Session teardown belongs to the scope. Retain admission until every transport is closed
        // and all reader/action children have joined, even when destruction interrupts preparation.
        destroying = true
        val app = application as ArtisanApplication
        if (app.machineConnection.value === connection) app.machineConnection.value = null
        checkNotNull(scope.coroutineContext[Job]).invokeOnCompletion { releaseConnectionOwnership() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "machine-print"
        private const val NOTIFICATION = 1
    }
}
