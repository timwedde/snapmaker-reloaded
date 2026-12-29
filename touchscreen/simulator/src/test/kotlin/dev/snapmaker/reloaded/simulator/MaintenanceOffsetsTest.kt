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

class MaintenanceOffsetsTest {
    private class Fixture(scenario: JobScenario = JobScenario.NORMAL,
        toolheadId: Int = 13) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reportScope = SimulationReportClock(scope).scope
        val peer = SimulatedJobController(scenario, toolheadId = toolheadId, subscriptionScope = reportScope)
        val written = CompletableDeferred<Unit>()
        var effects = 0
        var liveCompletionsAcknowledged = 0
        private val transport = InterceptingTransport(
            peer = peer,
            onOutgoing = { frame ->
                if (frame.attribute == 0 && ((frame.commandSet == 0xa0 && frame.commandId == 0x15) ||
                    (frame.commandSet == 0x10 && frame.commandId == 7))) {
                    effects++
                    written.complete(Unit)
                }
                if (frame.attribute == 1 && frame.commandSet == 0xa0 && frame.commandId == 0x19)
                    liveCompletionsAcknowledged++
                frame
            },
        )
        val session = MaintenanceSession(scope, { transport })
        suspend fun close() {
            session.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    @Test fun activeLiveZConfirmsSeparateCompletionAndRestoresCoordinatesWithoutEnvelope() = runBlocking {
        withTimeout(15000) {
            val fixture = Fixture()
            try {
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
                assertEquals(1, fixture.liveCompletionsAcknowledged)
                assertEquals(1, fixture.effects)
            } finally { fixture.close() }

        }
    }

    @Test fun inactiveLiveZAndNumericXyDoNotRequireMotionPermissionAndPreserveOtherValues() = runBlocking {
        withTimeout(15000) {
            val fixture = Fixture()
            try {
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
                assertEquals(2, fixture.effects)
                assertNull(fixture.session.state.value.offsets)
            } finally { fixture.close() }
        }
    }

    @Test fun activeLiveZMotionBanRejectsBeforeWriteAndSingleHeadExcludesRightNozzle() = runBlocking {
        withTimeout(15000) {
            val fixture = Fixture(toolheadId = 0)
            try {
                fixture.session.connect()
                fixture.session.refreshOffsets()
                assertEquals(setOf(Extruder.LEFT), fixture.session.state.value.offsets!!.liveZ.keys)
                assertNull(fixture.session.state.value.offsets!!.rightNozzle)
                fixture.peer.reportFault(FaultNotification.Raised(MachineFault(0, 0, 1), listOf(8)))
                fixture.session.state.first { it.faults?.restrictions == listOf(8) }
                rejects { fixture.session.setLiveZOffset(Extruder.LEFT, FixedPoint(100)) }
                assertEquals(0, fixture.effects)
                assertNull(fixture.session.state.value.offsets)
            } finally { fixture.close() }
        }
    }

    @Test fun receiptWithoutLiveZCompletionKeepsOperationPendingAndCancellationInvalidatesSnapshot() = runBlocking {
        withTimeout(15000) {
            val fixture = Fixture(scenario = JobScenario.MISSING_COMPLETION)
            try {
                fixture.session.connect()
                fixture.session.refreshOffsets()
                val write = launch { fixture.session.setLiveZOffset(Extruder.RIGHT, FixedPoint(100)) }
                fixture.written.await()
                assertFalse(write.isCompleted)
                assertTrue(fixture.session.state.value.busy)
                write.cancelAndJoin()
                assertFalse(fixture.session.state.value.connected)
                assertNull(fixture.session.state.value.offsets)
            } finally { fixture.close() }
        }
    }
}
