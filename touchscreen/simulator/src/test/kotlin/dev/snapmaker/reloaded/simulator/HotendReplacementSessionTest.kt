package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.HotendReplacementPhase
import dev.snapmaker.reloaded.control.HotendReplacementSession
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class HotendReplacementSessionTest {
    private class Fixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reportScope = SimulationReportClock(scope).scope
        val peer = SimulatedJobController(subscriptionScope = reportScope)
        val fresh = SimulatedJobController(hotendIds = listOf(1, 4), coldBootAmbientCelsius = 23.5, subscriptionScope = reportScope)
        val requests = CopyOnWriteArrayList<SacpFrame>()
        val freshRequests = CopyOnWriteArrayList<SacpFrame>()
        val restartNotice = CompletableDeferred<Unit>()
        @Volatile var suppressRestartNotice = false
        @Volatile var suppressRestartAck = false
        @Volatile var loseAfterNotice = false
        @Volatile var failEntryAck = false
        @Volatile var savedRecovery = false
        @Volatile var freshRecovery = false
        @Volatile var originOffset = 0.0
        @Volatile var changedCompletionOrigin = false
        @Volatile var mismatchMovementReadback = false
        @Volatile var invalidCoordinateAxes = false
        @Volatile var reportedLength: Double? = null
        @Volatile var invalidDimensions = false
        @Volatile var workFrame = false
        var opens = 0

        private fun transport(controller: SimulatedJobController, log: MutableList<SacpFrame>) = InterceptingTransport(
            peer = controller,
            onOutgoing = { frame ->
                log.add(frame)
                if (frame.attribute == 0 && frame.commandSet == 1 && frame.commandId == 0x31) workFrame = false
                frame
            },
            onIncoming = { frame ->
                val notice = frame.attribute == 0 && frame.commandSet == 1 && frame.commandId == 4
                val restartAck = frame.attribute == 1 && frame.commandSet == 1 && frame.commandId == 3
                if (notice) restartNotice.complete(Unit)
                val out = if (notice && suppressRestartNotice || restartAck && suppressRestartAck) {
                    emptyList()
                } else {
                    val response = if (failEntryAck && frame.attribute == 1 && frame.commandSet == 1 && frame.commandId == 0x3d)
                        frame.copy(payload = byteArrayOf(6))
                    else if (frame.attribute == 1 && frame.commandSet == 0xac && frame.commandId == 7 &&
                        (if (controller === fresh) freshRecovery else savedRecovery)) frame.copy(payload = byteArrayOf(0))
                    else if (frame.attribute == 1 && frame.commandSet == 1 && frame.commandId == 0x22) {
                        val modified = frame.payload.copyOf()
                        reportedLength?.let { length ->
                            for (offset in listOf(3, 8, 13)) payload { i32((length * 1000).toInt()) }.copyInto(modified, offset)
                        }
                        if (invalidDimensions) modified[7] = 0 // Duplicate X replaces Y.
                        frame.copy(payload = modified)
                    }
                    else if (frame.commandSet == 1 && (frame.attribute == 1 && frame.commandId == 0x30 ||
                        frame.attribute == 0 && frame.commandId == 0x33)) {
                        val completion = frame.commandId == 0x33
                        val modified = frame.payload.copyOf()
                        payload { i32(((originOffset + if (completion && changedCompletionOrigin) 1.0 else 0.0) * 1000).toInt()) }.copyInto(modified, 22)
                        if (workFrame) modified[2] = 1
                        if (invalidCoordinateAxes) modified[10] = 0
                        if (completion && mismatchMovementReadback) payload { i32(200000) }.copyInto(modified, 6)
                        frame.copy(payload = modified)
                    }
                    else frame
                    listOf(response)
                }
                if (notice && loseAfterNotice) controller.finishRestart()
                out
            },
        )

        val session = HotendReplacementSession(scope, transportFactory = {
            when (opens++) {
                0 -> transport(peer, requests)
                1 -> transport(fresh, freshRequests)
                else -> error("Unexpected automatic reconnection")
            }
        })

        fun sent(set: Int, id: Int) = requests.filter { it.attribute == 0 && it.commandSet == set && it.commandId == id }
        suspend fun prepareAndHeat(celsius: Int = 200) {
            session.connect(); session.prepare(); session.heat(celsius, celsius)
        }
        suspend fun filamentRemoval(celsius: Int = 200) {
            prepareAndHeat(celsius)
            peer.simulateNozzleTemperature(0, celsius.toDouble())
            peer.simulateNozzleTemperature(1, celsius.toDouble())
            session.confirmHeated()
        }
        suspend fun cooling() { filamentRemoval(); session.confirmFilamentCleared() }
        suspend fun replacement() {
            cooling()
            peer.simulateNozzleTemperature(0, 45.0)
            peer.simulateNozzleTemperature(1, 45.0)
            session.enterReplacement()
        }
        suspend fun close() {
            session.close(); peer.close(); fresh.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    @Test fun positioningSelectsMachineFrameAndAcceptsNativeClampWithStableNonzeroOrigins() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.originOffset = 0.75
                f.reportedLength = 1000.0 // Explicit dimensions exceed the simulator's native soft limits.
                f.workFrame = true
                f.session.connect()
                f.session.prepare()
                assertEquals(HotendReplacementPhase.SET_TEMPERATURES, f.session.state.value.phase)
                assertEquals(1, f.sent(1, 0x31).size)
                assertEquals(2, f.sent(1, 0x34).size)
                assertEquals(listOf(407.0, 407.0, 420.0), f.session.state.value.coordinates!!.coordinates.map { it.value })
                assertEquals(0.75, f.session.state.value.coordinates!!.originOffsets.single { it.axis == 0 }.value, 0.0)
                assertEquals(listOf(1000.0, 1000.0, 1000.0), f.session.state.value.dimensions!!.lengths.map { it.value })
            } finally { f.close() }
        }
    }

    @Test fun positioningRejectsChangedOriginsAndUnconfirmedNativeCompletion() = runBlocking {
        withTimeout(20000) {
            for (failure in 0..1) {
                val f = Fixture()
                try {
                    f.changedCompletionOrigin = failure == 0
                    f.mismatchMovementReadback = failure == 1
                    f.session.connect()
                    rejects { f.session.prepare() }
                    assertEquals(HotendReplacementPhase.UNKNOWN, f.session.state.value.phase)
                    assertEquals(1, f.sent(1, 0x34).size)
                    assertTrue(f.sent(0x10, 2).isEmpty())
                    rejects { f.session.prepare() }
                    assertEquals(1, f.sent(1, 0x34).size)
                } finally { f.close() }
            }
        }
    }

    @Test fun savedRecoveryAndMalformedGeometryBlockPreparationBeforeMotion() = runBlocking {
        withTimeout(20000) {
            for (failure in 0..2) {
                val f = Fixture()
                try {
                    f.session.connect()
                    f.savedRecovery = failure == 0
                    f.invalidDimensions = failure == 1
                    f.invalidCoordinateAxes = failure == 2
                    rejects { f.session.prepare() }
                    assertEquals(HotendReplacementPhase.READY, f.session.state.value.phase)
                    assertTrue(f.sent(1, 0x35).isEmpty())
                    assertTrue(f.sent(1, 0x34).isEmpty())
                    assertTrue(f.sent(0x10, 2).isEmpty())
                } finally { f.close() }
            }
            val f = Fixture()
            try {
                f.savedRecovery = true
                rejects { f.session.connect() }
                assertFalse(f.session.state.value.connected)
                assertTrue(f.sent(1, 0x34).isEmpty())
                assertTrue(f.sent(1, 0x3d).isEmpty())
            } finally { f.close() }
        }
    }

    @Test fun freshRecoveryAfterExplicitRestartPreventsClaimingReplacementComplete() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.replacement()
                f.session.confirmReplacementAndRestart()
                f.freshRecovery = true
                rejects { f.session.reconnectAndVerify() }
                assertEquals(HotendReplacementPhase.RECONNECT_REQUIRED, f.session.state.value.phase)
                assertFalse(f.session.state.value.connected)
                assertNull(f.session.state.value.fdm)
                assertEquals(2, f.opens)
                assertEquals(1, f.sent(1, 3).size)
                assertFalse(f.freshRequests.any { it.attribute == 0 && it.commandSet == 1 && it.commandId in setOf(3, 0x34, 0x3d) })
            } finally { f.close() }
        }
    }

    @Test fun fullWorkflowUsesOrderedSourceCommandsAndFreshNozzleRediscovery() = runBlocking {
        withTimeout(20000) {
            val f = Fixture()
            try {
                f.peer.simulateHomed(false)
                f.prepareAndHeat()
                assertEquals(HotendReplacementPhase.HEATING, f.session.state.value.phase)
                assertFalse(f.session.state.value.busy)
                assertFalse(f.session.state.value.heatingReady)
                assertEquals(1, f.sent(1, 0x35).size)
                val moves = f.sent(1, 0x34).map { frame -> readPayload(frame.payload) { reader ->
                    val positions = List(reader.u8()) { reader.u8() to reader.u32().toInt() }
                    Triple(positions, reader.u16(), reader.u8())
                } }
                assertEquals(listOf(Triple(listOf(0 to 203500, 1 to 203500), 6000, 0),
                    Triple(listOf(2 to 210000), 2400, 0)), moves)
                rejects { f.session.confirmHeated() }
                assertEquals(HotendReplacementPhase.HEATING, f.session.state.value.phase)
                f.peer.simulateNozzleTemperature(0, 195.0)
                f.peer.simulateNozzleTemperature(1, 205.0)
                f.session.confirmHeated()
                f.session.unload(Extruder.RIGHT)
                assertArrayEquals(payload {
                    u8(7); u8(0); i32(50000); i32(200000); i32(100000); i32(150000)
                }, f.sent(0x10, 9).single().payload)
                assertEquals(1, f.sent(0x10, 5).size)
                f.session.confirmFilamentCleared()
                assertEquals(HotendReplacementPhase.COOLING, f.session.state.value.phase)
                assertFalse(f.session.state.value.busy)
                assertFalse(f.session.state.value.coolingReady)
                assertTrue(f.session.state.value.fdm!!.extruders.all { it.targetTemperature == 0.0 })
                assertTrue(f.sent(1, 0x3d).isEmpty())
                f.peer.simulateNozzleTemperature(0, 45.0)
                f.peer.simulateNozzleTemperature(1, 44.0)
                f.session.enterReplacement()
                assertEquals(HotendReplacementPhase.REPLACE_HOTEND, f.session.state.value.phase)
                assertArrayEquals(byteArrayOf(1), f.sent(1, 0x3d).single().payload)
                assertEquals(0x17, f.peer.replacementState().removedPowerDomains)
                rejects { f.session.enterReplacement() }
                rejects { f.session.cancel() }
                f.session.refresh()
                assertEquals(1, f.sent(1, 0x3d).size)
                f.session.confirmReplacementAndRestart()
                assertEquals(HotendReplacementPhase.RECONNECT_REQUIRED, f.session.state.value.phase)
                assertNull(f.session.state.value.fdm)
                assertEquals(1, f.opens)
                rejects { f.session.confirmReplacementAndRestart() }
                assertEquals(1, f.sent(1, 3).size)
                f.session.reconnectAndVerify()
                assertEquals(HotendReplacementPhase.COMPLETE, f.session.state.value.phase)
                assertEquals(2, f.opens)
                assertEquals(listOf(1, 1), f.session.state.value.fdm!!.extruders.map { it.nozzleType })
                assertEquals(listOf(0.6, 0.2), f.session.state.value.fdm!!.extruders.map { it.nozzleDiameter })
                assertTrue(f.session.state.value.fdm!!.extruders.all { it.currentTemperature == 23.5 && it.targetTemperature == 0.0 })
                for ((set, id) in listOf(1 to 0x21, 1 to 0x20, 0x10 to 1))
                    assertTrue(f.freshRequests.any { it.attribute == 0 && it.commandSet == set && it.commandId == id })
                assertFalse(f.freshRequests.any { it.commandSet == 1 && it.commandId in listOf(3, 0x3d) })
            } finally { f.close() }
        }
    }

    @Test fun stock160DegreeReadinessNeverAuthorizesAssistedUnloadBelow170() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.prepareAndHeat(160)
                f.peer.simulateNozzleTemperature(0, 155.0); f.peer.simulateNozzleTemperature(1, 155.0)
                f.session.confirmHeated()
                rejects { f.session.unload(Extruder.LEFT) }
                assertTrue(f.sent(0x10, 9).isEmpty())
                assertEquals(HotendReplacementPhase.FILAMENT_REMOVAL, f.session.state.value.phase)
                f.peer.simulateNozzleTemperature(0, 170.0)
                f.session.unload(Extruder.LEFT)
                assertEquals(1, f.sent(0x10, 9).size)
            } finally { f.close() }
        }
    }

    @Test fun coolingRequiresBothCurrentsAtMost45AndRetainsOneEntryUnderConcurrentConfirmation() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.cooling()
                f.peer.simulateNozzleTemperature(0, 45.0); f.peer.simulateNozzleTemperature(1, 45.1)
                rejects { f.session.enterReplacement() }
                assertTrue(f.sent(1, 0x3d).isEmpty())
                f.peer.simulateNozzleTemperature(1, 45.0)
                val first = async { f.session.enterReplacement() }
                f.session.state.first { it.busy }
                rejects { f.session.enterReplacement() }
                first.await()
                assertEquals(1, f.sent(1, 0x3d).size)
                assertEquals(HotendReplacementPhase.REPLACE_HOTEND, f.session.state.value.phase)
            } finally { f.close() }
        }
    }

    @Test fun coolingFaultRaiseThenClearRemainsLatchedAndCannotCutPower() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.cooling()
                val fault = MachineFault(0, 13, 1)
                f.peer.reportFault(FaultNotification.Raised(fault, listOf(1)))
                f.peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
                f.session.state.first { it.phase == HotendReplacementPhase.UNKNOWN && it.faults?.restrictions?.isEmpty() == true }
                f.peer.simulateNozzleTemperature(0, 25.0); f.peer.simulateNozzleTemperature(1, 25.0)
                rejects { f.session.enterReplacement() }
                assertTrue(f.sent(1, 0x3d).isEmpty())
            } finally { f.close() }
        }
    }

    @Test fun uncertainPowerAckCanBeObservedButNeverReplayedOrExitedByFalseByte() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.cooling()
                f.peer.simulateNozzleTemperature(0, 25.0); f.peer.simulateNozzleTemperature(1, 25.0)
                f.failEntryAck = true
                rejects { f.session.enterReplacement() }
                assertEquals(HotendReplacementPhase.UNKNOWN, f.session.state.value.phase)
                f.failEntryAck = false
                f.session.state.first { it.phase == HotendReplacementPhase.REPLACE_HOTEND && !it.busy }
                rejects { f.session.enterReplacement() }; rejects { f.session.cancel() }
                assertEquals(1, f.sent(1, 0x3d).size)
                assertTrue(f.sent(1, 0x3d).all { it.payload.contentEquals(byteArrayOf(1)) })
            } finally { f.close() }
        }
    }

    @Test fun restartLossWithoutAnnouncementOrAckStillRequiresExplicitFreshQueries() = runBlocking {
        withTimeout(20000) {
            for (missingAck in listOf(false, true)) {
                val f = Fixture()
                try {
                    f.replacement()
                    f.suppressRestartNotice = true; f.suppressRestartAck = missingAck; f.loseAfterNotice = true
                    rejects { f.session.confirmReplacementAndRestart() }
                    assertEquals(HotendReplacementPhase.RECONNECT_REQUIRED, f.session.state.value.phase)
                    assertFalse(f.session.state.value.connected); assertNull(f.session.state.value.fdm)
                    assertEquals(1, f.opens); assertEquals(1, f.sent(1, 3).size)
                    rejects { f.session.confirmReplacementAndRestart() }
                    f.session.reconnectAndVerify()
                    assertEquals(HotendReplacementPhase.COMPLETE, f.session.state.value.phase)
                    assertEquals(1, f.sent(1, 3).size)
                } finally { f.close() }
            }
        }
    }

    @Test fun missingRestartNoticeRetainsOwnershipUntilCancellationWithoutAutomaticReplay() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.replacement(); f.suppressRestartNotice = true
                val pending = launch { f.session.confirmReplacementAndRestart() }
                f.restartNotice.await()
                assertTrue(f.session.state.value.busy); assertFalse(pending.isCompleted)
                rejects { f.session.confirmReplacementAndRestart() }
                pending.cancelAndJoin()
                assertEquals(HotendReplacementPhase.RECONNECT_REQUIRED, f.session.state.value.phase)
                assertEquals(1, f.sent(1, 3).size); assertEquals(1, f.opens)
                f.session.reconnectAndVerify()
                assertEquals(HotendReplacementPhase.COMPLETE, f.session.state.value.phase)
            } finally { f.close() }
        }
    }

    @Test fun rejectedHomingPreflightPreservesReadyWithoutSendingMotion() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.peer.simulateHomed(false)
                f.session.connect()
                val fault = MachineFault(1, 13, 13)
                f.peer.reportFault(FaultNotification.Raised(fault, listOf(14)))
                f.session.state.first { it.faults?.restrictions == listOf(14) }
                rejects { f.session.prepare() }
                assertEquals(HotendReplacementPhase.READY, f.session.state.value.phase)
                assertTrue(f.sent(1, 0x35).isEmpty())
                assertTrue(f.sent(1, 0x34).isEmpty())
                f.peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
                f.session.state.first { it.faults?.restrictions == emptyList<Int>() }
                f.session.prepare()
                assertEquals(HotendReplacementPhase.SET_TEMPERATURES, f.session.state.value.phase)
            } finally { f.close() }
        }
    }

    @Test fun closeIsDisconnectOnlyWhileHeatingAndAfterPowerRemoval() = runBlocking {
        withTimeout(20000) {
            for (powerRemoved in listOf(false, true)) {
                val f = Fixture()
                try {
                    if (powerRemoved) f.replacement() else f.prepareAndHeat()
                    val before = f.requests.toList()
                    f.session.close()
                    val closing = f.requests.drop(before.size)
                    assertTrue(closing.isNotEmpty())
                    assertTrue(closing.all { it.commandSet == 1 && it.commandId == 7 && it.payload.contentEquals(byteArrayOf(2)) }) // Screen report cleanup only.
                    assertFalse(f.session.state.value.connected)
                    assertNull(f.session.state.value.fdm)
                    assertTrue(f.sent(1, 3).isEmpty())
                    assertEquals(if (powerRemoved) 1 else 0, f.sent(1, 0x3d).size)
                    assertEquals(if (powerRemoved) 0x17 else 0, f.peer.replacementState().removedPowerDomains)
                } finally { f.close() }
            }
        }
    }
}
