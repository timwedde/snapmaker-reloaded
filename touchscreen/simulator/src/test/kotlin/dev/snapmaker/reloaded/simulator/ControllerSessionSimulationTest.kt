package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.control.LaserCameraAddress
import dev.snapmaker.reloaded.controller.AutoBedProbeProgress
import dev.snapmaker.reloaded.controller.AxisPosition
import dev.snapmaker.reloaded.controller.CalibrationCommands
import dev.snapmaker.reloaded.controller.CalibrationMode
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.FdmCommands
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.controller.MotionCommands
import dev.snapmaker.reloaded.controller.SystemCommands
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.machine.EmergencyObservation
import dev.snapmaker.reloaded.machine.EmergencyObserver
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.ControllerStateReports
import dev.snapmaker.reloaded.protocol.FaultNotification
import dev.snapmaker.reloaded.protocol.MachineFault
import dev.snapmaker.reloaded.protocol.MachineInformationCommands
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.protocol.SacpCodec
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

class ControllerSessionSimulationTest {
    private suspend fun withSession(
        extraContext: CoroutineContext = EmptyCoroutineContext,
        create: (CoroutineScope) -> ControllerSession,
        teardown: suspend (ControllerSession) -> Unit = { it.close() },
        block: suspend (ControllerSession) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + extraContext)
        val session = create(scope)
        try { block(session) } finally { teardown(session); scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun physicalConnectionClearsScreenTimersAtOpenAndCloseWithoutIndividualRemoval() = runBlocking {
        val peer = SimulatedJobController()
        val frames = CopyOnWriteArrayList<SacpFrame>()
        val transport = InterceptingTransport(peer, onOutgoing = { frames.add(it); it })
        withSession(create = { ControllerSession(it, { transport }) }) { session ->
            session.connect()
            session.subscribeFdmTelemetry()
            session.subscribeBedTelemetry()
            session.close()
            val requests = frames.filter { it.attribute == 0 }
            for (request in listOf(requests.first(), requests.last())) {
                assertEquals(1 to 7, request.commandSet to request.commandId)
                assertArrayEquals(byteArrayOf(2), request.payload)
            }
            assertFalse(requests.any { it.isCommand(1, 1) })
        }
    }

    @Test fun emergencyCallbackSurvivesRapidReleaseAndUnrelatedFaultsDoNotReplayTheEpisode() = runBlocking {
        val events = CopyOnWriteArrayList<EmergencyObservation>()
        val peer = SimulatedJobController()
        withSession(EmergencyObserver { events.add(it) }, create = { ControllerSession(it, { peer }) }) { session ->
            session.connect()
            val emergency = MachineFault(0, 517, 1)
            peer.pulseFault(emergency, listOf(0))
            peer.reportFault(FaultNotification.Raised(MachineFault(0, 515, 1), listOf(3)))
            session.query(ReadOnlyCommands.coordinates())
            assertEquals(listOf(EmergencyObservation(true), EmergencyObservation(false)), events)
            assertEquals(EmergencyObservation(false), session.faults.value!!.emergency)
            session.close()
            assertEquals(2, events.size)
        }
    }

    @Test fun modeInterruptionStaysLatchedAfterRapidRecoveryAndRejectedOldReportsCannotInterrupt() = runBlocking {
        withTimeout(10000) {
            val peer = SimulatedJobController()
            // Rewrite only the report clock to exercise fresh, duplicate and stale observations.
            val reportClock = listOf(100, 101, 102, 102, 101, 103).iterator()
            val transport = InterceptingTransport(peer, readBufferSize = 1024, onIncoming = { frame ->
                listOf(if (ControllerStateReports.matches(frame)) frame.copy(sequence = reportClock.next()) else frame)
            })
            val interrupted = AtomicBoolean(false)
            lateinit var ref: ControllerSession
            fun report(mode: Int) { peer.simulateControllerState(mode); peer.reportControllerState() }
            withSession(create = { scope ->
                ControllerSession(scope, { transport }, onControllerState = { report ->
                    check(Thread.holdsLock(ref))
                    if (report.rawState != 31) interrupted.set(true)
                }).also { ref = it }
            }) { session ->
                session.connect()
                report(31); report(3); report(31)
                session.query(ReadOnlyCommands.coordinates()) // Reader barrier follows both transitions.
                assertEquals(31, session.controllerReports.value!!.records.single().rawState)
                assertTrue(interrupted.get()) // A current normal snapshot must not clear the interruption.
                interrupted.set(false)
                report(3); report(3); report(31)
                session.query(ReadOnlyCommands.coordinates())
                assertEquals(31, session.controllerReports.value!!.records.single().rawState)
                assertFalse(interrupted.get()) // Duplicate/stale unexpected states never reach the owner.
            }
        }
    }

    @Test fun automaticProbeReportsWithRepeatedRequestSequenceReachCoverageWithoutHostAcks() = runBlocking {
        withTimeout(10000) {
            val peer = SimulatedJobController()
            val progress = AutoBedProbeProgress(3)
            val reports = CopyOnWriteArrayList<SacpFrame>()
            val save = CalibrationCommands.exit(true)
            withSession(create = { scope ->
                ControllerSession(scope, { peer }, onFrame = { frame ->
                    if (frame.isCommand(0xa0, 0xa1)) {
                        progress.observe(CalibrationCommands.decodeBedProbeProgress(frame.payload))
                        reports.add(frame)
                    }
                }).also { it.registerCompletion(checkNotNull(save.completion)) }
            }) { session ->
                session.connect()
                val enter = CalibrationCommands.enter(CalibrationMode.AUTO_BED)
                assertEquals(0, enter.decodeImmediateResult(session.request(enter.commandSet, enter.commandId, enter.payload)))
                val start = CalibrationCommands.startBed(3)
                assertEquals(0, start.decodeImmediateResult(session.request(start.commandSet, start.commandId, start.payload)))
                repeat(9) { assertTrue(peer.advanceAutoBedProbe()) }
                // Query reply follows the queued progress frames, making this a reader barrier.
                session.query(ReadOnlyCommands.coordinates())
                assertEquals(listOf(1, 2, 3, 6, 9, 8, 7, 4, 5), reports.map { it.payload[1].toInt() })
                assertEquals(1, reports.map { it.sequence }.distinct().size)
                assertTrue(reports.all { it.attribute == 1 })
                assertTrue(progress.allPointsReported)
                assertEquals(0, session.completedCommand(save, {}).result)
                assertNull(peer.state.value.error) // A host ACK for a progress frame is rejected by this peer.
            }
        }
    }

    @Test fun faultsRemainObservedDuringPendingCompletionAndBecomeUnknownOnLoss() = runBlocking {
        val peer = SimulatedJobController(JobScenario.MISSING_COMPLETION)
        val observations = CopyOnWriteArrayList<FaultObservation>()
        val command = FdmCommands.selectExtruder(7, Extruder.RIGHT)
        withSession(create = { scope ->
            ControllerSession(scope, { peer }, onFaults = { observations.add(it) })
                .also { it.registerCompletion(checkNotNull(command.completion)) }
        }) { session ->
            assertNull(session.faults.value)
            session.connect()
            assertNull(session.faults.value)
            val accepted = CompletableDeferred<Int>()
            val pending = async { session.completedCommand(command, {}, onImmediate = { accepted.complete(it) }) }
            assertEquals(0, withTimeout(4000) { accepted.await() })
            assertEquals(1, session.query(ReadOnlyCommands.fdmStatus(7)).extruders.single { it.activeStatus == 1 }.index)
            val fault = MachineFault(0, 515, 1)
            peer.reportFault(FaultNotification.Raised(fault, listOf(3)))
            val observed = withTimeout(4000) { session.faults.first { it != null } }!!
            assertEquals(listOf(fault), observed.faults)
            assertEquals(listOf(3), observed.restrictions)
            assertFalse(pending.isCompleted)
            assertNull(peer.state.value.error)
            peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
            withTimeout(4000) { session.faults.first { it?.faults?.isEmpty() == true } }
            session.query(ReadOnlyCommands.fdmStatus(7))
            assertEquals(listOf(listOf(3), emptyList<Int>()), observations.map { it.restrictions })
            assertFalse(pending.isCompleted)
            pending.cancelAndJoin()
            assertFalse(session.connected)
            assertNull(session.faults.value)
            assertEquals(-1, peer.read(ByteArray(1)))
        }
    }

    @Test fun selectionUsesSharedCompletionsWithoutSelectingAJobArtifact() = runBlocking {
        for (scenario in listOf(JobScenario.NORMAL, JobScenario.EARLY_COMPLETION)) {
            val peer = SimulatedJobController(scenario)
            val command = FdmCommands.selectExtruder(7, Extruder.RIGHT)
            withSession(create = { ControllerSession(it, { peer }).also { s -> s.registerCompletion(checkNotNull(command.completion)) } }) { session ->
                session.connect()
                peer.simulateHomed(false)
                assertEquals(10, withTimeout(4000) { session.completedCommand(command, {}) }.result)
                assertEquals(0, session.query(ReadOnlyCommands.fdmStatus(7)).extruders.single { it.activeStatus == 1 }.index)
                peer.simulateHomed(true)
                assertEquals(0, withTimeout(4000) { session.completedCommand(command, {}) }.result)
                assertEquals(1, session.query(ReadOnlyCommands.fdmStatus(7)).extruders.single { it.activeStatus == 1 }.index)
            }
        }
    }

    @Test fun coordinateCompletionsRetainTypedReadbackIncludingSyntheticClamping() = runBlocking {
        for (scenario in listOf(JobScenario.NORMAL, JobScenario.EARLY_COMPLETION)) {
            val peer = SimulatedJobController(scenario)
            val command = MotionCommands.move(listOf(
                AxisPosition(MotionAxis.X, FixedPoint.wholeUnits(500)),
                AxisPosition(MotionAxis.Y, FixedPoint.wholeUnits(-10)),
                AxisPosition(MotionAxis.Z, FixedPoint.wholeUnits(500))), 1800)
            withSession(create = { ControllerSession(it, { peer }).also { s -> s.registerCompletion(checkNotNull(command.completion)) } }) { session ->
                session.connect()
                val result = withTimeout(4000) { session.completedCommand(command, {}) }
                assertEquals(0, result.result)
                val coordinates = checkNotNull(result.value)
                assertEquals(listOf(407.0, 0.0, 420.0), coordinates.coordinates.map { it.value })
                assertTrue(coordinates.homed)
                assertEquals(0, coordinates.coordinateSystem)
                assertEquals(listOf(0.0, 0.0, 0.0), coordinates.originOffsets.map { it.value })
                assertEquals(coordinates, session.query(ReadOnlyCommands.coordinates()))
            }
        }
    }

    @Test fun rejectedMoveReturnsNoCoordinateValueAndDoesNotChangePosition() = runBlocking {
        val peer = SimulatedJobController()
        val command = MotionCommands.move(listOf(AxisPosition(MotionAxis.Z, FixedPoint(0))), 1800)
        withSession(create = { ControllerSession(it, { peer }).also { s -> s.registerCompletion(checkNotNull(command.completion)) } }) { session ->
            session.connect()
            val before = session.query(ReadOnlyCommands.coordinates())
            peer.simulateMovingAllowed(false)
            val banned = withTimeout(4000) { session.completedCommand(command, {}) }
            assertEquals(14, banned.result); assertNull(banned.value)
            peer.simulateMovingAllowed(true)
            peer.simulateZDownBlocked(true)
            val downward = withTimeout(4000) { session.completedCommand(command, {}) }
            assertEquals(200, downward.result); assertNull(downward.value)
            peer.simulateMotionBlocked(true)
            val busy = withTimeout(4000) { session.completedCommand(command, {}) }
            assertEquals(17, busy.result); assertNull(busy.value)
            assertEquals(before, session.query(ReadOnlyCommands.coordinates()))
        }
    }

    @Test fun cameraHeadReportsAddressAfterStatusAndAcceptsReceipt() = runBlocking {
        withSession(create = { ControllerSession(it, { SimulatedJobController(toolheadId = 14) }) }) { session ->
            session.connect()
            session.query(MachineInformationCommands.laserStatus(7))
            val camera = withTimeout(3000) { session.laserCameraReports.first { it != null } }
            assertEquals(LaserCameraAddress(7, "02:00:00:00:00:0E"), camera!!.records.single())
            assertEquals(7, session.query(MachineInformationCommands.laserStatus(7)).key)
        }
    }

    @Test fun cameraRequestsAreAcknowledgedButRetriesCannotRestoreAnInvalidatedAddress() = runBlocking {
        val inbound = LinkedBlockingQueue<ByteArray>()
        val replies = LinkedBlockingQueue<SacpFrame>()
        val peer = object : ByteTransport {
            override fun read(buffer: ByteArray): Int {
                val packet = inbound.take()
                packet.copyInto(buffer)
                return packet.size
            }
            override fun write(bytes: ByteArray) {
                val frame = SacpStreamDecoder().feed(bytes).single()
                if (frame.attribute == 1) replies.add(frame)
                else inbound.add(SacpCodec.encode(frame.copy(receiverId = 2, senderId = 1, attribute = 1, payload = byteArrayOf(0))))
            }
            override fun close() { inbound.offer(byteArrayOf()) }
        }
        fun report(sequence: Int, status: Int) {
            val payload = byteArrayOf(7, status.toByte(), 6, 1, 2, 3, 10, -1, -128)
            inbound.add(SacpCodec.encode(SacpFrame(2, 1, 0, sequence, 18, 6, payload)))
        }
        lateinit var ref: ControllerSession
        withSession(create = { ControllerSession(it, { peer }).also { s -> ref = s } }) { session ->
            session.connect()
            report(65535, 0)
            val camera = withTimeout(3000) { session.laserCameraReports.first { it != null } }
            assertEquals(LaserCameraAddress(7, "01:02:03:0A:FF:80"), camera!!.records.single())
            report(0, 1)
            report(65535, 0)
            report(0, 1)
            session.request(1, 7, byteArrayOf(2)) // drain the stream
            assertEquals(listOf(65535, 0, 65535, 0), replies.map { it.sequence })
            assertTrue(replies.all { it.receiverId == 1 && it.senderId == 2 && it.isCommand(18, 6) &&
                it.payload.contentEquals(byteArrayOf(0)) })
            assertEquals(LaserCameraAddress(7, null), session.laserCameraReports.value!!.records.single())
        }
        assertNull(ref.laserCameraReports.value)
    }

    @Test fun remoteNativeRequestsAdvanceSharedHistoryBeforeDeliveryAndEchoedAcksDoNot() = runBlocking {
        withTimeout(5000) {
            val incoming = LinkedBlockingQueue<ByteArray>()
            val writes = CopyOnWriteArrayList<SacpFrame>()
            val retired = CopyOnWriteArrayList<Pair<Int, Int>>()
            val delivered = CopyOnWriteArrayList<Pair<Int, Pair<Int, Int>?>>()
            val localEnd = CompletableDeferred<Unit>()
            val transport = object : ByteTransport {
                override fun read(buffer: ByteArray): Int {
                    val packet = incoming.take()
                    if (packet.isEmpty()) return -1
                    packet.copyInto(buffer)
                    return packet.size
                }
                override fun write(bytes: ByteArray) {
                    val frames = SacpStreamDecoder().feed(bytes)
                    writes.addAll(frames)
                    frames.filter { it.attribute == 0 }.forEach {
                        val response = when (it.commandSet to it.commandId) {
                            1 to 7 -> byteArrayOf(0)
                            4 to 2 -> byteArrayOf(0, 0xf1.toByte(), 0, 0)
                            else -> error("Unexpected startup request")
                        }
                        incoming.offer(SacpCodec.encode(it.copy(receiverId = 2, senderId = 1, attribute = 1, payload = response)))
                    }
                    if (frames.any { it.attribute == 1 && it.isCommand(0x10, 0x0c) && it.sequence == 1 })
                        localEnd.complete(Unit)
                }
                override fun close() { incoming.offer(byteArrayOf()) }
            }
            // Raw fixture does not implement peer0 cleanup requests; terminate its transport explicitly.
            withSession(
                create = { ControllerSession(it, { transport }, retireSequences = { previous, current -> retired.add(previous to current) }) },
                teardown = { it.abort() },
            ) { session ->
                session.connect()
                session.attachRemote({ delivered.add(it.sequence to retired.lastOrNull()) }, {})
                fun inject(frame: SacpFrame) { incoming.offer(SacpCodec.encode(frame)) }
                inject(SacpFrame(2, 1, 0, 65534, 0x10, 0x0c, byteArrayOf(0)))
                inject(SacpFrame(0, 1, 0, 65535, 0xac, 0x15, byteArrayOf(0)))
                inject(SacpFrame(0, 1, 1, 123, 0xac, 4, byteArrayOf(0)))
                inject(SacpFrame(0, 1, 0, 0, 0xac, 0x16, byteArrayOf(0)))
                inject(SacpFrame(2, 1, 0, 1, 0x10, 0x0c, byteArrayOf(0)))
                localEnd.await()
                assertEquals(listOf(65534 to 65535, 65535 to 0, 0 to 1), retired.toList())
                assertEquals(listOf(65535 to (65534 to 65535), 123 to (65534 to 65535), 0 to (65535 to 0)), delivered.toList())
                assertFalse(writes.any { it.commandSet == 0xac }) // Luban owns these completion ACKs.
            }
        }
    }

    @Test fun runtimeAcknowledgesAnnouncementAndItsDuplicateWithoutTreatingItAsRediscovery() = runBlocking {
        val peer = SimulatedJobController()
        val receipts = CopyOnWriteArrayList<SacpFrame>()
        val duplicateAcknowledged = CompletableDeferred<Unit>()
        val lost = CompletableDeferred<Unit>()
        val transport = InterceptingTransport(peer, afterOutgoing = { frames ->
            frames.filter { it.attribute == 1 && it.isCommand(1, 4) }.forEach(receipts::add)
            if (receipts.size == 2) duplicateAcknowledged.complete(Unit)
        })
        val command = SystemCommands.restart()
        withSession(create = { scope ->
            ControllerSession(scope, { transport }, onLost = { lost.complete(Unit) })
                .also { it.registerCompletion(checkNotNull(command.completion)) }
        }) { session ->
            withTimeout(5000) {
                session.connect()
                assertEquals(0, session.completedCommand(command, {}).result)
                assertTrue(session.connected) // Only the announcement was observed.
                peer.repeatRestartNotice()
                duplicateAcknowledged.await()
                assertEquals(receipts[0].sequence, receipts[1].sequence)
                assertTrue(receipts.all { it.payload.contentEquals(byteArrayOf(0)) })
                peer.finishRestart()
                lost.await()
                assertFalse(session.connected)
            }
        }
    }
}
