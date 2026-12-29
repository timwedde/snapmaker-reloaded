package dev.snapmaker.reloaded.touchscreen

import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.control.ModuleReplacementPhase
import dev.snapmaker.reloaded.controller.EnclosureCommands
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobRunJournal
import dev.snapmaker.reloaded.job.JobRunRecord
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import dev.snapmaker.reloaded.simulator.SimulatedDryerState
import dev.snapmaker.reloaded.protocol.DryerReadings
import dev.snapmaker.reloaded.protocol.FaultNotification
import dev.snapmaker.reloaded.protocol.MachineFault
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintService
import dev.snapmaker.reloaded.touchscreen.jobs.MachinePrintViewModel
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class MachinePrintServiceTest {
    private lateinit var application: ArtisanApplication
    private lateinit var controller: ServiceController<TestPrintService>
    private var destroyed = false
    private val service get() = controller.get()

    @Before fun createService() {
        application = ApplicationProvider.getApplicationContext()
        controller = Robolectric.buildService(TestPrintService::class.java).create()
        settle()
    }

    @After fun destroyService() {
        service.allowReaderExit.countDown()
        service.allowOpen.countDown()
        destroy()
        service.lifetime.awaitTeardown()
        assertTrue(application.controllerAccess.available.value)
    }

    @Test fun startupLightsTheEnclosureOnceAndRespectsManualSwitchOff() {
        service.withAccessories = true
        service.emergencyButtonPressed = false
        connect()
        val dashboard = service.connection.state
        val enclosure = checkNotNull(dashboard.value.snapshot).enclosures.single()
        assertEquals(100, enclosure.lightLevel)
        runBlocking {
            val wire = service.connection.borrow().controller
            assertEquals(0, wire.immediateCommand(EnclosureCommands.light(enclosure.key, 0)))
            withTimeout(8000) {
                dashboard.first { it.snapshot?.enclosures?.single()?.lightLevel == 0 }
                val before = dashboard.value.diagnostics.completedQueries
                service.connection.refresh()
                dashboard.first { it.diagnostics.completedQueries > before && !it.refreshing }
            }
        }
        assertEquals(2, service.requests.count { it.attribute == 0 && it.commandSet == 0x15 && it.commandId == 2 })
    }

    @Test fun flameRestartRejectsQueuedMotionThenVerifiesFreshIdleConnectionOnce() {
        service.headId = 20
        service.emergencyButtonPressed = false
        connect()
        val peer = checkNotNull(service.latestPeer)
        val flame = MachineFault(1, 20, 6)
        peer.reportFault(FaultNotification.Raised(flame, listOf(12)))
        peer.simulateControllerState(0, motionQueued = true)
        await { service.connection.state.value.controllerState?.motionQueued == true &&
            service.connection.state.value.faults?.faults == listOf(flame) && !service.luban.busy.value }
        val observed = checkNotNull(service.connection.state.value.faults)
        service.restartAfterFlame(observed)
        await { service.flameRestart.value == FlameRestart.BLOCKED }
        assertFalse(peer.replacementState().restartRequested)
        service.dismissFlameResult()
        peer.simulateControllerState(0)
        await { service.connection.state.value.controllerState?.motionQueued == false && !service.luban.busy.value }
        activate("machining")
        service.restartAfterFlame(observed)
        await { service.flameRestart.value == FlameRestart.BLOCKED }
        assertFalse(peer.replacementState().restartRequested)
        service.dismissFlameResult()
        activate("files")
        service.restartAfterFlame(observed)
        service.restartAfterFlame(observed)
        await { service.flameRestart.value != FlameRestart.RUNNING }
        assertEquals(FlameRestart.VERIFIED, service.flameRestart.value)
        assertTrue(peer.replacementState().restartReceiptSeen)
        assertEquals(2, service.opens.get())
        assertFalse(checkNotNull(service.latestPeer).replacementState().restartRequested)
        service.dismissFlameResult()
        service.restartAfterFlame(observed)
        await { service.flameRestart.value == FlameRestart.BLOCKED }
        assertFalse(checkNotNull(service.latestPeer).replacementState().restartRequested)
    }

    @Test fun updaterRequiresIdleHardwareAndKeepsTheDashboardOffTheBootloaderPort() {
        service.coldHead = 13
        service.emergencyButtonPressed = false
        connect()
        val peer = checkNotNull(service.latestPeer)
        val product = checkNotNull(service.connection.state.value.snapshot).product
        fun handover(): Result<Unit> {
            val result = java.util.concurrent.atomic.AtomicReference<Result<Unit>?>()
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                result.set(runCatching {
                    service.updateExclusively(product) {
                        check(service.transportClosed.get())
                        check(ShadowPowerManager.getLatestWakeLock()!!.isHeld)
                        service.connection.connectAndAwait()
                        check(!service.connection.connected && application.controllerAccess.available.value)
                        service.withUpdateTransport { check(!application.controllerAccess.available.value) }
                    }
                })
            }
            await { result.get() != null }
            return checkNotNull(result.get())
        }
        peer.simulateControllerState(0, motionQueued = true)
        await { service.connection.state.value.controllerState?.motionQueued == true && !service.luban.busy.value }
        assertTrue(handover().isFailure)
        assertTrue(service.connection.connected)
        assertEquals(1, service.opens.get())
        peer.simulateControllerState(0)
        await { service.connection.state.value.controllerState?.motionQueued == false && !service.luban.busy.value }
        handover().getOrThrow()
        assertEquals(2, service.opens.get())
        assertTrue(application.controllerAccess.available.value)
    }

    @Test fun startupStopsStockOnceAndNeverOpensTransportWhenHandoverFails() {
        service.failHandover = true
        service.startMachine()
        await { service.routeError.value != null }
        assertEquals(0, service.opens.get())
        service.startMachine()
        assertEquals(1, service.stockStops.get())
        service.failHandover = false
        service.connectMachine()
        await { service.connection.connected }
        assertEquals(2, service.stockStops.get())
        assertEquals(1, service.opens.get())
        service.startMachine()
        assertEquals(1, service.opens.get())
    }

    @Test fun lubanBindsOnlyAfterStockReleasesBothPorts() {
        java.net.ServerSocket().use { tcp ->
            tcp.reuseAddress = true
            tcp.bind(java.net.InetSocketAddress("0.0.0.0", dev.snapmaker.reloaded.remote.RemoteWire.TCP_PORT))
            java.net.DatagramSocket(null).use { udp ->
                udp.reuseAddress = true
                udp.bind(java.net.InetSocketAddress("0.0.0.0", dev.snapmaker.reloaded.remote.RemoteWire.DISCOVERY_PORT))
                service.stockStopped = { try { tcp.close() } finally { udp.close() } }
                assertNull(service.luban.server.state.value.address)
                service.startMachine()
                await { service.connection.connected && !service.luban.busy.value && service.luban.server.state.value.address != null }
                assertNull(service.luban.error.value)
                assertNull(service.luban.server.state.value.error)
                val address = service.luban.server.state.value.address
                service.luban.start()
                await { !service.luban.busy.value }
                assertEquals(address, service.luban.server.state.value.address)
                assertNull(service.luban.error.value)
            }
        }
    }

    @Test fun bindingDoesNotStartNetworkOrTransportAndClearingOnlyUnbinds() {
        shadowOf(application).setComponentNameAndServiceForBindService(
            ComponentName(application, MachinePrintService::class.java), service.onBind(Intent()))
        val store = ViewModelStore()
        val model = MachinePrintViewModel(application)
        store.put("print", model)
        await { model.service.value != null }
        assertSame(service, model.service.value)
        assertNull(service.luban.server.state.value.address)
        service.onStartCommand(Intent(), 0, 1)
        store.clear()
        val rebound = MachinePrintViewModel(application)
        store.put("print", rebound)
        await { rebound.service.value != null }
        assertSame(service, rebound.service.value)
        store.clear()
        assertEquals(0, service.opens.get())
        assertTrue(application.controllerAccess.available.value)
        assertFalse(ShadowPowerManager.getLatestWakeLock()?.isHeld == true)
    }

    @Test fun dashboardUsesPushedTelemetryAndQueriesAgainIfReportsStop() {
        service.withAccessories = true
        service.emergencyButtonPressed = false
        connect()
        val peer = requireNotNull(service.latestPeer)
        fun queries(set: Int) = service.requests.count { it.attribute == 0 && it.commandSet == set && it.commandId == 1 }
        val wire = service.connection.borrow().controller
        val dashboard = service.connection.state
        // Telemetry and subsequent refreshes run off-main. Wait directly on their flows so
        // the next periodic sweep cannot be mistaken for delivery of a pushed report.
        runBlocking {
            withTimeout(8000) {
                val initialFdmQueries = queries(0x10)
                peer.simulateNozzleTemperature(0, 83.0)
                peer.reportExtruders()
                dashboard.first { it.snapshot?.fdm?.single()?.extruders?.first()?.currentTemperature == 83.0 }
                assertEquals(initialFdmQueries, queries(0x10))
                wire.fanReports.first { it != null }
                wire.bedReports.first { it != null }
                wire.enclosureReports.first { it != null }
                suspend fun refresh() {
                    val before = dashboard.value.diagnostics.completedQueries
                    service.connection.refresh()
                    dashboard.first { it.diagnostics.completedQueries > before && !it.refreshing }
                }
                val counts = listOf(0x10, 0x14, 0x15).map(::queries)
                refresh()
                assertEquals(counts, listOf(0x10, 0x14, 0x15).map(::queries))
                // Stop temperature reports. The first sweep may still have a recent sample.
                wire.request(1, 1, byteArrayOf(0x10, 0xa0.toByte()))
                peer.simulateNozzleTemperature(0, 47.0)
                refresh()
                refresh()
                assertTrue(queries(0x10) > counts[0])
                assertEquals(47.0, dashboard.value.snapshot?.fdm?.single()?.extruders?.first()?.currentTemperature)
                wire.request(1, 0, byteArrayOf(0x10, 0xa0.toByte(), 0xf4.toByte(), 1))
            }
        }
        assertEquals(1, service.opens.get())
    }

    @Test fun controlExitSerializesReentryAndDryerHandoff() {
        service.withDryer = true
        connect()
        val control = service.maintenance
        activate("maintenance")
        await { !control.state.value.busy }
        assertTrue(control.state.value.error, control.state.value.connected)
        control.setTemperature(dev.snapmaker.reloaded.controller.Extruder.LEFT, 200)
        control.exitControl()
        assertTrue(control.exiting.value)
        activate("maintenance")
        await { !control.state.value.busy }
        assertTrue(control.state.value.error, control.state.value.connected)
        assertTrue(control.state.value.fdm!!.extruders.all { it.targetTemperature == 0.0 })
        control.exitControl()
        activate("dryer")
        await { !service.dryer.state.value.busy }
        assertFalse(service.maintenance.hasSession.value)
        assertTrue(service.dryer.state.value.error, service.dryer.state.value.connected)
        assertEquals(1, service.opens.get())
    }

    @Test fun oneConnectionSurvivesMaintenanceCalibrationAndPrintWorkspaceHandoffs() {
        connect()
        val wake = requireNotNull(ShadowPowerManager.getLatestWakeLock())
        activate("maintenance")
        await { !service.maintenance.state.value.busy }
        assertTrue(service.maintenance.state.value.error, service.maintenance.state.value.connected)
        assertTrue(wake.isHeld)
        activate("automatic")
        await { !service.autoCalibration.state.value.busy }
        assertFalse(service.maintenance.hasSession.value)
        assertTrue(service.autoCalibration.state.value.connected)
        service.autoCalibration.prepare(3, 0)
        await { !service.autoCalibration.state.value.busy }
        assertEquals(dev.snapmaker.reloaded.control.AutoBedCalibrationPhase.PREPARED, service.autoCalibration.state.value.phase)
        service.disconnectMachine()
        assertTrue(service.connection.connected)
        assertNotNull(service.routeError.value)
        service.autoCalibration.cancel()
        await { !service.autoCalibration.state.value.busy }
        activate("files")
        service.owner.prepare(artifact().directory); settle()
        await { service.owner.state.value.phase == JobPhase.READY }
        assertEquals(1, service.opens.get())
        assertFalse(service.transportClosed.get())
        service.owner.close(); settle()
        assertTrue(service.connection.connected)
        assertTrue(wake.isHeld)
        service.disconnectMachine()
        await { application.controllerAccess.available.value }
        assertTrue(service.transportClosed.get())
        assertFalse(wake.isHeld)
        assertNull(service.connection.state.value.snapshot)
    }

    @Test fun controllerRetriesKeepOriginalBytesAcrossWorkflowAndArtifactChanges() {
        connect()
        service.owner.prepare(artifact().directory); settle()
        service.owner.start(); settle()
        await { service.owner.state.value.phase == JobPhase.WORKING }
        val peer = checkNotNull(service.latestPeer)
        assertTrue(peer.advance())
        await { !peer.state.value.awaitingBatch }
        service.owner.stop(); settle()
        await { service.owner.state.value.phase == JobPhase.STOPPED && !service.owner.busy.value }
        activate("maintenance")
        await { !service.maintenance.state.value.busy }
        assertTrue(peer.repeatLastBatch())
        await { !peer.state.value.awaitingBatch }
        assertNull(peer.state.value.error)
        activate("files")
        val next = JobArtifact.import("G1 X999\n".byteInputStream(),
            application.filesDir.toPath().resolve("jobs/second"), "second.gcode")
        service.owner.prepare(next.directory); settle()
        service.owner.start(); settle()
        await { service.owner.state.value.phase == JobPhase.WORKING }
        assertTrue(peer.repeatLastBatch())
        await { !peer.state.value.awaitingBatch }
        assertNull(peer.state.value.error)
        assertNull(service.owner.state.value.servedThroughLine)
        assertTrue(peer.advance())
        await { !peer.state.value.awaitingBatch && service.owner.state.value.servedThroughLine != null }
        assertEquals(1, service.opens.get())
    }

    @Test fun ownerCannotOpenSerialWhileTheGlobalConnectionIsOff() {
        service.owner.prepare(artifact().directory); settle()
        service.maintenance.connect()
        await { !service.maintenance.state.value.busy }
        assertEquals(0, service.opens.get())
        assertNotNull(service.owner.error.value)
        assertNotNull(service.maintenance.state.value.error)
        assertTrue(application.controllerAccess.available.value)
    }

    @Test fun occupiedControllerAndFailedOpenDoNotReplayTheOpen() {
        val lease = application.controllerAccess.acquire()
        try {
            service.connectMachine()
            await { service.connection.state.value.connection == dev.snapmaker.reloaded.machine.ConnectionState.ERROR }
            assertEquals(0, service.opens.get())
            assertFalse(application.controllerAccess.available.value)
        } finally { lease.close() }
        service.failOpen = true
        service.connectMachine()
        await { service.opens.get() == 1 && service.connection.state.value.connection == dev.snapmaker.reloaded.machine.ConnectionState.ERROR }
        assertTrue(application.controllerAccess.available.value)
        service.onStartCommand(null, 0, 2)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, service.opens.get())
    }

    @Test fun foregroundFailureCannotOpenTheController() {
        shadowOf(service).setThrowInStartForeground(IllegalStateException("Foreground promotion unavailable"))
        service.connectMachine()
        await { service.connection.state.value.connection == dev.snapmaker.reloaded.machine.ConnectionState.ERROR }
        assertEquals(0, service.opens.get())
        assertTrue(application.controllerAccess.available.value)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test fun homeProbesOnlyMatchingInterruptedJobsWithoutDispatchingRecovery() {
        val file = artifact()
        val record = JobRunRecord(file.directory.fileName.toString(), file.identity, JobPhase.WORKING, null)
        destroy()
        service.lifetime.awaitTeardown()
        JobRunJournal(application.filesDir.toPath().resolve("session")).write(record)
        destroyed = false
        createService()
        val identity = dev.snapmaker.reloaded.job.StartJob(file.identity.originalMd5, file.identity.fileName, file.identity.workType.wireValue)
        service.recovery = dev.snapmaker.reloaded.simulator.SimulatedRecoveryRecord(identity.copy(fileName = "another.gcode"), 1)
        connect()
        await { service.connection.state.value.controllerState != null }
        service.checkHomeRecovery()
        await { service.requests.any { it.commandSet == 0xac && it.commandId == 7 } }
        service.disconnectMachine()
        await { !service.connection.connected && application.controllerAccess.available.value }
        assertFalse(service.owner.recoveryMode.value)
        service.recovery = dev.snapmaker.reloaded.simulator.SimulatedRecoveryRecord(identity, 1)
        connect()
        await { service.connection.state.value.controllerState != null }
        service.checkHomeRecovery()
        await { service.owner.recoveryAvailable.value && !service.owner.busy.value }
        assertEquals(file.identity, service.owner.state.value.identity)
        assertFalse(service.requests.any { it.commandSet == 0xac && it.commandId in setOf(3, 8, 9) })
    }

    @Test fun failedWorkflowAdmissionKeepsTheConnectedControllerAvailable() {
        connect()
        activate("dryer")
        await { !service.dryer.state.value.busy }
        assertNotNull(service.dryer.state.value.error)
        assertFalse(service.dryer.hasSession.value)
        assertTrue(service.connection.connected)
        activate("maintenance")
        await { !service.maintenance.state.value.busy }
        assertTrue(service.maintenance.state.value.error, service.maintenance.state.value.connected)
        assertEquals(1, service.opens.get())
    }

    @Test fun activePrintCannotBeReplacedOrDisconnected() {
        connect()
        service.owner.prepare(artifact().directory); settle()
        service.owner.start(); settle()
        await { service.owner.state.value.phase == JobPhase.WORKING }
        service.disconnectMachine()
        assertTrue(service.connection.connected)
        service.maintenance.connect()
        await { !service.maintenance.state.value.busy }
        assertNotNull(service.maintenance.state.value.error)
        assertTrue(service.owner.state.value.connected)
        assertEquals(1, service.opens.get())
        service.owner.stop(); settle()
        await { service.owner.state.value.phase == JobPhase.STOPPED && !service.owner.busy.value }
        activate("maintenance")
        await { !service.maintenance.state.value.busy }
        assertTrue(service.maintenance.state.value.error, service.maintenance.state.value.connected)
        assertEquals(1, service.opens.get())
    }

    @Test fun moduleReplacementRetainsLeaseAndRestartsSetupForNewDualHead() {
        service.coldHead = 0
        connect()
        activate("moduleReplacement")
        val replacement = service.moduleReplacement
        fun settled(expected: ModuleReplacementPhase) {
            await { !replacement.state.value.busy }
            assertEquals(replacement.state.value.error, expected, replacement.state.value.phase)
        }
        settled(ModuleReplacementPhase.UNLOAD)
        replacement.confirmUnloaded()
        settled(ModuleReplacementPhase.READY)
        replacement.enter(true)
        settled(ModuleReplacementPhase.REPLACE)
        assertFalse(service.canChangeWorkflow)
        assertFalse(service.canDisconnect)
        assertThrows(IllegalStateException::class.java) { activate("hotendReplacement") }
        replacement.confirmRestart()
        settled(ModuleReplacementPhase.RECONNECT_REQUIRED)
        await { !service.connection.connected && application.controllerAccess.available.value }
        assertFalse(service.canDisconnect)
        service.coldHead = 13
        connect()
        settled(ModuleReplacementPhase.REVIEW)
        assertEquals(13, replacement.state.value.newHead?.deviceId)
        replacement.confirmInventory()
        settled(ModuleReplacementPhase.COMPLETE)
        val serial = service.connection.state.value.snapshot!!.product.serialNumber
        val progress = dev.snapmaker.reloaded.touchscreen.jobs.FdmSetupPreferences(application)
        kotlinx.coroutines.runBlocking { progress.write(
            dev.snapmaker.reloaded.job.FdmSetupKey(serial, replacement.state.value.newHead!!.serialNumber),
            dev.snapmaker.reloaded.job.FdmSetupMilestone.COMPLETE) }
        activate("setup")
        await { !service.setup.busy.value }
        assertEquals(service.setup.error.value, dev.snapmaker.reloaded.job.FdmSetupStage.LOADING,
            service.setup.session.value?.state?.value?.stage)
        assertEquals(2, service.opens.get())
        assertEquals(1, service.requests.count { it.attribute == 0 && it.commandSet == 1 && it.commandId == 0x3d })
        assertEquals(1, service.requests.count { it.attribute == 0 && it.commandSet == 1 && it.commandId == 3 })
    }

    @Test fun cncReplacementHandsOffToTheReconnectedRotaryLaserWithoutAnotherOpen() {
        service.headId = 15
        connect()
        activate("moduleReplacement")
        val replacement = service.moduleReplacement
        fun settled(expected: ModuleReplacementPhase) {
            await { !replacement.state.value.busy }
            assertEquals(replacement.state.value.error, expected, replacement.state.value.phase)
        }
        settled(ModuleReplacementPhase.READY)
        replacement.enter(true)
        settled(ModuleReplacementPhase.REPLACE)
        assertThrows(IllegalStateException::class.java) { activate("machining") }
        replacement.confirmRestart()
        settled(ModuleReplacementPhase.RECONNECT_REQUIRED)
        await { !service.connection.connected && application.controllerAccess.available.value }
        service.headId = 14
        service.rotary = true
        connect()
        settled(ModuleReplacementPhase.REVIEW)
        assertFalse(service.canChangeWorkflow)
        replacement.confirmInventory()
        settled(ModuleReplacementPhase.COMPLETE)
        val head = replacement.state.value.guideHead
        assertEquals(14, head?.deviceId)
        activate("machining")
        val machine = checkNotNull(service.machining.value)
        assertEquals(head, machine.head)
        assertEquals(6, machine.rotary?.deviceId)
        assertEquals(2, service.opens.get())
        assertEquals(ModuleReplacementPhase.DISCONNECTED, replacement.state.value.phase)
    }

    @Test fun hotendRestartKeepsGuidanceUntilTheGlobalConnectionIsReopened() {
        connect()
        activate("hotendReplacement")
        val replacement = service.hotendReplacement
        fun settled() = await { !replacement.state.value.busy }
        settled()
        replacement.prepare(); settled()
        replacement.heat(200, 200); settled()
        service.latestPeer!!.simulateNozzleTemperature(0, 200.0)
        service.latestPeer!!.simulateNozzleTemperature(1, 200.0)
        replacement.confirmHeated(); settled()
        replacement.confirmFilamentCleared(); settled()
        service.latestPeer!!.simulateNozzleTemperature(0, 45.0)
        service.latestPeer!!.simulateNozzleTemperature(1, 45.0)
        replacement.enterReplacement(); settled()
        assertNull(replacement.state.value.error)
        replacement.confirmReplacementAndRestart(); settled()
        await { !service.connection.connected && application.controllerAccess.available.value }
        assertEquals(dev.snapmaker.reloaded.control.HotendReplacementPhase.RECONNECT_REQUIRED, replacement.state.value.phase)
        assertTrue(replacement.hasSession.value)
        assertTrue(ShadowPowerManager.getLatestWakeLock()?.isHeld == true)
        assertEquals(1, service.opens.get())
        connect()
        await { replacement.state.value.phase == dev.snapmaker.reloaded.control.HotendReplacementPhase.COMPLETE && !replacement.state.value.busy }
        assertNull(replacement.state.value.error)
        assertEquals(2, service.opens.get())
        activate("files")
        assertTrue(service.connection.connected)
        assertFalse(service.transportClosed.get())
    }

    @Test fun emergencyRestartRequiresGlobalReconnectAndDoesNotRepeatRestart() {
        service.emergencyButtonPressed = true
        connect()
        activate("emergency")
        val emergency = service.emergencyStop
        fun settled() = await { !emergency.state.value.busy }
        settled()
        emergency.restart(); settled()
        assertNotNull(emergency.state.value.error)
        assertFalse(service.latestPeer!!.replacementState().restartRequested)
        service.latestPeer!!.simulateEmergencyButton(false)
        emergency.refresh(); settled()
        emergency.restart(); settled()
        await { !service.connection.connected && application.controllerAccess.available.value }
        assertEquals(dev.snapmaker.reloaded.control.EmergencyStopPhase.RECONNECT_REQUIRED, emergency.state.value.phase)
        assertEquals(1, service.opens.get())
        service.emergencyButtonPressed = false
        connect()
        await { emergency.state.value.phase == dev.snapmaker.reloaded.control.EmergencyStopPhase.COMPLETE && !emergency.state.value.busy }
        assertEquals(2, service.opens.get())
        assertFalse(service.latestPeer!!.replacementState().restartRequested)
        activate("maintenance")
        await { service.maintenance.state.value.connected && !service.maintenance.state.value.busy }
        assertEquals(2, service.opens.get())
    }

    @Test fun destructionDuringOpenRetainsAdmissionUntilTheLateTransportIsClosed() {
        service.holdOpen = true
        service.connectMachine()
        await { service.opens.get() == 1 }
        destroy()
        assertFalse(application.controllerAccess.available.value)
        service.allowOpen.countDown()
        service.lifetime.awaitTeardown()
        assertTrue(application.controllerAccess.available.value)
        assertTrue(service.transportClosed.get())
    }

    @Test fun destructionWaitsForReaderBeforeReleasingAdmissionAndWakeLock() {
        service.holdReaderExit = true
        connect()
        val wake = requireNotNull(ShadowPowerManager.getLatestWakeLock())
        destroy()
        await { service.transportClosed.get() }
        assertTrue(wake.isHeld)
        assertFalse(application.controllerAccess.available.value)
        service.allowReaderExit.countDown()
        service.lifetime.awaitTeardown()
        assertTrue(application.controllerAccess.available.value)
        assertFalse(wake.isHeld)
        assertEquals(1, service.opens.get())
    }

    private fun connect() {
        service.connectMachine()
        await { service.connection.connected || service.connection.state.value.connection == dev.snapmaker.reloaded.machine.ConnectionState.ERROR }
        assertTrue(service.connection.state.value.error, service.connection.connected)
    }

    private fun activate(route: String) {
        val result = java.util.concurrent.atomic.AtomicReference<Result<Unit>?>()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            result.set(runCatching { service.activate(route) })
        }
        await { result.get() != null }
        result.get()!!.getOrThrow()
    }

    private fun artifact(): JobArtifact {
        val directory = application.filesDir.toPath().resolve("jobs/service-test")
        Files.createDirectories(directory.parent)
        return JobArtifact.import(";header_type: 3dp\nG1 X1\n".byteInputStream(), directory, "part.gcode")
    }

    private fun settle() = await { !service.owner.busy.value }
    private fun destroy() {
        if (!destroyed) { controller.destroy(); destroyed = true }
    }
    private fun await(ready: () -> Boolean) {
        awaitMainState(ready = ready, timeoutSeconds = 8, runDelayed = false)
    }

    class TestPrintService : MachinePrintService() {
        val lifetime get() = checkNotNull(scope.coroutineContext[kotlinx.coroutines.Job])
        private val reports by lazy { scope.reportScope() }
        // I/O events can change test observables without scheduling a UI update.
        private val main by lazy { android.os.Handler(Looper.getMainLooper()) }
        private fun signalIo() { main.post {} }
        override fun onCreate() {
            super.onCreate()
            // State changes on the reader dispatcher must wake the paused main queue too.
            scope.launch { connection.state.collect {} }
        }
        val opens = AtomicInteger()
        val stockStops = AtomicInteger()
        var failHandover = false
        var stockStopped: () -> Unit = {}
        override fun stopStockApplication() {
            stockStops.incrementAndGet()
            check(!failHandover) { "Test handover rejected" }
            stockStopped()
        }
        val transportClosed = AtomicBoolean()
        val allowReaderExit = CountDownLatch(1)
        val allowOpen = CountDownLatch(1)
        var holdReaderExit = false
        var holdOpen = false
        var failOpen = false
        var recovery: dev.snapmaker.reloaded.simulator.SimulatedRecoveryRecord? = null
        var withDryer = false
        var headId = 13
        var rotary = false
        var withAccessories = false
        var coldHead: Int? = null
        val requests = java.util.concurrent.CopyOnWriteArrayList<dev.snapmaker.reloaded.protocol.SacpFrame>()
        var emergencyButtonPressed: Boolean? = null
        var latestPeer: SimulatedJobController? = null
            private set

        override fun openTransport(): ByteTransport {
            check(!(application as ArtisanApplication).controllerAccess.available.value) {
                "Transport opened before obtaining process admission"
            }
            opens.incrementAndGet()
            if (holdOpen) {
                signalIo()
                check(allowOpen.await(8, TimeUnit.SECONDS))
            }
            check(!failOpen) { "Test transport unavailable" }
            val dryer = if (withDryer) SimulatedDryerState(DryerReadings(0, 25, 25, 25, 45, 0, 1800, 1800, 3600, 1, 1)) else null
            val peer = SimulatedJobController(subscriptionScope = reports, scenario = if (withAccessories) dev.snapmaker.reloaded.simulator.JobScenario.FDM_WITH_ACCESSORIES
                else dev.snapmaker.reloaded.simulator.JobScenario.NORMAL, recovery = recovery, dryer = dryer, emergencyButtonPressed = emergencyButtonPressed,
                toolheadId = coldHead ?: headId, rotary = rotary, coldBootAmbientCelsius = coldHead?.let { 24.0 })
            latestPeer = peer
            val closed = AtomicBoolean()
            transportClosed.set(false)
            return object : ByteTransport {
                override fun read(buffer: ByteArray): Int {
                    val count = peer.read(buffer)
                    if (count < 0 && holdReaderExit) check(allowReaderExit.await(8, TimeUnit.SECONDS))
                    return count
                }
                private val decoder = dev.snapmaker.reloaded.protocol.SacpStreamDecoder()
                override fun write(bytes: ByteArray) {
                    val frames = synchronized(decoder) { decoder.feed(bytes) }
                    requests.addAll(frames)
                    peer.write(bytes)
                    signalIo()
                }
                override fun close() {
                    if (closed.compareAndSet(false, true)) { peer.close(); transportClosed.set(true); signalIo() }
                }
            }
        }
    }
}
