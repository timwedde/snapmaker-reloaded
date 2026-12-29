package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class ManualBedCalibrationSessionTest {
    private class Fixture(scenario: JobScenario = JobScenario.NORMAL) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reportScope = SimulationReportClock(scope).scope
        val peer = SimulatedJobController(scenario, subscriptionScope = reportScope)
        val firstPointSent = CompletableDeferred<Unit>()
        @Volatile var completionResult: Int? = null
        @Volatile var changedPointFrame = false
        @Volatile var stableOriginMilliunits = 0
        @Volatile var recoveryPresent = false
        @Volatile var workspaceSelected = false
        @Volatile var modeTransientDuringPoint = false
        @Volatile var faultDuringPoint = false
        val requests = java.util.concurrent.CopyOnWriteArrayList<SacpFrame>()
        private val transport = InterceptingTransport(
            peer = peer,
            readBufferSize = 128,
            onOutgoing = { frame ->
                if (frame.attribute == 0) {
                    if (faultDuringPoint && frame.commandSet == 0xa0 && frame.commandId == 4) {
                        faultDuringPoint = false
                        val fault = MachineFault(1, 13, 1)
                        peer.reportFault(FaultNotification.Raised(fault, listOf(8)))
                        peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
                    }
                    if (modeTransientDuringPoint && frame.commandSet == 0xa0 && frame.commandId == 4) {
                        modeTransientDuringPoint = false
                        peer.simulateControllerState(0); peer.reportControllerState()
                        peer.simulateControllerState(null); peer.reportControllerState()
                    }
                    if (frame.commandSet == 1 && frame.commandId == 0x31) workspaceSelected = false
                }
                frame
            },
            afterOutgoing = { frames ->
                frames.filter { it.attribute == 0 }.forEach {
                    requests.add(it)
                    if (it.commandSet == 0xa0 && it.commandId == 4) firstPointSent.complete(Unit)
                }
            },
            onIncoming = { frame ->
                val changed = when {
                    frame.commandSet == 0xa0 && frame.commandId == 0x0b && completionResult != null ->
                        frame.copy(payload = byteArrayOf(checkNotNull(completionResult).toByte()))
                    frame.commandSet == 0xac && frame.commandId == 7 && recoveryPresent ->
                        frame.copy(payload = byteArrayOf(0))
                    frame.commandSet == 1 && frame.commandId in setOf(0x30, 0x33) -> {
                        val data = frame.payload.copyOf()
                        data[2] = if (workspaceSelected) 1 else 0
                        val buffer = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        // Native logical XY need not match nominal mesh constants.
                        buffer.putInt(6, buffer.getInt(6) + stableOriginMilliunits)
                        buffer.putInt(22, stableOriginMilliunits + if (changedPointFrame &&
                            peer.manualBedCalibrationState().currentPoint != null) 1000 else 0)
                        frame.copy(payload = data)
                    }
                    else -> frame
                }
                listOf(changed)
            },
        )
        val session = ManualBedCalibrationSession(scope, { transport })
        suspend fun close() {
            session.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
        fun count(set: Int, id: Int) = requests.count { it.commandSet == set && it.commandId == id }
    }

    @Test fun selectsMachineFrameAndAcceptsStableNonzeroOriginsThroughSave() = runBlocking {
        withTimeout(15000) {
            val fixture = Fixture()
            try {
                fixture.workspaceSelected = true
                fixture.stableOriginMilliunits = -45000
                fixture.session.connect()
                assertEquals(1, fixture.count(1, 0x31))
                fixture.session.begin(2)
                fixture.session.adjustZ(FixedPoint(-20))
                repeat(3) { fixture.session.nextPoint() }
                fixture.session.save()
                assertEquals(ManualBedCalibrationPhase.SAVED, fixture.session.state.value.phase)
                assertEquals(-45.0, fixture.session.state.value.coordinates!!.originOffsets.single { it.axis == 0 }.value, 0.001)
                assertEquals(2, fixture.count(0xac, 7))
                assertEquals(1, fixture.count(0xa0, 6))
            } finally { fixture.close() }
        }
    }

    @Test fun recoveryAtConnectOrBeforeBeginRejectsMachineEffects() = runBlocking {
        withTimeout(15000) {
            for (atConnect in listOf(true, false)) {
                val fixture = Fixture()
                try {
                    fixture.peer.simulateHomed(false)
                    if (atConnect) {
                        fixture.workspaceSelected = true
                        fixture.recoveryPresent = true
                        rejects { fixture.session.connect() }
                    } else {
                        fixture.session.connect()
                        fixture.recoveryPresent = true
                        rejects { fixture.session.begin(3) }
                    }
                    assertEquals(ManualBedCalibrationPhase.READY, fixture.session.state.value.phase)
                    assertEquals(0, fixture.count(1, 0x31))
                    assertEquals(0, fixture.count(1, 0x35))
                    assertEquals(0, fixture.count(0xa0, 0))
                    assertEquals(0, fixture.count(0xa0, 4))
                } finally { fixture.close() }
            }
        }
    }

    @Test fun rapidModeDepartureAndReturnDuringPointLatchesUnknown() = runBlocking {
        withTimeout(15000) {
            val fixture = Fixture()
            try {
                fixture.session.connect()
                fixture.modeTransientDuringPoint = true
                rejects { fixture.session.begin(3) }
                assertEquals(ManualBedCalibrationPhase.UNKNOWN, fixture.session.state.value.phase)
                assertEquals(0, fixture.session.state.value.ordinal)
                rejects { fixture.session.nextPoint() }
                rejects { fixture.session.save() }
                assertEquals(1, fixture.count(0xa0, 4))
                assertEquals(0, fixture.count(0xa0, 6))
                fixture.session.cancel()
                assertEquals(ManualBedCalibrationPhase.CANCELLED, fixture.session.state.value.phase)
            } finally { fixture.close() }
        }
    }

    @Test fun observedPowerAndUnknownBansRejectBeginBeforeEffectWrites() = runBlocking {
        withTimeout(15000) {
            for (restrictions in listOf(listOf(0), listOf(31))) {
                val fixture = Fixture()
                try {
                    fixture.peer.simulateHomed(false)
                    fixture.session.connect()
                    fixture.peer.reportFault(FaultNotification.Raised(MachineFault(0, 13, 1), restrictions))
                    fixture.session.state.first { it.faults?.restrictions == restrictions }
                    rejects { fixture.session.begin(3) }
                    assertEquals(0, fixture.count(1, 0x35))
                    assertEquals(0, fixture.count(0xa0, 0))
                    assertEquals(0, fixture.count(0xa0, 3))
                    assertEquals(0, fixture.count(0xa0, 4))
                    assertEquals(ManualBedCalibrationPhase.READY, fixture.session.state.value.phase)
                } finally { fixture.close() }
            }
        }
    }

    @Test fun rapidRestrictionRaiseAndClearDuringPointLatchesUnknownWithoutReplay() = runBlocking {
        withTimeout(15000) {
            val fixture = Fixture()
            try {
                fixture.session.connect()
                fixture.faultDuringPoint = true
                rejects { fixture.session.begin(3) }
                assertEquals(ManualBedCalibrationPhase.UNKNOWN, fixture.session.state.value.phase)
                assertEquals(0, fixture.session.state.value.ordinal)
                assertEquals(1, fixture.peer.manualBedCalibrationState().visitCount)
                assertTrue(fixture.session.state.value.faults!!.restrictions.isEmpty())
                rejects { fixture.session.nextPoint() }
                rejects { fixture.session.save() }
                assertEquals(1, fixture.count(0xa0, 4))
                assertEquals(0, fixture.count(0xa0, 6))
                fixture.session.cancel()
                assertEquals(ManualBedCalibrationPhase.CANCELLED, fixture.session.state.value.phase)
                fixture.peer.reportFault(FaultNotification.Raised(MachineFault(1, 13, 2), listOf(8)))
                fixture.session.state.first { it.faults?.restrictions == listOf(8) }
                assertEquals(ManualBedCalibrationPhase.CANCELLED, fixture.session.state.value.phase)
            } finally { fixture.close() }
        }
    }

    @Test fun cancelDoesNotBypassObservedMotionBan() = runBlocking {
        withTimeout(15000) {
            val fixture = Fixture()
            try {
                fixture.session.connect(); fixture.session.begin(3)
                fixture.peer.reportFault(FaultNotification.Raised(MachineFault(1, 13, 1), listOf(2)))
                fixture.session.state.first { it.faults?.restrictions == listOf(2) }
                rejects { fixture.session.cancel() }
                assertEquals(ManualBedCalibrationPhase.UNKNOWN, fixture.session.state.value.phase)
                assertEquals(0, fixture.count(0xa0, 6))
                assertEquals(0, fixture.count(0x14, 4))
            } finally { fixture.close() }
        }
    }

    @Test fun completeSpiralCapturesAdjustedZAndSavesOnce() = runBlocking {
        withTimeout(40000) {
            for (scenario in listOf(JobScenario.NORMAL, JobScenario.EARLY_COMPLETION)) {
                val fixture = Fixture(scenario)
                try {
                    fixture.peer.simulateHomed(false)
                    fixture.peer.simulateActiveNozzle(1)
                    fixture.session.connect()
                    fixture.session.begin(3)
                    val planned = BedCalibrationGrid(3)
                    for ((index, point) in planned.pointsInOrder.withIndex()) {
                        assertEquals(index + 1, fixture.session.state.value.ordinal)
                        assertEquals(point, fixture.session.state.value.currentPoint)
                        fixture.session.adjustZ(FixedPoint(-20))
                        if (index < planned.totalPoints - 1) fixture.session.nextPoint()
                    }
                    fixture.session.save()
                    assertEquals(ManualBedCalibrationPhase.SAVED, fixture.session.state.value.phase)
                    fixture.peer.reportFault(FaultNotification.Raised(MachineFault(1, 13, 1), listOf(8)))
                    fixture.session.state.first { it.faults?.restrictions == listOf(8) }
                    assertEquals(ManualBedCalibrationPhase.SAVED, fixture.session.state.value.phase)
                    assertEquals(9, fixture.peer.manualBedCalibrationState().visitCount)
                    assertEquals(List(9) { 19.98 }, fixture.peer.manualBedCalibrationState().lastAcceptedSamples)
                    val points = fixture.requests.filter { it.commandSet == 0xa0 && it.commandId == 4 }
                    assertEquals(planned.pointsInOrder, points.map { it.payload.single().toInt() })
                    assertEquals(1, fixture.count(1, 0x35))
                    assertEquals(1, fixture.count(0xa0, 6))
                    assertEquals(0, fixture.count(0x14, 4))
                    fixture.peer.close()
                    fixture.session.state.first { !it.connected }
                    assertEquals(ManualBedCalibrationPhase.SAVED, fixture.session.state.value.phase)
                } finally { fixture.close() }
            }
        }
    }

    @Test fun prematureSaveAndKnownDispatchRejectionDoNotAdvanceThenExplicitRetryWorks() = runBlocking {
        withTimeout(15000) {
            val fixture = Fixture()
            try {
                fixture.session.connect()
                fixture.session.begin(2)
                rejects { fixture.session.save() }
                assertEquals(0, fixture.count(0xa0, 6))
                fixture.peer.simulateMotionBlocked(true)
                rejects { fixture.session.nextPoint() }
                assertEquals(17, fixture.session.state.value.lastResult)
                assertEquals(ManualBedCalibrationPhase.ACTIVE, fixture.session.state.value.phase)
                assertEquals(1, fixture.session.state.value.ordinal)
                assertEquals(1, fixture.peer.manualBedCalibrationState().visitCount)
                fixture.peer.simulateMotionBlocked(false)
                fixture.session.nextPoint()
                assertEquals(2, fixture.session.state.value.ordinal)
                assertEquals(2, fixture.peer.manualBedCalibrationState().visitCount)
                fixture.session.cancel()
                assertEquals(ManualBedCalibrationPhase.CANCELLED, fixture.session.state.value.phase)
                assertNull(fixture.peer.manualBedCalibrationState().lastAcceptedSamples)
                val cooldown = fixture.requests.single { it.commandSet == 0x14 && it.commandId == 4 }
                assertEquals(255, cooldown.payload[1].toInt() and 255)
                assertArrayEquals(byteArrayOf(0, 0), cooldown.payload.copyOfRange(2, 4))
                assertEquals(1, fixture.count(0xa0, 6))
            } finally { fixture.close() }
        }
    }

    @Test fun executionResult17AndChangedPointFrameCannotBeRetriedAsBusyDispatch() = runBlocking {
        withTimeout(15000) {
            for (wrongCoordinates in listOf(false, true)) {
                val fixture = Fixture()
                try {
                    fixture.session.connect()
                    if (wrongCoordinates) fixture.changedPointFrame = true else fixture.completionResult = 17
                    rejects { fixture.session.begin(3) }
                    assertEquals(ManualBedCalibrationPhase.UNKNOWN, fixture.session.state.value.phase)
                    assertEquals(0, fixture.session.state.value.ordinal)
                    assertEquals(1, fixture.peer.manualBedCalibrationState().visitCount)
                    rejects { fixture.session.nextPoint() }
                    rejects { fixture.session.save() }
                    assertEquals(1, fixture.count(0xa0, 4))
                    assertEquals(0, fixture.count(0xa0, 6))
                    fixture.session.cancel()
                    assertEquals(ManualBedCalibrationPhase.CANCELLED, fixture.session.state.value.phase)
                    assertEquals(1, fixture.count(0xa0, 6))
                } finally { fixture.close() }
            }
        }
    }

    @Test fun manualZUsesNativeClampingWithoutClaimingRequestedTargetArrival() = runBlocking {
        withTimeout(15000) {
            val fixture = Fixture()
            try {
                fixture.session.connect(); fixture.session.begin(3)
                repeat(5) { fixture.session.adjustZ(FixedPoint(-5000)) }
                assertEquals(0.0, fixture.session.state.value.coordinates!!.coordinates.single { it.axis == 2 }.value, 0.0)
                assertEquals(ManualBedCalibrationPhase.ACTIVE, fixture.session.state.value.phase)
                assertNull(fixture.session.state.value.error)
                assertEquals(5, fixture.count(1, 0x34))
            } finally { fixture.close() }
        }
    }

    @Test fun losingManualModeBeforeSendingNextPointInvalidatesTheOwnedSequence() = runBlocking {
        withTimeout(8000) {
            val fixture = Fixture()
            try {
                fixture.session.connect(); fixture.session.begin(3)
                fixture.peer.simulateControllerState(0)
                rejects { fixture.session.nextPoint() }
                assertEquals(ManualBedCalibrationPhase.UNKNOWN, fixture.session.state.value.phase)
                assertEquals(1, fixture.session.state.value.ordinal)
                assertEquals(1, fixture.count(0xa0, 4))
                rejects { fixture.session.save() }
            } finally { fixture.close() }
        }
    }

    @Test fun closeWhilePointCompletionMissingDisconnectsWithoutDuplicateOrExit() = runBlocking {
        withTimeout(8000) {
            val fixture = Fixture(JobScenario.MISSING_COMPLETION)
            try {
                fixture.session.connect()
                val pending = launch { fixture.session.begin(3) }
                fixture.firstPointSent.await()
                assertTrue(fixture.session.state.value.busy)
                rejects { fixture.session.nextPoint() }
                rejects { fixture.session.save() }
                fixture.session.close()
                pending.join()
                assertEquals(ManualBedCalibrationPhase.UNKNOWN, fixture.session.state.value.phase)
                assertEquals(0, fixture.session.state.value.ordinal)
                assertFalse(fixture.session.state.value.connected)
                assertFalse(fixture.session.state.value.busy)
                assertEquals(1, fixture.peer.manualBedCalibrationState().visitCount)
                assertEquals(1, fixture.count(0xa0, 4))
                assertEquals(0, fixture.count(0xa0, 6))
                assertEquals(0, fixture.count(0x14, 4))
                assertTrue(fixture.peer.manualBedCalibrationState().active)
                rejects { fixture.session.nextPoint() }
            } finally { fixture.close() }
        }
    }

    @Test fun disallowedSaveObservesNativeCleanupAndCannotContinueOldSession() = runBlocking {
        withTimeout(15000) {
            val fixture = Fixture()
            try {
                fixture.session.connect()
                fixture.session.begin(2)
                repeat(3) { fixture.session.nextPoint() }
                fixture.peer.simulateLevelingAllowed(false)
                rejects { fixture.session.save() }
                assertEquals(ManualBedCalibrationPhase.FAILED, fixture.session.state.value.phase)
                assertFalse(fixture.peer.manualBedCalibrationState().active)
                assertNull(fixture.peer.manualBedCalibrationState().lastAcceptedSamples)
                rejects { fixture.session.adjustZ(FixedPoint(-20)) }
                rejects { fixture.session.nextPoint() }
                rejects { fixture.session.save() }
                assertEquals(1, fixture.count(0xa0, 6))
            } finally { fixture.close() }
        }
    }
}
