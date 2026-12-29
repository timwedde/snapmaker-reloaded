package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class ManualBedCalibrationSessionTest {
    private class Fixture(scenario: JobScenario = JobScenario.NORMAL) : BaseSessionFixture(scenario = scenario) {
        @Volatile var completionResult: Int? = null
        @Volatile var changedPointFrame = false
        @Volatile var stableOriginMilliunits = 0
        @Volatile var workspaceSelected = false
        private val transport = intercept(
            readBufferSize = 128,
            onOutgoing = { frame ->
                if (frame.attribute == 0 && frame.isCommand(1, 0x31)) workspaceSelected = false
                frame
            },
            onIncoming = { frame ->
                val changed = when {
                    frame.isCommand(0xa0, 0x0b) && completionResult != null -> frame.withResult(checkNotNull(completionResult))
                    frame.isCoordinatesFrame() -> frame.withPayload { data ->
                        data[2] = if (workspaceSelected) 1 else 0
                        // Native logical XY need not match nominal mesh constants.
                        data.putIntLE(6, data.getIntLE(6) + stableOriginMilliunits)
                        data.putIntLE(22, stableOriginMilliunits + if (changedPointFrame &&
                            peer.manualBedCalibrationState().currentPoint != null) 1000 else 0)
                    }
                    else -> frame
                }
                listOf(changed)
            },
        )
        val session = ManualBedCalibrationSession(scope, { transport })
        override suspend fun closeResources() { session.close() }
    }

    @Test fun selectsMachineFrameAndAcceptsStableNonzeroOriginsThroughSave() = runBlocking {
        withFixture(Fixture()) { fixture ->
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
        }
    }

    @Test fun cancelDoesNotBypassObservedMotionBan() = runBlocking {
        withFixture(Fixture()) { fixture ->
            fixture.session.connect(); fixture.session.begin(3)
            fixture.peer.reportFault(FaultNotification.Raised(MachineFault(1, 13, 1), listOf(2)))
            fixture.session.state.first { it.faults?.restrictions == listOf(2) }
            rejects { fixture.session.cancel() }
            assertEquals(ManualBedCalibrationPhase.UNKNOWN, fixture.session.state.value.phase)
            assertEquals(0, fixture.count(0xa0, 6))
            assertEquals(0, fixture.count(0x14, 4))
        }
    }

    @Test fun completeSpiralCapturesAdjustedZAndSavesOnce() = runBlocking {
        for (scenario in listOf(JobScenario.NORMAL, JobScenario.EARLY_COMPLETION)) {
            withFixture(Fixture(scenario), timeoutMs = 20000) { fixture ->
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
                assertEquals(planned.pointsInOrder, fixture.commands(0xa0, 4).map { it.payload.single().toInt() })
                assertEquals(1, fixture.count(1, 0x35))
                assertEquals(1, fixture.count(0xa0, 6))
                assertEquals(0, fixture.count(0x14, 4))
                fixture.peer.close()
                fixture.session.state.first { !it.connected }
                assertEquals(ManualBedCalibrationPhase.SAVED, fixture.session.state.value.phase)
            }
        }
    }

    @Test fun prematureSaveAndKnownDispatchRejectionDoNotAdvanceThenExplicitRetryWorks() = runBlocking {
        withFixture(Fixture()) { fixture ->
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
            val cooldown = fixture.commands(0x14, 4).single()
            assertEquals(255, cooldown.payload[1].toInt() and 255)
            assertArrayEquals(byteArrayOf(0, 0), cooldown.payload.copyOfRange(2, 4))
            assertEquals(1, fixture.count(0xa0, 6))
        }
    }

    @Test fun executionResult17AndChangedPointFrameCannotBeRetriedAsBusyDispatch() = runBlocking {
        for (wrongCoordinates in listOf(false, true)) {
            withFixture(Fixture()) { fixture ->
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
            }
        }
    }

    @Test fun manualZUsesNativeClampingWithoutClaimingRequestedTargetArrival() = runBlocking {
        withFixture(Fixture()) { fixture ->
            fixture.session.connect(); fixture.session.begin(3)
            repeat(5) { fixture.session.adjustZ(FixedPoint(-5000)) }
            assertEquals(0.0, fixture.session.state.value.coordinates!!.coordinates.single { it.axis == 2 }.value, 0.0)
            assertEquals(ManualBedCalibrationPhase.ACTIVE, fixture.session.state.value.phase)
            assertNull(fixture.session.state.value.error)
            assertEquals(5, fixture.count(1, 0x34))
        }
    }

    @Test fun losingManualModeBeforeSendingNextPointInvalidatesTheOwnedSequence() = runBlocking {
        withFixture(Fixture(), timeoutMs = 8000) { fixture ->
            fixture.session.connect(); fixture.session.begin(3)
            fixture.peer.simulateControllerState(0)
            rejects { fixture.session.nextPoint() }
            assertEquals(ManualBedCalibrationPhase.UNKNOWN, fixture.session.state.value.phase)
            assertEquals(1, fixture.session.state.value.ordinal)
            assertEquals(1, fixture.count(0xa0, 4))
            rejects { fixture.session.save() }
        }
    }

    @Test fun disallowedSaveObservesNativeCleanupAndCannotContinueOldSession() = runBlocking {
        withFixture(Fixture()) { fixture ->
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
        }
    }
}
