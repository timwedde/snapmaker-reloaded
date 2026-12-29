package dev.snapmaker.reloaded.touchscreen.jobs

import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.simulator.SimulatedRecoveryStore
import dev.snapmaker.reloaded.touchscreen.ArtisanApplication
import dev.snapmaker.reloaded.touchscreen.Connections
import dev.snapmaker.reloaded.touchscreen.MachineConnection
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.machining.MachiningMachine
import dev.snapmaker.reloaded.touchscreen.machining.activeHead
import dev.snapmaker.reloaded.touchscreen.remote.LubanOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.Closeable

/** Started only by explicit preparation. Binding alone never opens a session or starts work. */
open class SimulatedPrintService : BasePrintService() {
    protected open val simulationScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Default)

    lateinit var printSimulation: PrintSimulation
        private set
    internal var profileIndex = 0
        private set
    private var openPeer: (() -> ByteTransport)? = null

    val calibration: ManualCalibrationOwner get() = manualCalibration
    lateinit var maintenanceSimulation: MaintenanceSimulation
        private set
    lateinit var autoCalibrationSimulation: AutoCalibrationSimulation
        private set
    lateinit var xyCalibrationSimulation: XyCalibrationSimulation
        private set
    lateinit var hotendReplacementSimulation: HotendReplacementSimulation
        private set
    lateinit var setupSimulation: FdmSetupSimulation
        private set
    lateinit var dryerSimulation: DryerSimulation
        private set
    lateinit var emergencyStopSimulation: EmergencyStopSimulation
        private set
    internal lateinit var activeRoutes: StateFlow<List<String>>
        private set

    private enum class Lease {
        PRINT, EMERGENCY_STOP, MAINTENANCE, CALIBRATION, AUTO_CALIBRATION,
        Z_CALIBRATION, XY_CALIBRATION, HOTEND_REPLACEMENT, SETUP, DRYER,
    }

    private var lease: Lease? = null
    private var controllerLease: Closeable? = null
    private val binder = LocalBinder()
    inner class LocalBinder : Binder() { val service: SimulatedPrintService get() = this@SimulatedPrintService }

    internal suspend fun connectMachining(index: Int, trace: (() -> ByteTransport) -> ByteTransport) {
        if (lease != null || owner.hasRecord.value || owner.busy.value || openPeer != null ||
            connection.connected || luban.server.state.value.client != null) return
        val profile = Connections.profiles[index]
        val head = checkNotNull(profile.head)
        profileIndex = index
        openPeer = { trace { printSimulation.machiningTransport(head, profile.rotary) } }
        try {
            connection.connectAndAwait()
            if (connection.connected) {
                currentMachine.value = MachiningMachine(
                    scope,
                    connection.borrow().controller,
                    connection.state,
                    admitted = {
                        lease == null && !destroying && !owner.busy.value && !owner.hasRecord.value &&
                            luban.server.state.value.client == null && (application as ArtisanApplication).emergency.state.value.observation == null
                    },
                    refresh = connection::refresh,
                )
            }
        } finally {
            openPeer = null
        }
    }

    internal suspend fun disconnectMachining() {
        if (lease == null && !owner.busy.value && !owner.hasRecord.value) connection.disconnectAndAwait()
    }

    override fun onCreate() {
        super.onCreate()
        printSimulation = PrintSimulation(simulationScope, SimulatedRecoveryStore(sessionRoot().resolveSibling("simulation")))
        connection = MachineConnection(this, scope, { checkNotNull(openPeer).invoke() }, foreground = {},
            closeWorkflows = {
                try { currentMachine.value?.close() } finally { currentMachine.value = null }
            })
        (application as ArtisanApplication).machineConnection.value = connection
        owner = createPrintOwner(
            controllerFactory = {
                if (connection.connected) connection.borrow() else ControllerLease.owned(scope, printSimulation::createTransport)
            },
            foreground = { foreground(Lease.PRINT, it) },
            guardMachining = { review ->
                guardMachiningInventory(lease == Lease.PRINT && connection.connected, connection.state.value.snapshot?.modules, review)
            },
        )
        luban = LubanOwner(this, scope, owner, headId = {
            if (connection.state.value.connection == ConnectionState.DISCONNECTED) 13
            else checkNotNull(connection.state.value.snapshot?.modules?.activeHead()).deviceId
        }).also { it.start() }

        maintenanceSimulation = MaintenanceSimulation(simulationScope)
        val manualSimulation = ManualCalibrationSimulation(simulationScope)
        autoCalibrationSimulation = AutoCalibrationSimulation(simulationScope)
        val zSimulation = ZCalibrationSimulation(simulationScope)
        xyCalibrationSimulation = XyCalibrationSimulation(simulationScope)
        hotendReplacementSimulation = HotendReplacementSimulation(simulationScope)
        setupSimulation = FdmSetupSimulation(simulationScope)
        emergencyStopSimulation = EmergencyStopSimulation(simulationScope)
        dryerSimulation = DryerSimulation(simulationScope)

        val transports = mapOf(
            "maintenance" to maintenanceSimulation::createTransport,
            "dryer" to dryerSimulation::createTransport,
            "zCalibration" to zSimulation::createTransport,
            "automatic" to autoCalibrationSimulation::createTransport,
            "manual" to manualSimulation::createTransport,
            "xyCalibration" to xyCalibrationSimulation::createTransport,
            "hotendReplacement" to hotendReplacementSimulation::createTransport,
            "setup" to setupSimulation::createTransport,
            "emergency" to emergencyStopSimulation::createTransport,
        )
        val leases = mapOf(
            "maintenance" to Lease.MAINTENANCE,
            "dryer" to Lease.DRYER,
            "zCalibration" to Lease.Z_CALIBRATION,
            "automatic" to Lease.AUTO_CALIBRATION,
            "manual" to Lease.CALIBRATION,
            "xyCalibration" to Lease.XY_CALIBRATION,
            "hotendReplacement" to Lease.HOTEND_REPLACEMENT,
            "setup" to Lease.SETUP,
            "emergency" to Lease.EMERGENCY_STOP,
        )
        initWorkflowOwners(
            leaseFactory = { route -> { ControllerLease.owned(scope, transports.getValue(route)) } },
            foregroundFor = { route, active -> foreground(leases.getValue(route), active) },
        )
        val sessionRoutes = listOf(
            "maintenance" to maintenance.hasSession,
            "manual" to calibration.hasSession,
            "automatic" to autoCalibration.hasSession,
            "zCalibration" to zCalibration.hasSession,
            "xyCalibration" to xyCalibration.hasSession,
            "hotendReplacement" to hotendReplacement.hasSession,
            "setup" to setup.hasSession,
            "emergency" to emergencyStop.hasSession,
            "dryer" to dryer.hasSession,
        )
        fun currentActiveRoutes() = sessionRoutes.mapNotNull { (route, active) -> route.takeIf { active.value } }
        activeRoutes = combine(sessionRoutes.map { it.second }) { currentActiveRoutes() }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, currentActiveRoutes())
    }

    suspend fun closeForEmergency() {
        val app = application as ArtisanApplication
        val request = app.emergency.state.value.request
        if (request == 0L || app.emergency.state.value.observation == null || emergencyHandoff == request) return
        luban.server.disconnectClient()
        when (lease) {
            Lease.PRINT -> owner.close()
            Lease.MAINTENANCE -> maintenance.close()
            Lease.DRYER -> dryer.close()
            Lease.Z_CALIBRATION -> zCalibration.close()
            Lease.AUTO_CALIBRATION -> autoCalibration.close()
            Lease.CALIBRATION -> calibration.close()
            Lease.XY_CALIBRATION -> xyCalibration.close()
            Lease.HOTEND_REPLACEMENT -> hotendReplacement.close()
            Lease.SETUP -> setup.close()
            Lease.EMERGENCY_STOP -> emergencyStop.close()
            null -> Unit
        }
        if (connection.state.value.connection != ConnectionState.DISCONNECTED) connection.disconnectAndAwait()
        app.controllerAccess.available.first { it }
        emergencyHandoff = request
    }

    override fun onBind(intent: Intent): IBinder = binder

    private fun foreground(kind: Lease, active: Boolean) {
        if (!active) {
            if (destroying || lease != kind) return
            lease = null
            controllerLease?.close()
            controllerLease = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        check(lease == null || lease == kind) { "Close the other simulated controller session first" }
        if (kind == Lease.EMERGENCY_STOP) check(!owner.state.value.connected && !owner.busy.value) {
            "Close the print connection before emergency recovery"
        }
        else if (kind != Lease.PRINT) check(!owner.hasRecord.value && !owner.busy.value) {
            "Close the print simulation before opening another controller session"
        }
        val borrowing = kind == Lease.PRINT && connection.connected
        if (borrowing) check(machining.value?.canLeave == true && luban.server.state.value.client == null)
        val acquired = if (lease == null && !borrowing) (application as ArtisanApplication).controllerAccess.acquire() else null
        try {
            startPrintForegroundNotification(
                SimulatedPrintService::class.java,
                CHANNEL,
                NOTIFICATION,
                R.string.simulated_print_channel,
                R.string.simulated_print_notification,
                R.string.simulated_print_notification_detail,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
            lease = kind
            if (acquired != null) controllerLease = acquired
        } catch (failure: Throwable) {
            acquired?.close()
            stopSelf()
            throw failure
        }
    }

    private fun cancelOwners() {
        if (destroying) return
        destroying = true
        (application as ArtisanApplication).machineConnection.compareAndSet(connection, null)
        checkNotNull(scope.coroutineContext[Job]).invokeOnCompletion {
            controllerLease?.close()
            controllerLease = null
            lease = null
        }
        scope.cancel() // Release ownership after all retained sessions finish teardown.
    }

    override fun onDestroy() {
        cancelOwners()
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelOwners()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val CHANNEL = "simulated-print"
        private const val NOTIFICATION = 1
    }
}
