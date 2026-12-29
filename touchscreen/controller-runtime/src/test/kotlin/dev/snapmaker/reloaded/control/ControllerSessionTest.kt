package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

class ControllerSessionTest {
    @Test fun startupInventoryPublishesFaultsAndRestrictionsBeforeConnectReturns() = runBlocking {
        val stream = FakeTransport().apply {
            inventory = byteArrayOf(0, 0xf1.toByte(), 1, 1, 5, 2, 1, 2, 0, 8)
        }
        val session = ControllerSession(this, { stream })
        try {
            session.connect()
            val observation = checkNotNull(session.faults.value)
            assertEquals(listOf(MachineFault(1, 517, 1)), observation.faults)
            assertEquals(listOf(0, 8), observation.restrictions)
            assertNull(checkNotNull(observation.emergency).pressed)
        } finally { session.close() }
    }

    @Test fun preflightPinsTheStartupFormatAndNeverTreatsCorruptionAsClear() = runBlocking {
        val stock = byteArrayOf(0, 0, 0)
        val versioned = byteArrayOf(0, 0xf1.toByte(), 0, 0)
        val corrupt = byteArrayOf(0, 0xf1.toByte(), 0)
        for (initial in listOf(stock, versioned, corrupt)) {
            val stream = FakeTransport().apply { inventory = initial }
            val session = ControllerSession(this, { stream })
            try {
                session.connect()
                assertEquals(initial === versioned, session.hasVersionedInventory)
                if (initial !== corrupt) session.requireNoReportedFaults()
                for (bad in listOf(byteArrayOf(0, 0, 1, 0), byteArrayOf(0, 1, 0, 5, 2, 1, 0),
                    corrupt, if (initial === stock) versioned else stock)) {
                    stream.inventory = bad
                    assertTrue(runCatching { session.requireNoReportedFaults() }.isFailure)
                }
            } finally { session.close() }
        }
    }

    private class FakeTransport : ByteTransport {
        private val incoming = LinkedBlockingQueue<ByteArray>()
        private val closed = AtomicBoolean()
        private val writeCount = MutableStateFlow(0)
        val writes = CopyOnWriteArrayList<SacpFrame>()
        @Volatile var onWrite: (SacpFrame) -> Unit = { if (it.attribute == 0) respond(it, byteArrayOf(0)) }
        var inventory = byteArrayOf(0, 0, 0)
        @Volatile var onCleanup: (SacpFrame) -> Unit = { respond(it, byteArrayOf(0)) }

        override fun read(buffer: ByteArray): Int {
            val bytes = incoming.take()
            if (bytes.isEmpty()) return -1
            bytes.copyInto(buffer)
            return bytes.size
        }

        override fun write(bytes: ByteArray) {
            check(!closed.get())
            val frame = SacpStreamDecoder().feed(bytes).single()
            if (frame.attribute == 0 && frame.commandSet == 4 && frame.commandId == 2) {
                respond(frame, inventory)
                return
            }
            writes += frame
            if (frame.attribute == 0 && frame.commandSet == 1 && frame.commandId == 7) {
                assertArrayEquals(byteArrayOf(2), frame.payload)
                onCleanup(frame)
            } else onWrite(frame)
            writeCount.value = writes.size
        }

        fun respond(request: SacpFrame, payload: ByteArray) =
            enqueue(SacpFrame(2, 1, 1, request.sequence, request.commandSet, request.commandId, payload))

        fun telemetry(set: Int, id: Int, sequence: Int, payload: ByteArray) =
            enqueue(SacpFrame(2, 1, 1, sequence, set, id, payload))

        fun sensorReport(sequence: Int, key: Int, left: Int, right: Int = left, present: Boolean = true, active: Int = 0) =
            telemetry(0x10, 0xa0, sequence, payload {
                u8(0); u8(key); u8(2)
                listOf(left, right).forEachIndexed { index, disabled ->
                    u8(index); u8(if (present) 0 else 1); u8(disabled); u8(active); u8(0); i32(0); i32(0); i32(0)
                }
            })

        private fun enqueue(frame: SacpFrame) { incoming.put(SacpCodec.encode(frame)) }

        suspend fun awaitWrites(predicate: (List<SacpFrame>) -> Boolean): List<SacpFrame> = withTimeout(3000) {
            var snapshot: List<SacpFrame> = emptyList()
            writeCount.first {
                snapshot = writes.toList()
                predicate(snapshot)
            }
            snapshot
        }

        override fun close() { if (closed.compareAndSet(false, true)) incoming.put(byteArrayOf()) }
    }

    private suspend fun fixture(block: suspend (FakeTransport, ControllerSession) -> Unit) {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val stream = FakeTransport()
        val session = ControllerSession(owner, { stream })
        try {
            session.connect()
            block(stream, session)
        } finally {
            session.close()
            owner.coroutineContext.job.cancelAndJoin()
        }
    }

    private fun fanStatus(speed: Int): ByteArray = payload {
        u8(0); u8(7); u8(3)
        repeat(3) { index -> u8(index); u8(index); u8(speed) }
    }

    private fun bedStatus(center: Int, outer: Int, mode: Int): ByteArray = payload {
        u8(0); u8(8); u8(2)
        listOf(center, outer).forEachIndexed { index, target -> u8(index); i32(20000); u16(target) }
        u8(mode)
    }

    @Test fun stateWaitersCannotSeeANewModeBeforeTheWorkflowHasHandledIt() = runBlocking {
        withTimeout(5000) {
            fixture { stream, session ->
                val entered = CompletableDeferred<Unit>()
                val release = java.util.concurrent.CountDownLatch(1)
                val events = ControllerSession.Events(onControllerState = {
                    entered.complete(Unit)
                    check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                })
                session.attach(events)
                try {
                    stream.telemetry(1, 0xa0, 1, byteArrayOf(0, 13, 0))
                    entered.await()
                    assertNull(session.controllerReports.value)
                } finally { release.countDown() }
                assertEquals(ControllerMode.REPLACING_PARTS, session.controllerReports.first { it != null }!!.records.single().mode)
                session.detach(events)
            }
        }
    }

    @Test fun `sensor subscription accepts early matching reports once and close awaits cleanup`() = runBlocking {
        fixture { stream, session ->
            stream.onWrite = { request ->
                if (request.attribute == 0 && request.commandSet == 1) {
                    if (request.commandId == 0) {
                        assertArrayEquals(payload { u8(0x10); u8(0xa0); u16(500) }, request.payload)
                        stream.sensorReport(200, 8, 1)
                        stream.sensorReport(201, 7, 0)
                    } else fail("Unexpected subscription command: ${request.commandId}")
                    stream.respond(request, byteArrayOf(0))
                }
            }
            assertTrue(session.readFilamentDetection(7))
            val next = async(start = CoroutineStart.UNDISPATCHED) { session.readFilamentDetection(7) }
            stream.sensorReport(202, 7, 1)
            assertFalse(withTimeout(3000) { next.await() })
            val unsubscribe = CompletableDeferred<SacpFrame>()
            stream.onCleanup = { unsubscribe.complete(it) }
            val firstClose = launch(start = CoroutineStart.UNDISPATCHED) { session.close() }
            val command = withTimeout(3000) { unsubscribe.await() }
            val secondClose = launch(start = CoroutineStart.UNDISPATCHED) { session.close() }
            assertFalse(secondClose.isCompleted)
            stream.respond(command, byteArrayOf(0))
            withTimeout(3000) { joinAll(firstClose, secondClose) }
            assertEquals(1, stream.writes.count { it.commandSet == 1 && it.commandId == 0 })
            assertEquals(2, stream.writes.count { it.commandSet == 1 && it.commandId == 7 })
            assertFalse(stream.writes.any { it.commandSet == 1 && it.commandId == 1 })
            assertFalse(stream.writes.any { it.commandSet == 0x10 && it.commandId == 0xa0 })
        }
    }

    @Test fun `equal telemetry emits for new sequences while invalid reports clear and abort resets`() = runBlocking {
        fixture { stream, session ->
            stream.onWrite = { request ->
                if (request.attribute == 0) stream.respond(request,
                    if (request.commandSet == 1 && request.commandId == 0x30) byteArrayOf(0, 0, 0, 1, 0, 0) else byteArrayOf(0))
            }
            val received = Channel<TelemetryReport<FdmExtruderReport>?>(Channel.UNLIMITED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                session.fdmReports.collect { received.send(it) }
            }
            try {
                assertNull(withTimeout(3000) { received.receive() })
                stream.sensorReport(200, 7, 0)
                val first = checkNotNull(withTimeout(3000) { received.receive() })
                stream.sensorReport(201, 7, 0)
                val second = checkNotNull(withTimeout(3000) { received.receive() })
                assertEquals(200, first.sequence)
                assertEquals(201, second.sequence)
                assertEquals(first.records, second.records)

                stream.sensorReport(201, 7, 1) // Duplicate sequence cannot overwrite.
                stream.sensorReport(200, 7, 1) // Stale sequence cannot overwrite.
                session.query(ReadOnlyCommands.coordinates())
                assertSame(second, session.fdmReports.value)
                assertTrue(received.tryReceive().isFailure)

                stream.sensorReport(202, 7, 0, 1) // Invalid shared field clears validated records.
                val invalid = checkNotNull(withTimeout(3000) { received.receive() })
                assertEquals(202, invalid.sequence)
                assertTrue(invalid.records.isEmpty())
                session.abort()
                assertNull(withTimeout(3000) { received.receive() })
            } finally {
                collector.cancelAndJoin()
            }
        }
        fixture { stream, session ->
            stream.onWrite = { request ->
                if (request.attribute == 0) stream.respond(request,
                    if (request.commandSet == 1 && request.commandId == 0x30) byteArrayOf(0, 0, 0, 1, 0, 0) else byteArrayOf(0))
            }
            session.subscribePrintTelemetry()
            stream.telemetry(0x14, 0xa0, 65535, bedStatus(110, 80, 1))
            stream.telemetry(0x10, 0xa3, 100, fanStatus(127))
            stream.sensorReport(65535, 7, 1, present = false)
            session.query(ReadOnlyCommands.coordinates())
            assertEquals(110, session.bedReports.value!!.records.single().zones[0].targetTemperature)
            assertEquals(127, session.fanReports.value!!.records.single().fans.last().speed)
            assertEquals(listOf(1, 1), session.fdmReports.value!!.records.single().extruders.map { it.filamentStatus })

            stream.telemetry(0x14, 0xa0, 0, bedStatus(50, 0, 0))
            stream.telemetry(0x14, 0xa0, 65535, bedStatus(100, 80, 1))
            stream.telemetry(0x14, 0xa0, 1, bedStatus(50, 0, 2))
            stream.telemetry(0x10, 0xa3, 101, fanStatus(127).also { it[6] = 0 }) // Duplicate index.
            stream.sensorReport(0, 7, 0)
            session.query(ReadOnlyCommands.coordinates())
            assertTrue(session.bedReports.value!!.records.isEmpty())
            assertTrue(session.fanReports.value!!.records.isEmpty())
            assertEquals(listOf(0, 0), session.fdmReports.value!!.records.single().extruders.map { it.filamentDetectionStatus })
            assertFalse(stream.writes.any { it.attribute == 1 })

            session.abort()
            assertNull(session.bedReports.value)
            assertNull(session.fanReports.value)
            assertNull(session.fdmReports.value)
        }
    }

    @Test fun `concurrent telemetry shares ACKs and close waits for in-flight ACK`() = runBlocking {
        fixture { stream, session ->
            val requests = Channel<SacpFrame>(Channel.UNLIMITED)
            stream.onWrite = { requests.trySend(it) }
            val first = async(start = CoroutineStart.UNDISPATCHED) { session.subscribePrintTelemetry() }
            val second = async(start = CoroutineStart.UNDISPATCHED) { session.subscribePrintTelemetry() }
            for ((set, id, interval) in listOf(Triple(0x10, 0xa0, 500), Triple(0x14, 0xa0, 500), Triple(0x10, 0xa3, 1000))) {
                val request = withTimeout(3000) { requests.receive() }
                assertEquals(0, request.commandId)
                assertArrayEquals(payload { u8(set); u8(id); u16(interval) }, request.payload)
                assertFalse(first.isCompleted)
                assertFalse(second.isCompleted)
                stream.respond(request, byteArrayOf(0))
            }
            withTimeout(3000) { awaitAll(first, second) }
            session.subscribePrintTelemetry()
            assertEquals(3, stream.writes.count { it.commandSet == 1 && it.commandId == 0 })
        }
        fixture { stream, session ->
            val fanRequest = CompletableDeferred<SacpFrame>()
            stream.onWrite = { request ->
                if (request.commandId == 0 && (request.payload[1].toInt() and 255) == 0xa3) fanRequest.complete(request)
                else stream.respond(request, byteArrayOf(0))
            }
            val subscriber = async { runCatching { session.subscribePrintTelemetry() } }
            val fan = withTimeout(3000) { fanRequest.await() }
            val closer = launch(start = CoroutineStart.UNDISPATCHED) { session.close() }
            assertFalse(closer.isCompleted)
            assertEquals(1, stream.writes.count { it.commandSet == 1 && it.commandId == 7 })
            stream.respond(fan, byteArrayOf(0))
            withTimeout(3000) { closer.join(); subscriber.await().getOrThrow() }
            assertEquals(2, stream.writes.count { it.commandSet == 1 && it.commandId == 7 })
            assertFalse(session.connected)
        }
    }

    @Test fun `telemetry and cleanup rejections keep errors visible without retrying`() = runBlocking {
        for (rejectId in listOf(0xa0, 0xa3)) fixture { stream, session ->
            stream.onWrite = { request ->
                val id = request.payload[1].toInt() and 255
                val set = request.payload[0].toInt() and 255
                val reject = request.commandId == 0 && id == rejectId && (id == 0xa3 || set == 0x14)
                stream.respond(request, byteArrayOf(if (reject) 6 else 0))
            }
            assertTrue(runCatching { session.subscribePrintTelemetry() }.isFailure)
            assertTrue(session.connected)
            assertFalse(stream.writes.any { it.commandSet == 1 && it.commandId == 1 })
            stream.onCleanup = { stream.respond(it, byteArrayOf(6)) }
            val failure = checkNotNull(runCatching { session.close() }.exceptionOrNull())
            assertTrue(failure.suppressed.isEmpty())
            assertEquals(if (rejectId == 0xa0) 2 else 3, stream.writes.count { it.commandSet == 1 && it.commandId == 0 })
            assertEquals(2, stream.writes.count { it.commandSet == 1 && it.commandId == 7 })
            assertFalse(session.connected)
        }
    }

    @Test fun `sensor write waits for post ACK report invalid fields fail and cancel aborts`() = runBlocking {
        fixture { stream, session ->
            val written = CompletableDeferred<SacpFrame>()
            stream.onWrite = { request ->
                if (request.attribute == 0) {
                    when {
                        request.commandSet == 1 && request.commandId == 0 -> {
                            stream.sensorReport(200, 7, 0)
                            stream.respond(request, byteArrayOf(0))
                        }
                        request.commandSet == 0x10 -> {
                            stream.sensorReport(201, 7, 1)
                            written.complete(request)
                        }
                        request.commandSet == 1 && request.commandId == 0x30 ->
                            stream.respond(request, byteArrayOf(0, 0, 0, 1, 0, 0))
                        else -> stream.respond(request, byteArrayOf(0))
                    }
                }
            }
            assertTrue(session.readFilamentDetection(7))
            val write = async { session.setFilamentDetection(7, false) { } }
            val command = withTimeout(3000) { written.await() }
            assertFalse(write.isCompleted)
            stream.respond(command, byteArrayOf(0))
            session.query(ReadOnlyCommands.coordinates())
            stream.sensorReport(201, 7, 1)
            stream.sensorReport(202, 8, 1)
            session.query(ReadOnlyCommands.coordinates())
            assertFalse(write.isCompleted)
            stream.sensorReport(203, 7, 1)
            assertEquals(0, withTimeout(3000) { write.await() })
        }
        for (statuses in listOf(listOf(2, 2), listOf(0, 1))) fixture { stream, session ->
            stream.onWrite = { request ->
                if (request.attribute == 0) {
                    stream.respond(request, byteArrayOf(0))
                    if (request.commandSet == 1 && request.commandId == 0) stream.sensorReport(200, 7, statuses[0], statuses[1])
                }
            }
            assertTrue(runCatching { session.readFilamentDetection(7) }.exceptionOrNull() is ProtocolException)
            assertTrue(session.connected)
        }
        fixture { stream, session ->
            stream.onWrite = { request ->
                if (request.attribute == 0) {
                    stream.respond(request, byteArrayOf(0))
                    if (request.commandSet == 1 && request.commandId == 0) stream.sensorReport(200, 7, 0)
                }
            }
            assertTrue(session.readFilamentDetection(7))
            val first = async(start = CoroutineStart.UNDISPATCHED) { session.readFilamentDetection(7) }
            first.cancelAndJoin()
            assertTrue(session.connected)
            val second = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.readFilamentDetection(7) } }
            stream.close()
            assertTrue(withTimeout(3000) { second.await() }.isFailure)
            assertEquals(1, stream.writes.count { it.commandSet == 1 && it.commandId == 7 })
        }
        fixture { stream, session ->
            stream.onWrite = { if (it.attribute == 0) stream.respond(it, byteArrayOf(0)) }
            val write = async { session.setFilamentDetection(7, false) { } }
            stream.awaitWrites { it.any { frame -> frame.commandSet == 0x10 && frame.commandId == 4 } }
            write.cancelAndJoin()
            assertFalse(session.connected)
            assertEquals(1, stream.writes.count { it.commandSet == 1 && it.commandId == 7 })
            assertFalse(stream.writes.any { it.commandSet == 1 && it.commandId == 1 })
        }
    }

    @Test fun `failed unsubscribe stays visible while transport still closes`() = runBlocking {
        fixture { stream, session ->
            stream.onWrite = { request ->
                if (request.attribute == 0) {
                    stream.respond(request, byteArrayOf(0))
                    if (request.commandId == 0) stream.sensorReport(200, 7, 0)
                }
            }
            assertTrue(session.readFilamentDetection(7))
            stream.onCleanup = { stream.respond(it, byteArrayOf(6)) }
            assertTrue(runCatching { session.close() }.isFailure)
            assertFalse(session.connected)
            assertEquals(2, stream.writes.count { it.commandSet == 1 && it.commandId == 7 })
            assertFalse(stream.writes.any { it.commandSet == 1 && it.commandId == 1 })
        }
    }
}
