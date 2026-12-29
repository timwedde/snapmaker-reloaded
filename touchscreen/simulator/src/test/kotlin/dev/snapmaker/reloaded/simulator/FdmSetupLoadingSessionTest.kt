package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class FdmSetupLoadingSessionTest {
    private class Fixture(scenario: JobScenario = JobScenario.NORMAL) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reportScope = SimulationReportClock(scope).scope
        val peer = SimulatedJobController(scenario, subscriptionScope = reportScope)
        val requests = java.util.concurrent.CopyOnWriteArrayList<SacpFrame>()
        val loadSent = CompletableDeferred<Unit>()
        @Volatile var savedRecovery = false
        @Volatile var nativeClamp = false
        @Volatile var nativeSwitchPosition = false
        @Volatile var nativeSwitched = false
        @Volatile var moved = false
        @Volatile var workFrame = false
        @Volatile var originOffset = 0.0
        @Volatile var changedMovementOrigin = false
        @Volatile var mismatchMovementReadback = false
        @Volatile var invalidCoordinateAxes = false
        @Volatile var suppressLoadCompletion = false
        @Volatile var rejectLoadCompletion = false
        private val transport = InterceptingTransport(
            peer = peer,
            readBufferSize = 1024,
            onOutgoing = { frame ->
                if (frame.attribute == 0) {
                    requests.add(frame)
                    if (frame.commandSet == 1 && frame.commandId == 0x31) workFrame = false
                    if (frame.commandSet == 1 && frame.commandId == 0x34) moved = true
                    if (nativeSwitchPosition && frame.commandSet == 0x10 && frame.commandId == 5 && frame.payload[1].toInt() == 1) nativeSwitched = true
                    if (frame.commandSet == 0x10 && frame.commandId == 9) loadSent.complete(Unit)
                }
                frame
            },
            onIncoming = { frame ->
                if (frame.commandSet == 0x10 && frame.commandId == 0x0c && suppressLoadCompletion) emptyList()
                else {
                    val changed = if (frame.commandSet == 0x10 && frame.commandId == 0x0c && rejectLoadCompletion)
                        frame.copy(payload = byteArrayOf(17))
                    else if (savedRecovery && frame.attribute == 1 && frame.commandSet == 0xac && frame.commandId == 7)
                        frame.copy(payload = byteArrayOf(0))
                    else if (frame.commandSet == 1 && (frame.attribute == 1 && frame.commandId == 0x30 ||
                        frame.attribute == 0 && frame.commandId == 0x33)) {
                        val completion = frame.commandId == 0x33
                        val bytes = frame.payload.copyOf()
                        if (workFrame) bytes[2] = 1
                        if (invalidCoordinateAxes) bytes[10] = 0
                        payload { i32(((originOffset + if (completion && changedMovementOrigin) 1.0 else 0.0) * 1000).toInt()) }.copyInto(bytes, 22)
                        if (moved && nativeClamp || completion && mismatchMovementReadback) payload { i32(325000) }.copyInto(bytes, 6)
                        if (nativeSwitched) {
                            payload { i32(340000) }.copyInto(bytes, 6)
                            payload { i32(12000) }.copyInto(bytes, 11)
                            payload { i32(26000) }.copyInto(bytes, 16)
                        }
                        frame.copy(payload = bytes)
                    } else frame
                    listOf(changed)
                }
            },
        )
        val controller = ControllerSession(scope, { transport })
        val loading = FdmSetupLoadingSession(scope, controller)
        suspend fun connect() { controller.connect(); loading.attach() }
        suspend fun close() = withContext(NonCancellable) {
            try { loading.detach() }
            finally { try { controller.close() } finally { scope.coroutineContext[Job]!!.cancelAndJoin() } }
        }
        fun commands(set: Int, id: Int) = requests.filter { it.commandSet == set && it.commandId == id }
        fun heat(extruder: Int, temperature: Double) { peer.simulateNozzleTemperature(extruder, temperature); peer.reportExtruders() }
    }

    @Test fun nativeReachedPositionAndNozzleSwitchReadbacksReplaceSyntheticEnvelopeRequirements() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.workFrame = true
                f.originOffset = 0.5
                f.nativeClamp = true
                f.nativeSwitchPosition = true
                f.peer.simulateHomed(false)
                f.connect()
                f.loading.refresh() // Frame selection does not imply homing or completed preparation.
                f.loading.prepare()
                assertEquals(1, f.commands(1, 0x31).size)
                assertEquals(325.0, f.loading.state.value.coordinates!!.coordinates.single { it.axis == 0 }.value, 0.0)
                assertEquals(0.5, f.loading.state.value.coordinates!!.originOffsets.single { it.axis == 0 }.value, 0.0)
                f.heat(0, 205.0)
                f.loading.load()
                f.loading.confirmLoaded()
                assertEquals(FdmSetupLoadingPhase.RIGHT, f.loading.state.value.phase)
                assertEquals(listOf(340.0, 12.0, 26.0), f.loading.state.value.coordinates!!.coordinates.map { it.value })
                f.heat(1, 220.0)
                f.loading.load()
                f.loading.confirmLoaded()
                assertEquals(FdmSetupLoadingPhase.COMPLETE, f.loading.state.value.phase)
                assertEquals(2, f.commands(0x10, 9).size)
            } finally { f.close() }
        }
    }

    @Test fun changedOriginsAndInconsistentMovementCompletionCannotPrepareOrReplayHeaters() = runBlocking {
        withTimeout(15000) {
            for (changedOrigin in listOf(false, true)) {
                val f = Fixture()
                try {
                    f.changedMovementOrigin = changedOrigin
                    f.mismatchMovementReadback = !changedOrigin
                    f.connect()
                    rejects { f.loading.prepare() }
                    assertEquals(FdmSetupLoadingPhase.UNKNOWN, f.loading.state.value.phase)
                    assertEquals(1, f.commands(1, 0x34).size)
                    assertTrue(f.commands(0x10, 2).isEmpty())
                    assertTrue(f.commands(0x14, 4).isEmpty())
                    rejects { f.loading.prepare() }
                    assertEquals(1, f.commands(1, 0x34).size)
                } finally { f.close() }
            }
        }
    }

    @Test fun recoveryAndInvalidCoordinatesRejectLoadingBeforePreparationEffects() = runBlocking {
        withTimeout(15000) {
            for (recovery in listOf(false, true)) {
                val f = Fixture()
                try {
                    f.connect()
                    f.savedRecovery = recovery
                    f.invalidCoordinateAxes = !recovery
                    rejects { f.loading.prepare() }
                    assertEquals(FdmSetupLoadingPhase.READY, f.loading.state.value.phase)
                    assertTrue(f.commands(1, 0x35).isEmpty())
                    assertTrue(f.commands(1, 0x34).isEmpty())
                    assertTrue(f.commands(0x10, 2).isEmpty())
                } finally { f.close() }
            }
            val f = Fixture()
            try {
                f.savedRecovery = true
                f.workFrame = true
                rejects { f.connect() }
                assertTrue(f.controller.connected)
                assertFalse(f.loading.state.value.connected)
                assertTrue(f.commands(1, 0x31).isEmpty())
            } finally { f.close() }
        }
    }

    @Test fun stockPreparationAndRepeatedOperatorLoadsRetainOneControllerThroughBothNozzles() = runBlocking {
        for (scenario in listOf(JobScenario.NORMAL, JobScenario.EARLY_COMPLETION)) {
            withTimeout(20000) {
                val f = Fixture(scenario)
                try {
                    assertTrue(f.requests.isEmpty())
                    f.peer.simulateHomed(false)
                    f.heat(0, 25.0); f.heat(1, 25.0)
                    f.connect(); f.loading.prepare()
                    assertEquals(FdmSetupLoadingPhase.LEFT, f.loading.state.value.phase)
                    assertEquals(listOf(205.0, 220.0), f.loading.state.value.fdm!!.extruders.map { it.targetTemperature })
                    assertEquals(listOf(65, 65), f.loading.state.value.bed!!.zones.map { it.targetTemperature })
                    assertEquals(1, f.commands(1, 0x35).size)
                    val move = f.commands(1, 0x34).single()
                    val reader = PayloadReader(move.payload)
                    assertEquals(3, reader.u8())
                    assertEquals(listOf(0 to 375.0, 1 to 15.0, 2 to 25.0), List(3) { reader.u8() to reader.fixed() })
                    assertEquals(6000, reader.u16())
                    assertTrue(f.commands(0x10, 9).isEmpty())
                    rejects { f.loading.confirmLoaded() }
                    rejects { f.loading.load() }
                    f.heat(0, 200.0)
                    rejects { f.loading.load() }
                    f.heat(0, 201.0)
                    f.loading.state.first { it.canLoad }
                    assertTrue(f.commands(0x10, 9).isEmpty())
                    f.loading.load(); f.loading.load()
                    assertEquals(2, f.loading.state.value.leftLoads)
                    assertTrue(f.loading.state.value.canConfirmLoaded)
                    assertEquals(FdmSetupLoadingPhase.LEFT, f.loading.state.value.phase)
                    f.loading.confirmLoaded()
                    assertEquals(FdmSetupLoadingPhase.RIGHT, f.loading.state.value.phase)
                    assertEquals(listOf(150.0, 220.0), f.loading.state.value.fdm!!.extruders.map { it.targetTemperature })
                    assertEquals(1, f.commands(0x10, 5).size)
                    rejects { f.loading.confirmLoaded() }
                    f.heat(1, 221.0)
                    f.loading.state.first { it.canLoad }
                    f.loading.load(); f.loading.confirmLoaded()
                    assertEquals(FdmSetupLoadingPhase.COMPLETE, f.loading.state.value.phase)
                    assertEquals(listOf(150.0, 150.0), f.loading.state.value.fdm!!.extruders.map { it.targetTemperature })
                    assertEquals(1, f.loading.state.value.rightLoads)
                    assertEquals(3, f.peer.state.value.extrusionReports)
                    for (command in f.commands(0x10, 9)) {
                        val recipe = PayloadReader(command.payload)
                        assertEquals(f.loading.state.value.fdm!!.key, recipe.u8())
                        assertEquals(0, recipe.u8())
                        assertEquals(listOf(160.0, 240.0, 16.0, 1500.0), List(4) { recipe.fixed() })
                    }
                    rejects { f.loading.load() }
                    f.loading.detach()
                    assertTrue(f.controller.connected)
                    assertEquals(3, f.controller.query(ReadOnlyCommands.productInfo()).model)
                    assertEquals(3, f.commands(0x10, 9).size)
                } finally { f.close() }
            }
        }
    }

    @Test fun ownedPresenceAndFreshActiveNozzleFeedbackGateExtrusion() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.connect(); f.loading.prepare()
                f.heat(0, 210.0)
                f.peer.simulateFilamentPresence(0, false); f.peer.reportExtruders()
                f.loading.state.first { !it.canLoad }
                rejects { f.loading.load() }
                assertEquals(FdmSetupLoadingPhase.LEFT, f.loading.state.value.phase)
                assertTrue(f.commands(0x10, 9).isEmpty())
                f.peer.simulateFilamentPresence(0, true); f.peer.reportExtruders()
                f.loading.state.first { it.canLoad }
                f.loading.load()
                f.peer.simulateActiveNozzle(1); f.peer.reportExtruders()
                f.loading.state.first { it.phase == FdmSetupLoadingPhase.UNKNOWN }
                rejects { f.loading.load() }; rejects { f.loading.confirmLoaded() }
                assertEquals(1, f.commands(0x10, 9).size)
            } finally { f.close() }
        }
    }

    @Test fun homeFailuresPreventTargetsOrLoading() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.connect()
                val fault = MachineFault(0, 0, 1)
                f.peer.reportFault(FaultNotification.Raised(fault, listOf(14)))
                f.loading.state.first { it.faults?.restrictions == listOf(14) }
                rejects { f.loading.prepare() }
                assertTrue(f.commands(1, 0x35).isEmpty())
                f.peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
                f.loading.state.first { it.faults?.restrictions?.isEmpty() == true }
                f.peer.simulateHomeResult(1)
                rejects { f.loading.prepare() }
                assertEquals(FdmSetupLoadingPhase.UNKNOWN, f.loading.state.value.phase)
                assertTrue(f.commands(1, 0x34).isEmpty())
                assertTrue(f.commands(0x10, 2).isEmpty())
                assertTrue(f.commands(0x10, 9).isEmpty())
            } finally { f.close() }
        }
    }

    @Test fun completionFailureAndPendingDetachNeverAuthorizeConfirmationOrReplay() = runBlocking {
        withTimeout(20000) {
            for (missing in listOf(false, true)) {
                val f = Fixture()
                try {
                    f.connect(); f.loading.prepare(); f.heat(0, 210.0)
                    if (missing) {
                        f.suppressLoadCompletion = true
                        val pending = launch { f.loading.load() }
                        f.loadSent.await()
                        assertTrue(f.loading.state.value.busy)
                        rejects { f.loading.confirmLoaded() }
                        f.loading.detach(); pending.join()
                        assertFalse(f.controller.connected)
                    } else {
                        f.rejectLoadCompletion = true
                        rejects { f.loading.load() }
                        rejects { f.loading.confirmLoaded() }
                    }
                    assertEquals(FdmSetupLoadingPhase.UNKNOWN, f.loading.state.value.phase)
                    assertEquals(0, f.loading.state.value.leftLoads)
                    assertEquals(1, f.commands(0x10, 9).size)
                    assertTrue(f.commands(0x10, 5).isEmpty())
                } finally { f.close() }
            }
        }
    }

    @Test fun observedRestrictionsLatchAcrossClearWithoutHeaterOrExtrusionReplay() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.connect(); f.loading.prepare()
                val fault = MachineFault(1, 13, 1)
                f.peer.reportFault(FaultNotification.Raised(fault, listOf(8)))
                f.loading.state.first { it.phase == FdmSetupLoadingPhase.UNKNOWN }
                f.peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
                f.loading.state.first { it.faults?.restrictions?.isEmpty() == true }
                rejects { f.loading.refresh() }; rejects { f.loading.load() }; rejects { f.loading.prepare() }
                assertEquals(FdmSetupLoadingPhase.UNKNOWN, f.loading.state.value.phase)
                assertEquals(2, f.commands(0x10, 2).size)
                assertTrue(f.commands(0x10, 9).isEmpty())
            } finally { f.close() }
        }
    }
}
