package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.MaintenanceSession
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class MaintenanceOffsetsTest {
    private class Fixture(scenario: JobScenario = JobScenario.NORMAL, toolheadId: Int = 13) :
        BaseSessionFixture(scenario = scenario, toolheadId = toolheadId) {
        val written = CompletableDeferred<Unit>()
        val effects = AtomicInteger(0)
        val liveCompletionsAcknowledged = AtomicInteger(0)
        private val transport = intercept(
            log = null,
            onOutgoing = { frame ->
                if (frame.attribute == 0 && (frame.isCommand(0xa0, 0x15) || frame.isCommand(0x10, 7))) {
                    effects.incrementAndGet()
                    written.complete(Unit)
                }
                if (frame.attribute == 1 && frame.isCommand(0xa0, 0x19)) liveCompletionsAcknowledged.incrementAndGet()
                frame
            },
        )
        val session = MaintenanceSession(scope, { transport })
        override suspend fun closeResources() { session.close() }
    }

    @Test fun activeLiveZConfirmsSeparateCompletionAndRestoresCoordinatesWithoutEnvelope() = runBlocking {
        withFixture(Fixture()) { fixture ->
            fixture.session.connect()
            assertNull(fixture.session.state.value.offsets)
            fixture.session.refreshOffsets()
            val baseline = fixture.session.state.value.offsets!!
            val coordinates = fixture.session.state.value.coordinates
            fixture.session.setLiveZOffset(Extruder.LEFT, FixedPoint(251))
            // Float storage followed by native truncation can differ from the requested millunits.
            val expected = FixedPoint(250)
            assertEquals(baseline.copy(liveZ = baseline.liveZ + (Extruder.LEFT to expected)), fixture.session.state.value.offsets)
            assertEquals(coordinates, fixture.session.state.value.coordinates)
            assertEquals(1, fixture.liveCompletionsAcknowledged.get())
            assertEquals(1, fixture.effects.get())
        }
    }

    @Test fun inactiveLiveZAndNumericXyDoNotRequireMotionPermissionAndPreserveOtherValues() = runBlocking {
        withFixture(Fixture()) { fixture ->
            fixture.session.connect()
            fixture.session.refreshOffsets()
            val baseline = fixture.session.state.value.offsets!!
            fixture.peer.reportFault(FaultNotification.Raised(MachineFault(0, 13, 1), listOf(0, 2, 8)))
            fixture.session.state.first { it.faults?.restrictions == listOf(0, 2, 8) }
            fixture.session.setLiveZOffset(Extruder.RIGHT, FixedPoint(-251))
            val live = fixture.session.state.value.offsets!!.liveZ
            assertEquals(baseline.liveZ[Extruder.LEFT], live[Extruder.LEFT])
            assertEquals(FixedPoint(-250), live[Extruder.RIGHT])
            fixture.session.setRightNozzleOffset(MotionAxis.X, FixedPoint(26080))
            val right = fixture.session.state.value.offsets!!.rightNozzle!!
            assertEquals(live, fixture.session.state.value.offsets!!.liveZ)
            assertEquals(baseline.rightNozzle!![MotionAxis.Y], right[MotionAxis.Y])
            assertEquals(baseline.rightNozzle!![MotionAxis.Z], right[MotionAxis.Z])
            assertEquals(FixedPoint(26080), right[MotionAxis.X])
            rejects { fixture.session.setRightNozzleOffset(MotionAxis.Z, FixedPoint(-1500)) }
            assertEquals(2, fixture.effects.get())
            assertNull(fixture.session.state.value.offsets)
        }
    }

    @Test fun activeLiveZMotionBanRejectsBeforeWriteAndSingleHeadExcludesRightNozzle() = runBlocking {
        withFixture(Fixture(toolheadId = 0)) { fixture ->
            fixture.session.connect()
            fixture.session.refreshOffsets()
            assertEquals(setOf(Extruder.LEFT), fixture.session.state.value.offsets!!.liveZ.keys)
            assertNull(fixture.session.state.value.offsets!!.rightNozzle)
            fixture.peer.reportFault(FaultNotification.Raised(MachineFault(0, 0, 1), listOf(8)))
            fixture.session.state.first { it.faults?.restrictions == listOf(8) }
            rejects { fixture.session.setLiveZOffset(Extruder.LEFT, FixedPoint(100)) }
            assertEquals(0, fixture.effects.get())
            assertNull(fixture.session.state.value.offsets)
        }
    }

    @Test fun receiptWithoutLiveZCompletionKeepsOperationPendingAndCancellationInvalidatesSnapshot() = runBlocking {
        withFixture(Fixture(scenario = JobScenario.MISSING_COMPLETION)) { fixture ->
            fixture.session.connect()
            fixture.session.refreshOffsets()
            val write = launch { fixture.session.setLiveZOffset(Extruder.RIGHT, FixedPoint(100)) }
            fixture.written.await()
            assertFalse(write.isCompleted)
            assertTrue(fixture.session.state.value.busy)
            write.cancelAndJoin()
            assertFalse(fixture.session.state.value.connected)
            assertNull(fixture.session.state.value.offsets)
        }
    }
}
