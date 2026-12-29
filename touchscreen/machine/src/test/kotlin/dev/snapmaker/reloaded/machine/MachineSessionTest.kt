package dev.snapmaker.reloaded.machine

import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.protocol.SacpCodec
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MachineSessionTest {
    @Test fun bootHeldInputIsDiscoveredWithoutReportsAndReleasedInputAloneDoesNotCreateAnEmergency() = runBlocking {
        for ((initiallyPressed, failPosition) in listOf(false to false, true to false, true to true)) {
            val pressed = AtomicBoolean(initiallyPressed)
            val events = CopyOnWriteArrayList<EmergencyObservation>()
            val stream = FakeTransport { request, transport ->
                if (request.attribute == 0) {
                    val body = when (request.commandSet to request.commandId) {
                        1 to 0x21 -> byteArrayOf(0, 3, 1) + u32(123) + string("2.8") + string("A400")
                        1 to 0x20 -> byteArrayOf(0, 1) + module(12, 517)
                        1 to 0x3b -> byteArrayOf(0, if (pressed.get()) 1 else 0)
                        1 to 0x30 -> if (failPosition) byteArrayOf(1) else response(request).payload
                        else -> response(request).payload
                    }
                    transport.enqueue(SacpCodec.encode(request.copy(receiverId = 2, senderId = 1, attribute = 1, payload = body)))
                }
            }
            val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default + EmergencyObserver { events.add(it) })
            val session = MachineSession(owner, { stream })
            try {
                session.connect(); session.await(if (failPosition) ConnectionState.ERROR else ConnectionState.CONNECTED)
                assertEquals(if (initiallyPressed) listOf(EmergencyObservation(true)) else emptyList<EmergencyObservation>(), events)
                if (!failPosition) {
                    pressed.set(false)
                    val queries = session.state.value.diagnostics.completedQueries
                    session.refresh()
                    withTimeout(4000) { session.state.first { !it.refreshing && it.diagnostics.completedQueries > queries } }
                    if (initiallyPressed) assertEquals(EmergencyObservation(false), events.last()) else assertTrue(events.isEmpty())
                }
                assertTrue(stream.writes.filter { it.attribute == 0 }.all { (it.commandSet == 1 && it.commandId in setOf(0x20, 0x21, 0x30, 0x3b)) || (it.commandSet == 4 && it.commandId == 2) })
            } finally { session.close(); owner.coroutineContext[Job]!!.cancelAndJoin() }
        }
    }

    @Test fun emergencyReportDuringInputQueryCannotBeOverwrittenByItsOlderReply() = runBlocking {
        for (reportedPressed in listOf(false, true)) {
            val events = CopyOnWriteArrayList<EmergencyObservation>()
            val stream = FakeTransport { request, transport ->
                if (request.attribute == 0) {
                    val body = when (request.commandSet to request.commandId) {
                        1 to 0x21 -> byteArrayOf(0, 3, 1) + u32(123) + string("2.8") + string("A400")
                        1 to 0x20 -> byteArrayOf(0, 1) + module(12, 517)
                        1 to 0x3b -> {
                            val event = SacpFrame(2, 1, 0, 500, 4, if (reportedPressed) 0 else 1,
                                if (reportedPressed) byteArrayOf(0, 5, 2, 1, 0) else byteArrayOf(1, 0, 5, 2, 1, 0))
                            transport.enqueue(SacpCodec.encode(event))
                            byteArrayOf(0, if (reportedPressed) 0 else 1)
                        }
                        else -> response(request).payload
                    }
                    transport.enqueue(SacpCodec.encode(request.copy(receiverId = 2, senderId = 1, attribute = 1, payload = body)))
                }
            }
            val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default + EmergencyObserver { events.add(it) })
            val session = MachineSession(owner, { stream })
            try {
                session.connect(); session.await(ConnectionState.CONNECTED)
                assertEquals(listOf(EmergencyObservation(reportedPressed)), events)
                assertTrue(stream.writes.any { it.attribute == 1 && it.commandSet == 4 })
            } finally { session.close(); owner.coroutineContext[Job]!!.cancelAndJoin() }
        }
    }

    @Test fun `passive controller states survive refresh ignore stale reports and clear on disconnect`() = runBlocking {
        val stream = FakeTransport { request, transport ->
            if (request.attribute == 0) transport.enqueue(SacpCodec.encode(response(request)))
        }
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = MachineSession(owner, { stream })
        fun report(sequence: Int, state: Int) = stream.enqueue(SacpCodec.encode(
            SacpFrame(2, 1, 1, sequence, 1, 0xa0, byteArrayOf(0, state.toByte(), 1))))
        try {
            session.connect(); session.await(ConnectionState.CONNECTED)
            assertNull(session.state.value.controllerState)
            report(65535, 2)
            withTimeout(4000) { session.state.first { it.controllerState?.mode == ControllerMode.PRINTING } }
            report(0, 33)
            withTimeout(4000) { session.state.first { it.controllerState?.mode == ControllerMode.AUTO_BED_LEVELING } }
            report(65535, 0)
            val queries = session.state.value.diagnostics.completedQueries
            session.refresh()
            withTimeout(4000) { session.state.first { it.diagnostics.completedQueries > queries && !it.refreshing } }
            assertEquals(ControllerMode.AUTO_BED_LEVELING, session.state.value.controllerState!!.mode)
            assertTrue(session.state.value.controllerState!!.motionQueued)
            assertFalse(stream.writes.any { it.commandSet == 1 && it.commandId in setOf(0, 1, 0xa0) })
            session.disconnect()
            assertNull(session.state.value.controllerState)
        } finally { session.close(); owner.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `unsolicited faults are acknowledged and survive telemetry refresh until controller clear`() = runBlocking {
        val stream = FakeTransport { request, transport ->
            if (request.attribute == 0) transport.enqueue(SacpCodec.encode(response(request)))
        }
        val emergencies = CopyOnWriteArrayList<EmergencyObservation>()
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default + EmergencyObserver { emergencies.add(it) })
        val session = MachineSession(owner, { stream })
        try {
            session.connect(); session.await(ConnectionState.CONNECTED)
            assertNull(session.state.value.faults)
            val raised = SacpFrame(2, 1, 0, 500, 4, 0, byteArrayOf(0, 5, 2, 1, 1, 3))
            stream.enqueue(SacpCodec.encode(raised))
            withTimeout(4000) { session.state.first { it.faults?.faults?.size == 1 } }
            stream.enqueue(SacpCodec.encode(raised))
            session.refresh()
            withTimeout(4000) { session.state.first { it.diagnostics.completedQueries >= 9 && !it.refreshing } }
            assertEquals(1, session.state.value.faults!!.faults.size)
            assertEquals(listOf(3), session.state.value.faults!!.restrictions)
            assertTrue(stream.writes.any { it.attribute == 1 && it.commandSet == 4 && it.commandId == 0 && it.sequence == 500 })
            val cleared = raised.copy(sequence = 501, commandId = 1, payload = byteArrayOf(1, 0, 5, 2, 1, 0))
            stream.enqueue(SacpCodec.encode(cleared))
            withTimeout(4000) { session.state.first { it.faults?.faults?.isEmpty() == true } }
            stream.enqueue(SacpCodec.encode(raised))
            session.refresh()
            withTimeout(4000) { session.state.first { it.diagnostics.completedQueries >= 13 && !it.refreshing } }
            assertTrue(session.state.value.faults!!.faults.isEmpty())
            assertTrue(session.state.value.faults!!.restrictions.isEmpty())
            assertTrue(stream.writes.none { it.attribute == 0 && it.commandSet == 4 })
            session.disconnect()
            assertNull(session.state.value.faults)
            assertEquals(listOf(EmergencyObservation(true), EmergencyObservation(false)), emergencies)
        } finally { session.close(); owner.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `correlates every header field and decodes fragmented replies`() = runBlocking {
        val stream = FakeTransport { request, transport ->
            val reply = response(request)
            val mismatches = listOf(reply.copy(receiverId = 3), reply.copy(senderId = 3),
                reply.copy(attribute = 0), reply.copy(sequence = (reply.sequence + 1) and 65535),
                reply.copy(commandSet = 2), reply.copy(commandId = 0x70))
            mismatches.forEach { transport.enqueue(SacpCodec.encode(it.copy(payload = byteArrayOf(99)))) }
            val encoded = SacpCodec.encode(reply)
            val corrupt = encoded.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            transport.enqueue(byteArrayOf(1, 2, 3) + corrupt)
            encoded.forEach { transport.enqueue(byteArrayOf(it)) }
        }
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = MachineSession(owner, { stream })
        try {
            session.connect()
            session.connect()
            val snapshot = session.await(ConnectionState.CONNECTED).snapshot!!
            assertEquals(3, snapshot.modules.size)
            assertEquals(42.5, snapshot.coordinates.coordinates.single().value, 0.0)
            assertEquals(7, snapshot.fdm.single().key)
            assertEquals(200.5, snapshot.fdm.single().extruders.single().currentTemperature, 0.0)
            assertEquals(60.5, snapshot.beds.single().zones.single().currentTemperature, 0.0)
            assertEquals(listOf(1 to 0x21, 1 to 0x20, 1 to 0x30, 0x10 to 1, 0x14 to 1),
                stream.writes.take(5).map { it.commandSet to it.commandId })
            assertEquals(listOf(0, 1, 2, 3, 4), stream.writes.take(5).map { it.sequence })
        } finally { session.close(); owner.coroutineContext[Job]!!.cancelAndJoin() }
        assertTrue(stream.closed.get())
    }

    @Test fun `timeout clears a successful snapshot and closes transport without retry`() = runBlocking {
        val reply = AtomicBoolean(true)
        val stream = FakeTransport { request, transport ->
            if (reply.get()) transport.enqueue(SacpCodec.encode(response(request)))
        }
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = MachineSession(owner, { stream }, requestTimeoutMs = 150)
        try {
            session.connect()
            session.await(ConnectionState.CONNECTED)
            reply.set(false)
            session.refresh()
            val failed = session.await(ConnectionState.ERROR)
            assertNull(failed.snapshot)
            assertEquals(SessionDiagnostics(), failed.diagnostics)
            assertFalse(failed.refreshing)
            assertNotNull(failed.error)
            assertTrue(stream.closeSignal.await(3, TimeUnit.SECONDS))
            // Five initial requests and one unanswered modules request; no replay.
            assertEquals(6, stream.writes.size)
        } finally { session.close(); owner.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `disconnect cancels an outstanding request and reconnect starts clean`() = runBlocking {
        val blocked = FakeTransport { _, _ -> }
        val fresh = FakeTransport { request, transport -> transport.enqueue(SacpCodec.encode(response(request))) }
        val streams = ArrayDeque(listOf(blocked, fresh))
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = MachineSession(owner, { streams.removeFirst() })
        try {
            session.connect()
            withTimeout(3000) { blocked.firstWrite.await() }
            withTimeout(4000) { session.disconnect() }
            assertTrue(blocked.closed.get())
            assertEquals(DashboardState(), session.state.value)
            session.connect()
            session.await(ConnectionState.CONNECTED)
            assertEquals(0, fresh.writes.first().sequence)
            session.disconnect()
            assertTrue(fresh.closed.get())
            assertNull(session.state.value.snapshot)
        } finally { session.close(); owner.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `malformed matching response clears stale data and owner cancellation closes reader`() = runBlocking {
        val corrupt = AtomicBoolean(false)
        val stream = FakeTransport { request, transport ->
            val reply = response(request)
            transport.enqueue(SacpCodec.encode(if (corrupt.get()) reply.copy(payload = byteArrayOf(0)) else reply))
        }
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = MachineSession(owner, { stream })
        try {
            session.connect()
            session.await(ConnectionState.CONNECTED)
            corrupt.set(true)
            session.refresh()
            assertNull(session.await(ConnectionState.ERROR).snapshot)
            assertTrue(stream.closeSignal.await(3, TimeUnit.SECONDS))
        } finally { session.close(); owner.coroutineContext[Job]!!.cancelAndJoin() }

        val other = FakeTransport { request, transport -> transport.enqueue(SacpCodec.encode(response(request))) }
        val job = SupervisorJob()
        val cancelled = MachineSession(CoroutineScope(job + Dispatchers.Default), { other })
        cancelled.connect()
        cancelled.await(ConnectionState.CONNECTED)
        withTimeout(4000) { job.cancelAndJoin() }
        assertTrue(other.closed.get())
        assertEquals(DashboardState(), cancelled.state.value)
        cancelled.close()
    }

    @Test fun `reader EOF clears stale data and never opens another connection`() = runBlocking {
        val stream = FakeTransport { request, transport -> transport.enqueue(SacpCodec.encode(response(request))) }
        val opens = AtomicInteger(0)
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = MachineSession(owner, { opens.incrementAndGet(); stream })
        try {
            session.connect()
            session.await(ConnectionState.CONNECTED)
            stream.close()
            val failure = session.await(ConnectionState.ERROR)
            assertNull(failure.snapshot)
            assertEquals("Controller disconnected", failure.error)
            assertEquals(1, opens.get())
        } finally { session.close(); owner.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `owner cancellation unblocks both native read and write immediately`() = runBlocking {
        val stream = FakeTransport { _, transport ->
            transport.closeSignal.await()
            error("Write cancelled by close")
        }
        val job = SupervisorJob()
        val session = MachineSession(CoroutineScope(job + Dispatchers.Default), { stream })
        session.connect()
        withTimeout(4000) { stream.firstWrite.await() }
        withTimeout(4000) { job.cancelAndJoin() }
        assertTrue(stream.closed.get())
        assertEquals(DashboardState(), session.state.value)
        session.close()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `owner cancelled before connection dispatch clears connecting state`() = runTest {
        val owner = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        var opened = false
        val session = MachineSession(owner, {
            opened = true
            FakeTransport { _, _ -> }
        }, StandardTestDispatcher(testScheduler))
        session.connect()
        assertEquals(ConnectionState.CONNECTING, session.state.value.connection)
        owner.cancel()
        runCurrent()
        assertFalse(opened)
        assertEquals(DashboardState(), session.state.value)
        session.close()
    }

    @Test fun `disconnect clears immediately and finishes cleanup after caller cancellation`() = runBlocking {
        val stream = FakeTransport { request, transport -> transport.enqueue(SacpCodec.encode(response(request))) }
        val closeEntered = CompletableDeferred<Unit>()
        val releaseClose = CountDownLatch(1)
        val delayedClose = object : ByteTransport by stream {
            override fun close() {
                stream.close()
                closeEntered.complete(Unit)
                releaseClose.await()
            }
        }
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = MachineSession(owner, { delayedClose })
        var disconnect: Job? = null
        try {
            session.connect()
            session.await(ConnectionState.CONNECTED)
            disconnect = launch { session.disconnect() }
            withTimeout(4000) { closeEntered.await() }
            assertEquals(DashboardState(), session.state.value)
            disconnect.cancel()
            assertFalse(disconnect.isCompleted)
            releaseClose.countDown()
            withTimeout(4000) { disconnect.join() }
            assertEquals(DashboardState(), session.state.value)
        } finally {
            releaseClose.countDown()
            disconnect?.join()
            session.close()
            owner.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    @Test fun `deadline runs independently of a blocked single I O worker`() = runBlocking {
        val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val stream = FakeTransport { _, transport ->
            transport.closeSignal.await()
            error("Write cancelled by close")
        }
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = MachineSession(owner, { stream }, worker, requestTimeoutMs = 150)
        try {
            session.connect()
            val failure = session.await(ConnectionState.ERROR)
            assertNotNull(failure.error)
            assertTrue(stream.closeSignal.await(3, TimeUnit.SECONDS))
            assertEquals(1, stream.writes.size)
        } finally {
            session.close()
            owner.coroutineContext[Job]!!.cancelAndJoin()
            worker.close()
        }
    }

    @Test fun `reconnect requested during failed connection cleanup is not dropped`() = runBlocking {
        val failed = FakeTransport { request, transport -> transport.enqueue(SacpCodec.encode(response(request))) }
        val fresh = FakeTransport { request, transport -> transport.enqueue(SacpCodec.encode(response(request))) }
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CountDownLatch(1)
        lateinit var session: MachineSession
        val delayedCleanup = object : ByteTransport by failed {
            override fun close() {
                failed.close()
                if (session.state.value.connection == ConnectionState.ERROR) {
                    cleanupEntered.complete(Unit)
                    releaseCleanup.await()
                }
            }
        }
        val streams = ArrayDeque(listOf(delayedCleanup, fresh))
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        session = MachineSession(owner, { streams.removeFirst() })
        var reconnect: Job? = null
        try {
            session.connect()
            session.await(ConnectionState.CONNECTED)
            failed.close()
            withTimeout(4000) { cleanupEntered.await() }
            reconnect = launch(start = CoroutineStart.UNDISPATCHED) { session.connect() }
            // The failed job has published ERROR but still owns its transport.
            assertFalse(reconnect.isCompleted)
            releaseCleanup.countDown()
            withTimeout(4000) { reconnect.join() }
            session.await(ConnectionState.CONNECTED)
            assertEquals(0, fresh.writes.first().sequence)
        } finally {
            releaseCleanup.countDown()
            reconnect?.join()
            session.close()
            owner.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    @Test fun `refresh immediately marks busy coalesces taps and measures completed work`() = runBlocking {
        val refreshEntered = CompletableDeferred<Unit>()
        val releaseRefresh = CountDownLatch(1)
        val stream = FakeTransport { request, transport ->
            if (request.sequence == 5) {
                refreshEntered.complete(Unit)
                releaseRefresh.await()
            }
            transport.enqueue(SacpCodec.encode(response(request)))
        }
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = MachineSession(owner, { stream })
        try {
            session.connect()
            val initial = session.await(ConnectionState.CONNECTED)
            assertEquals(5L, initial.diagnostics.completedQueries)
            assertNotNull(initial.diagnostics.lastQueryDurationMs)
            assertNotNull(initial.diagnostics.lastRefreshDurationMs)
            session.refresh()
            assertTrue(session.state.value.refreshing)
            assertSame(initial.snapshot, session.state.value.snapshot)
            withTimeout(4000) { refreshEntered.await() }
            repeat(20) { session.refresh() }
            releaseRefresh.countDown()
            val refreshed = withTimeout(4000) { session.state.first {
                !it.refreshing && it.diagnostics.completedQueries >= 9
            } }
            assertEquals(9L, refreshed.diagnostics.completedQueries)
            assertEquals(9, stream.writes.size)
            assertSame(initial.snapshot, refreshed.snapshot)
        } finally {
            releaseRefresh.countDown()
            session.close()
            owner.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    @Test fun `unchanged snapshot sections retain identity while changed values propagate`() = runBlocking {
        val coordinate = AtomicInteger(42500)
        val stream = FakeTransport { request, transport ->
            val reply = response(request)
            val payload = if (request.commandSet == 1 && request.commandId == 0x30) {
                reply.payload.copyOf().also { u32(coordinate.get()).copyInto(it, 6) }
            } else reply.payload
            transport.enqueue(SacpCodec.encode(reply.copy(payload = payload)))
        }
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = MachineSession(owner, { stream })
        try {
            session.connect()
            val initial = session.await(ConnectionState.CONNECTED).snapshot!!
            coordinate.set(43000)
            session.refresh()
            val changed = withTimeout(4000) { session.state.first {
                !it.refreshing && it.diagnostics.completedQueries >= 9
            } }.snapshot!!
            assertNotSame(initial, changed)
            assertNotSame(initial.coordinates, changed.coordinates)
            assertEquals(43.0, changed.coordinates.coordinates.single().value, 0.0)
            assertSame(initial.product, changed.product)
            assertSame(initial.modules, changed.modules)
            assertSame(initial.fdm, changed.fdm)
            assertSame(initial.beds, changed.beds)
            assertSame(initial.cnc, changed.cnc)
            assertSame(initial.enclosures, changed.enclosures)
            assertSame(initial.purifiers, changed.purifiers)
            assertSame(initial.laserLocks, changed.laserLocks)
        } finally { session.close(); owner.coroutineContext[Job]!!.cancelAndJoin() }
    }

    private suspend fun MachineSession.await(connection: ConnectionState): DashboardState =
        withTimeout(4000) { state.first { it.connection == connection } }

    private class FakeTransport(val onWrite: (SacpFrame, FakeTransport) -> Unit) : ByteTransport {
        val closed = AtomicBoolean(false)
        val closeSignal = CountDownLatch(1)
        val firstWrite = CompletableDeferred<Unit>()
        val writes = CopyOnWriteArrayList<SacpFrame>()
        private val input = LinkedBlockingQueue<ByteArray>()
        private var remaining = byteArrayOf()
        fun enqueue(bytes: ByteArray) { input.put(bytes) }
        override fun read(buffer: ByteArray): Int {
            if (remaining.isEmpty()) remaining = input.take()
            if (remaining.isEmpty()) return -1
            val count = minOf(buffer.size, remaining.size)
            remaining.copyInto(buffer, endIndex = count)
            remaining = remaining.copyOfRange(count, remaining.size)
            return count
        }
        override fun write(bytes: ByteArray) {
            check(!closed.get())
            val request = SacpStreamDecoder().feed(bytes).single()
            writes.add(request)
            firstWrite.complete(Unit)
            onWrite(request, this)
        }
        override fun close() {
            if (closed.compareAndSet(false, true)) {
                input.offer(byteArrayOf())
                closeSignal.countDown()
            }
        }
    }

    companion object {
        private fun u16(value: Int) = byteArrayOf(value.toByte(), (value ushr 8).toByte())
        private fun u32(value: Int) = u16(value) + u16(value ushr 16)
        private fun string(value: String) = u16(value.toByteArray().size) + value.toByteArray()
        private fun module(key: Int, device: Int, status: Int = 2) = byteArrayOf(key.toByte()) + u16(device) +
            byteArrayOf(0, status.toByte()) + u32(123) + byteArrayOf(1) + string("2.8")
        private fun response(request: SacpFrame): SacpFrame {
            val payload = when (request.commandSet to request.commandId) {
                4 to 2 -> byteArrayOf(0, 0, 0)
                1 to 0x21 -> byteArrayOf(0, 4, 1) + u32(123) + string("2.8") + string("A400")
                1 to 0x20 -> byteArrayOf(0, 3) + module(7, 13) + module(8, 515) + module(9, 13, 5)
                1 to 0x30 -> byteArrayOf(0, 0, 0, 1, 1, 0) + u32(42500) + byteArrayOf(0)
                0x10 to 1 -> byteArrayOf(0, 7, 0, 0, 1, 0, 1, 1, 1, 0) +
                    u32(400) + u32(200500) + u32(210000) + byteArrayOf(0)
                0x14 to 1 -> byteArrayOf(0, 8, 1, 0) + u32(60500) + u16(60) + byteArrayOf(0)
                else -> error("Unexpected command ${request.commandSet}:${request.commandId}")
            }
            return request.copy(receiverId = 2, senderId = 1, attribute = 1, payload = payload)
        }
    }
}
