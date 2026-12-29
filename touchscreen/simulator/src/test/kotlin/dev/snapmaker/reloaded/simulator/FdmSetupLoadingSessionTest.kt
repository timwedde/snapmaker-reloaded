package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class FdmSetupLoadingSessionTest {
    private class Fixture(scenario: JobScenario = JobScenario.NORMAL) : BaseSessionFixture(scenario = scenario) {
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
        private val transport = intercept(
            readBufferSize = 1024,
            onOutgoing = { frame ->
                if (frame.attribute == 0) {
                    if (frame.isCommand(1, 0x31)) workFrame = false
                    if (frame.isCommand(1, 0x34)) moved = true
                    if (nativeSwitchPosition && frame.isCommand(0x10, 5) && frame.payload[1].toInt() == 1) nativeSwitched = true
                    if (frame.isCommand(0x10, 9)) loadSent.complete(Unit)
                }
                frame
            },
            onIncoming = { frame ->
                if (frame.isCommand(0x10, 0x0c) && suppressLoadCompletion) return@intercept emptyList()
                val changed = when {
                    frame.isCommand(0x10, 0x0c) && rejectLoadCompletion -> frame.withResult(17)
                    savedRecovery && frame.isRecoveryInfoReply() -> frame.withResult(0)
                    frame.commandSet == 1 && (frame.attribute == 1 && frame.commandId == 0x30 ||
                        frame.attribute == 0 && frame.commandId == 0x33) -> frame.withPayload { bytes ->
                        val completion = frame.commandId == 0x33
                        if (workFrame) bytes[2] = 1
                        if (invalidCoordinateAxes) bytes[10] = 0
                        bytes.putIntLE(22, ((originOffset + if (completion && changedMovementOrigin) 1.0 else 0.0) * 1000).toInt())
                        if (moved && nativeClamp || completion && mismatchMovementReadback) bytes.putIntLE(6, 325000)
                        if (nativeSwitched) {
                            bytes.putIntLE(6, 340000); bytes.putIntLE(11, 12000); bytes.putIntLE(16, 26000)
                        }
                    }
                    else -> frame
                }
                listOf(changed)
            },
        )
        val controller = ControllerSession(scope, { transport })
        val loading = FdmSetupLoadingSession(scope, controller)
        suspend fun connect() { controller.connect(); loading.attach() }
        override suspend fun closeResources() { try { loading.detach() } finally { controller.close() } }
        fun heat(extruder: Int, temperature: Double) { peer.simulateNozzleTemperature(extruder, temperature); peer.reportExtruders() }
    }

    @Test fun nativeReachedPositionAndNozzleSwitchReadbacksReplaceSyntheticEnvelopeRequirements() = runBlocking {
        withFixture(Fixture()) { f ->
            f.workFrame = true
            f.originOffset = 0.5
            f.nativeClamp = true
            f.nativeSwitchPosition = true
            f.peer.simulateHomed(false)
            f.connect()
            f.loading.refresh() // Frame selection does not imply homing or completed preparation.
            f.loading.prepare()
            assertEquals(1, f.count(1, 0x31))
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
            assertEquals(2, f.count(0x10, 9))
        }
    }

    @Test fun changedOriginsAndInconsistentMovementCompletionCannotPrepareOrReplayHeaters() = runBlocking {
        for (changedOrigin in listOf(false, true)) {
            withFixture(Fixture()) { f ->
                f.changedMovementOrigin = changedOrigin
                f.mismatchMovementReadback = !changedOrigin
                f.connect()
                rejects { f.loading.prepare() }
                assertEquals(FdmSetupLoadingPhase.UNKNOWN, f.loading.state.value.phase)
                assertEquals(1, f.count(1, 0x34))
                assertEquals(0, f.count(0x10, 2))
                assertEquals(0, f.count(0x14, 4))
                rejects { f.loading.prepare() }
                assertEquals(1, f.count(1, 0x34))
            }
        }
    }

    @Test fun recoveryAndInvalidCoordinatesRejectLoadingBeforePreparationEffects() = runBlocking {
        for (recovery in listOf(false, true)) {
            withFixture(Fixture()) { f ->
                f.connect()
                f.savedRecovery = recovery
                f.invalidCoordinateAxes = !recovery
                rejects { f.loading.prepare() }
                assertEquals(FdmSetupLoadingPhase.READY, f.loading.state.value.phase)
                assertEquals(0, f.count(1, 0x35))
                assertEquals(0, f.count(1, 0x34))
                assertEquals(0, f.count(0x10, 2))
            }
        }
        withFixture(Fixture()) { f ->
            f.savedRecovery = true
            f.workFrame = true
            rejects { f.connect() }
            assertTrue(f.controller.connected)
            assertFalse(f.loading.state.value.connected)
            assertEquals(0, f.count(1, 0x31))
        }
    }

    @Test fun stockPreparationAndRepeatedOperatorLoadsRetainOneControllerThroughBothNozzles() = runBlocking {
        for (scenario in listOf(JobScenario.NORMAL, JobScenario.EARLY_COMPLETION)) {
            withFixture(Fixture(scenario), timeoutMs = 20000) { f ->
                assertTrue(f.requests.isEmpty())
                f.peer.simulateHomed(false)
                f.heat(0, 25.0); f.heat(1, 25.0)
                f.connect(); f.loading.prepare()
                assertEquals(FdmSetupLoadingPhase.LEFT, f.loading.state.value.phase)
                assertEquals(listOf(205.0, 220.0), f.loading.state.value.fdm!!.extruders.map { it.targetTemperature })
                assertEquals(listOf(65, 65), f.loading.state.value.bed!!.zones.map { it.targetTemperature })
                assertEquals(1, f.count(1, 0x35))
                val move = f.commands(1, 0x34).single()
                val reader = PayloadReader(move.payload)
                assertEquals(3, reader.u8())
                assertEquals(listOf(0 to 375.0, 1 to 15.0, 2 to 25.0), List(3) { reader.u8() to reader.fixed() })
                assertEquals(6000, reader.u16())
                assertEquals(0, f.count(0x10, 9))
                rejects { f.loading.confirmLoaded() }
                rejects { f.loading.load() }
                f.heat(0, 200.0)
                rejects { f.loading.load() }
                f.heat(0, 201.0)
                f.loading.state.first { it.canLoad }
                assertEquals(0, f.count(0x10, 9))
                f.loading.load(); f.loading.load()
                assertEquals(2, f.loading.state.value.leftLoads)
                assertTrue(f.loading.state.value.canConfirmLoaded)
                assertEquals(FdmSetupLoadingPhase.LEFT, f.loading.state.value.phase)
                f.loading.confirmLoaded()
                assertEquals(FdmSetupLoadingPhase.RIGHT, f.loading.state.value.phase)
                assertEquals(listOf(150.0, 220.0), f.loading.state.value.fdm!!.extruders.map { it.targetTemperature })
                assertEquals(1, f.count(0x10, 5))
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
                assertEquals(3, f.count(0x10, 9))
            }
        }
    }

    @Test fun ownedPresenceAndFreshActiveNozzleFeedbackGateExtrusion() = runBlocking {
        withFixture(Fixture()) { f ->
            f.connect(); f.loading.prepare()
            f.heat(0, 210.0)
            f.peer.simulateFilamentPresence(0, false); f.peer.reportExtruders()
            f.loading.state.first { !it.canLoad }
            rejects { f.loading.load() }
            assertEquals(FdmSetupLoadingPhase.LEFT, f.loading.state.value.phase)
            assertEquals(0, f.count(0x10, 9))
            f.peer.simulateFilamentPresence(0, true); f.peer.reportExtruders()
            f.loading.state.first { it.canLoad }
            f.loading.load()
            f.peer.simulateActiveNozzle(1); f.peer.reportExtruders()
            f.loading.state.first { it.phase == FdmSetupLoadingPhase.UNKNOWN }
            rejects { f.loading.load() }; rejects { f.loading.confirmLoaded() }
            assertEquals(1, f.count(0x10, 9))
        }
    }

    @Test fun homeFailuresPreventTargetsOrLoading() = runBlocking {
        withFixture(Fixture()) { f ->
            f.connect()
            val fault = MachineFault(0, 0, 1)
            f.peer.reportFault(FaultNotification.Raised(fault, listOf(14)))
            f.loading.state.first { it.faults?.restrictions == listOf(14) }
            rejects { f.loading.prepare() }
            assertEquals(0, f.count(1, 0x35))
            f.peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
            f.loading.state.first { it.faults?.restrictions?.isEmpty() == true }
            f.peer.simulateHomeResult(1)
            rejects { f.loading.prepare() }
            assertEquals(FdmSetupLoadingPhase.UNKNOWN, f.loading.state.value.phase)
            assertEquals(0, f.count(1, 0x34))
            assertEquals(0, f.count(0x10, 2))
            assertEquals(0, f.count(0x10, 9))
        }
    }

    @Test fun completionFailureAndPendingDetachNeverAuthorizeConfirmationOrReplay() = runBlocking {
        for (missing in listOf(false, true)) {
            withFixture(Fixture(), timeoutMs = 20000) { f ->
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
                assertEquals(1, f.count(0x10, 9))
                assertEquals(0, f.count(0x10, 5))
            }
        }
    }

    @Test fun observedRestrictionsLatchAcrossClearWithoutHeaterOrExtrusionReplay() = runBlocking {
        withFixture(Fixture()) { f ->
            f.connect(); f.loading.prepare()
            val fault = MachineFault(1, 13, 1)
            f.peer.reportFault(FaultNotification.Raised(fault, listOf(8)))
            f.loading.state.first { it.phase == FdmSetupLoadingPhase.UNKNOWN }
            f.peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
            f.loading.state.first { it.faults?.restrictions?.isEmpty() == true }
            rejects { f.loading.refresh() }; rejects { f.loading.load() }; rejects { f.loading.prepare() }
            assertEquals(FdmSetupLoadingPhase.UNKNOWN, f.loading.state.value.phase)
            assertEquals(2, f.count(0x10, 2))
            assertEquals(0, f.count(0x10, 9))
        }
    }
}
