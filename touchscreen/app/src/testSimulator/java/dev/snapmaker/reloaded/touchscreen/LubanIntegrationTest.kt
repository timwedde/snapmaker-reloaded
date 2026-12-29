package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.control.ControllerLease

import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.remote.*
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import dev.snapmaker.reloaded.touchscreen.remote.*
import java.io.EOFException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Actual loopback socket, real app publication/selection, and one retained simulated controller. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = ArtisanApplication::class)
class LubanIntegrationTest {
    private class Peer(private val socket: Socket) {
        private val decoder = SacpStreamDecoder(SacpCodec.WIRE_MAX_FRAME_SIZE)
        private val incoming = ArrayDeque<SacpFrame>()
        fun send(sequence: Int, set: Int, id: Int, bytes: ByteArray = byteArrayOf()) =
            write(SacpFrame(2, 0, 0, sequence, set, id, bytes))
        private fun write(frame: SacpFrame) = socket.getOutputStream().write(SacpCodec.encode(frame, SacpCodec.WIRE_MAX_FRAME_SIZE))
        fun answer(frame: SacpFrame, bytes: ByteArray) = write(frame.copy(receiverId = 2, senderId = 0, attribute = 1, payload = bytes))
        fun queryProduct() = write(SacpFrame(1, 0, 0, 65, 1, 0x20, byteArrayOf()))
        fun rejectRaw(sequence: Int, set: Int, id: Int, bytes: ByteArray = byteArrayOf()) {
            write(SacpFrame(1, 0, 0, sequence, set, id, bytes))
            val refusal = next()
            assertEquals(sequence, refusal.sequence)
            assertArrayEquals(byteArrayOf(201.toByte()), refusal.payload)
        }
        fun nativeAction(sequence: Int, action: JobAction) {
            write(SacpFrame(1, 0, 0, sequence, 0xac, action.requestCommand, byteArrayOf()))
            val accepted = next()
            assertEquals(0, accepted.receiverId); assertEquals(1, accepted.senderId)
            assertEquals(1, accepted.attribute); assertEquals(sequence, accepted.sequence)
            assertEquals(action.requestCommand, accepted.commandId)
            assertArrayEquals(byteArrayOf(0), accepted.payload)
            val completed = next()
            assertEquals(0, completed.receiverId); assertEquals(1, completed.senderId)
            assertEquals(0, completed.attribute); assertEquals(action.completionCommand, completed.commandId)
            assertArrayEquals(byteArrayOf(0), completed.payload)
            write(completed.copy(receiverId = 1, senderId = 0, attribute = 1, payload = byteArrayOf(0)))
        }
        fun next(): SacpFrame {
            val bytes = ByteArray(8192)
            while (incoming.isEmpty()) {
                val count = socket.getInputStream().read(bytes)
                if (count < 0) throw EOFException()
                incoming.addAll(decoder.feed(bytes.copyOf(count)))
            }
            return incoming.removeFirst()
        }
    }

    @Test fun machiningNeedsLocalStartAndResumeAndNeverForwardsRawMotion() = runBlocking {
        for (head in listOf(15, 20)) withTimeout(30000) {
            val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
            val directory = Files.createTempDirectory("luban-machining")
            val service = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val machine = SimulatedJobController(toolheadId = head, subscriptionScope = service.reportScope())
            val library = app.filesDir.toPath().resolve("jobs")
            val print = PrintOwner(service, JobRunJournal(directory.resolve("journal")), RecoveryIntentStore(directory.resolve("intent")),
                { ControllerLease.owned(service, { machine }) }, library, foreground = {})
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val server = RemoteServerOwner(app, service, InetSocketAddress(loopback, 0), {})
            try {
                print.busy.first { !it }
                server.configure(RemoteSettings(true, RemoteVerification.EVERY_CONNECTION, true))
                val backend = RetainedRemotePrint(print, RemotePrintFiles(library)) { head }
                val address = server.start({ print.connectAndAwait() }, backend)
                val header = if (head == 20) ";header_type: laser\n;tool_head: 40W Laser Module"
                    else ";header_type: cnc\n;tool_head: levelTwoCNCToolheadForSM2"
                val body = ";Header Start\n$header\n;is_rotate: false\n;Header End\n" + "G1 Y1\n".repeat(500)
                val name = if (head == 20) "laser.nc" else "mill.cnc"
                val job = app.jobImporter.import(name, { body.byteInputStream() })
                val start = RemoteWire.startPrint(RemotePrintStart(head, name, job.identity.originalMd5))
                val prompts = backend.machining.prompt
                withContext(Dispatchers.IO) {
                    Socket(loopback, address.port).use { socket ->
                        socket.soTimeout = 5000
                        val client = Peer(socket)
                        client.send(0, 1, 5, RemoteWire.hello(RemoteHello("desktop", "Luban", "integration-token")))
                        server.approvals.respond(server.approvals.request.first { it != null }!!, true)
                        assertArrayEquals(RemoteWire.helloReply(0), client.next().payload)
                        client.rejectRaw(1, 0xac, 3)
                        client.rejectRaw(2, 0x15, 3, byteArrayOf(1, 2, 0))
                        client.rejectRaw(3, 1, 0, byteArrayOf(0xac.toByte(), 3, 100, 0))
                        client.send(4, 0xb0, 8, start)
                        val refused = prompts.first { it != null }!!
                        refused.respond(false)
                        assertArrayEquals(byteArrayOf(201.toByte()), client.next().payload)
                        client.send(5, 0xb0, 8, start)
                        val review = prompts.first { it != null }!!
                        refused.respond(true)
                        assertFalse(machine.state.value.started)
                        review.respond(true)
                        assertArrayEquals(byteArrayOf(0), client.next().payload)
                        print.state.first { it.phase == JobPhase.WORKING }
                        client.nativeAction(6, JobAction.PAUSE)
                        print.state.first { it.phase == JobPhase.PAUSED }
                        client.rejectRaw(7, 0xac, 5)
                        client.send(8, 0xb0, 0x0a)
                        val resume = prompts.first { it != null }!!
                        assertTrue(machine.state.value.paused)
                        resume.respond(true)
                        assertArrayEquals(byteArrayOf(0), client.next().payload)
                        print.state.first { it.phase == JobPhase.WORKING }
                        client.nativeAction(9, JobAction.STOP)
                        print.state.first { it.phase == JobPhase.STOPPED }
                    }
                }
            } finally {
                server.stop()
                print.close()
                print.busy.first { !it }
                machine.close()
                service.coroutineContext[Job]!!.cancelAndJoin()
                directory.toFile().deleteRecursively()
            }
        }
    }

    @Test fun uploadAndNativeControlsShareTheRetainedPrintAndDisconnectKeepsServing() = runBlocking {
        withTimeout(20000) {
            val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
            val directory = Files.createTempDirectory("luban-retained-integration")
            val service = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val machine = SimulatedJobController(subscriptionScope = service.reportScope())
            val opens = AtomicInteger()
            val journal = JobRunJournal(directory.resolve("journal"))
            val library = app.filesDir.toPath().resolve("jobs")
            val receipts = Channel<Int>(1)
            val transport = object : ByteTransport {
                override fun read(buffer: ByteArray) = machine.read(buffer)
                override fun write(bytes: ByteArray) {
                    val frame = SacpStreamDecoder().feed(bytes).single()
                    if (frame.senderId == 0 && frame.attribute == 0 && frame.commandSet == 0xac &&
                        frame.commandId in setOf(4, 5, 6)) {
                        val expected = JobAction.entries.single { it.requestCommand == frame.commandId }
                        assertEquals(expected, journal.read()!!.action)
                        assertEquals(JobPhase.UNKNOWN, journal.read()!!.phase)
                    }
                    machine.write(bytes)
                    if (frame.senderId == 0 && frame.attribute == 1 && frame.commandSet == JobWire.COMMAND_SET)
                        check(receipts.trySend(frame.commandId).isSuccess)
                }
                override fun close() = machine.close()
            }
            val print = PrintOwner(service, journal, RecoveryIntentStore(directory.resolve("intent")), { ControllerLease.owned(service, { opens.incrementAndGet(); transport }) }, library, foreground = {})
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val server = RemoteServerOwner(app, service, InetSocketAddress(loopback, 0), {})
            try {
                print.busy.first { !it }
                server.configure(RemoteSettings(true, RemoteVerification.EVERY_CONNECTION, false))
                val fdmMounted = AtomicBoolean(true)
                val backend = RetainedRemotePrint(print, RemotePrintFiles(library)) { check(fdmMounted.get()); 13 }
                val address = server.start({ print.connectAndAwait() }, backend)
                val gcode = "G1 X1\n".repeat(1000).toByteArray()
                val md5 = MessageDigest.getInstance("MD5").digest(gcode).joinToString("") { "%02x".format(it) }
                withContext(Dispatchers.IO) {
                    Socket(loopback, address.port).use { socket ->
                        socket.soTimeout = 5000
                        val client = Peer(socket)
                        client.send(0, 1, 5, RemoteWire.hello(RemoteHello("test-desktop", "Luban", "integration-token")))
                        val approval = server.approvals.request.first { it != null }!!
                        assertEquals(0, opens.get())
                        assertFalse(machine.state.value.started)
                        server.approvals.respond(approval, true)
                        assertArrayEquals(RemoteWire.helloReply(0), client.next().payload)

                        client.send(1, 0xb0, 0, RemoteWire.file(RemoteFile("part.gcode", gcode.size.toLong(), 1, md5)))
                        assertArrayEquals(byteArrayOf(0), client.next().payload)
                        val pull = client.next()
                        assertEquals(0xb0, pull.commandSet); assertEquals(1, pull.commandId)
                        assertEquals(md5 to 0, RemoteWire.decodeChunkRequest(pull.payload))
                        client.answer(pull, RemoteWire.chunkReply(0, RemoteChunk(md5, 0, gcode)))
                        val complete = client.next()
                        assertEquals(2, complete.commandId)
                        assertArrayEquals(byteArrayOf(0), complete.payload)
                        client.answer(complete, byteArrayOf(0))
                        assertNotNull(server.state.value.lastImported)
                        assertFalse(machine.state.value.started)
                        assertNull(journal.read())

                        client.send(2, 0xb0, 8, RemoteWire.startPrint(RemotePrintStart(13, "missing.gcode", md5)))
                        assertArrayEquals(byteArrayOf(200.toByte()), client.next().payload)
                        client.send(3, 0xb0, 8, RemoteWire.startPrint(RemotePrintStart(13, "part.gcode", md5)))
                        assertArrayEquals(byteArrayOf(0), client.next().payload)
                        print.state.first { it.phase == JobPhase.WORKING }
                        assertTrue(machine.state.value.started)
                        assertEquals(1, opens.get())
                        assertEquals(md5, journal.read()!!.identity.originalMd5)

                        client.send(4, 0xac, 0x1a, byteArrayOf(0))
                        readPayload(client.next().payload) { r ->
                            assertEquals(0, r.u8()); assertEquals("part.gcode", r.string())
                            assertEquals(1000L, r.u32()); assertEquals(0L, r.u32())
                        }
                        client.send(5, 0xb0, 8, RemoteWire.startPrint(RemotePrintStart(13, "part.gcode", md5)))
                        assertArrayEquals(byteArrayOf(13), client.next().payload)
                        client.nativeAction(6, JobAction.PAUSE)
                        assertEquals(JobAction.PAUSE.completionCommand, receipts.receive())
                        print.state.first { it.phase == JobPhase.PAUSED }
                        assertTrue(machine.state.value.paused)
                        client.nativeAction(7, JobAction.RESUME)
                        assertEquals(JobAction.RESUME.completionCommand, receipts.receive())
                        print.state.first { it.phase == JobPhase.WORKING }
                        assertFalse(machine.state.value.paused)
                        server.disconnectClient()
                        // The controller has processed the receipt before the client disconnects.
                        val disconnected = try { socket.getInputStream().read() == -1 }
                            catch (_: java.net.SocketException) { true }
                        assertTrue(disconnected)
                        assertFalse(server.state.value.hasClient)
                    }
                }
                assertTrue(print.state.value.connected)
                assertTrue(machine.advance())
                machine.state.first { it.acceptedBatches > 0 }
                assertTrue((machine.state.value.consumedLines ?: 0) > 0)
                assertEquals(1, opens.get())
                withContext(Dispatchers.IO) {
                    Socket(loopback, address.port).use { socket ->
                        socket.soTimeout = 5000
                        val reconnected = Peer(socket)
                        reconnected.send(0, 1, 5, RemoteWire.hello(RemoteHello("test-desktop", "Luban", "integration-token")))
                        server.approvals.respond(server.approvals.request.first { it != null }!!, true)
                        assertArrayEquals(RemoteWire.helloReply(0), reconnected.next().payload)
                        reconnected.nativeAction(1, JobAction.STOP)
                        assertEquals(JobAction.STOP.completionCommand, receipts.receive())
                        print.state.first { it.phase == JobPhase.STOPPED }
                        // A tool change revokes an existing raw controller route, including ordinary queries.
                        fdmMounted.set(false)
                        try {
                            reconnected.queryProduct()
                            reconnected.next()
                            fail("Controller still reachable after FDM head removal")
                        } catch (_: EOFException) {
                            // The bridge closed the client.
                        } catch (_: java.net.SocketException) {
                            // Closing with pending data can reset the socket.
                        }
                        server.state.first { !it.hasClient }
                    }
                }
                assertFalse(machine.state.value.started)
                assertTrue(print.state.value.connected)
            } finally {
                server.stop()
                print.close()
                print.busy.first { !it }
                machine.close()
                service.coroutineContext[Job]!!.cancelAndJoin()
                directory.toFile().deleteRecursively()
            }
        }
    }
}
