package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.protocol.*
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RemoteFileServerTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private fun auth() = RemoteAuthorization(object : RemoteTrustStore {
        override fun contains(token: String) = false
        override fun remember(token: String) = Unit
    })
    private fun Socket.hello() {
        soTimeout = 5000
        getOutputStream().write(SacpCodec.encode(SacpFrame(2, 0, 0, 0, 1, 5,
            RemoteWire.hello(RemoteHello("desktop", "Luban", "test")))))
    }

    @Test fun protocolProbeEofReleasesTheSlotWithoutApprovalOrBackendWork() = runBlocking {
        withTimeout(10000) {
            val root = Files.createTempDirectory("remote-probe")
            val ready = CompletableDeferred<InetSocketAddress>()
            val probeClosed = CompletableDeferred<Unit>()
            val approvals = AtomicInteger(0)
            val server = launch {
                serveRemoteFileServer(InetSocketAddress(loopback, 0), auth(), root,
                    { approvals.incrementAndGet(); false }, { _, _ -> fail("Unexpected publication") },
                    { ready.complete(it) }, onClientClosed = { _, _ -> probeClosed.complete(Unit) })
            }
            try {
                val address = ready.await()
                withContext(Dispatchers.IO) {
                    Socket(loopback, address.port).close()
                    probeClosed.await()
                    assertEquals(0, approvals.get())
                    Socket(loopback, address.port).use { next ->
                        next.hello()
                        val decoder = SacpStreamDecoder()
                        val bytes = ByteArray(128)
                        var replies = emptyList<SacpFrame>()
                        while (replies.isEmpty()) {
                            val count = next.getInputStream().read(bytes)
                            check(count > 0)
                            replies = decoder.feed(bytes.copyOf(count))
                        }
                        assertArrayEquals(RemoteWire.helloReply(200), replies.single().payload)
                    }
                    assertEquals(1, approvals.get())
                }
            } finally { server.cancelAndJoin(); root.toFile().deleteRecursively() }
        }
    }

    @Test fun metadataBackendIsWiredThroughListenerAndRequiresAnAuthorizedWellFormedRequest() = runBlocking {
        withTimeout(10000) {
            val root = Files.createTempDirectory("remote-metadata")
            val ready = CompletableDeferred<InetSocketAddress>()
            val closed = CompletableDeferred<Unit>()
            val queries = AtomicInteger(0)
            val metadata = RemotePrintMetadata("é.gcode", 0xffffffffL, 2345)
            val backend = object : RemotePrintActions {
                override suspend fun metadata(): RemotePrintMetadata { queries.incrementAndGet(); return metadata }
                override suspend fun start(request: RemotePrintStart, beforeSend: () -> Unit): Int = error("Unexpected Start")
                override suspend fun resume(beforeSend: () -> Unit): Int = error("Unexpected Resume")
            }
            val server = launch {
                serveRemoteFileServer(InetSocketAddress(loopback, 0), auth(), root,
                    { true }, { _, _ -> fail("Unexpected publication") }, { ready.complete(it) },
                    onClientClosed = { _, _ -> closed.complete(Unit) }, print = backend)
            }
            fun Socket.send(sequence: Int, body: ByteArray) {
                getOutputStream().write(SacpCodec.encode(SacpFrame(2, 0, 0, sequence, 0xac, 0x1a, body)))
            }
            fun Socket.reply(): SacpFrame {
                val decoder = SacpStreamDecoder()
                val bytes = ByteArray(128)
                while (true) {
                    val count = getInputStream().read(bytes)
                    check(count > 0)
                    decoder.feed(bytes.copyOf(count)).firstOrNull()?.let { return it }
                }
            }
            try {
                val address = ready.await()
                withContext(Dispatchers.IO) {
                    Socket(loopback, address.port).use { denied ->
                        denied.soTimeout = 5000
                        denied.send(0, byteArrayOf(0))
                        assertEquals(-1, denied.getInputStream().read())
                    }
                    closed.await()
                    assertEquals(0, queries.get())
                    Socket(loopback, address.port).use { client ->
                        client.hello(); assertArrayEquals(RemoteWire.helloReply(0), client.reply().payload)
                        listOf(byteArrayOf(), byteArrayOf(1), byteArrayOf(0, 0)).forEachIndexed { index, body ->
                            client.send(index + 1, body)
                            assertArrayEquals(byteArrayOf(6), client.reply().payload)
                            assertEquals(0, queries.get())
                        }
                        client.send(4, byteArrayOf(0))
                        val response = client.reply()
                        assertEquals(4, response.sequence)
                        // Check the actual Luban parser's StringProp + uint32 layout independently.
                        readPayload(response.payload) { r ->
                            assertEquals(0, r.u8()); assertEquals("é.gcode", r.string())
                            assertEquals(0xffffffffL, r.u32()); assertEquals(2345L, r.u32())
                        }
                        assertEquals(1, queries.get())
                    }
                }
            } finally { server.cancelAndJoin(); root.toFile().deleteRecursively() }
        }
    }

    @Test fun pendingClientExcludesCompetitorsAndShutdownJoinsApprovalAndReleasesPort() = runBlocking {
        withTimeout(10000) {
            val root = Files.createTempDirectory("remote-server")
            val ready = CompletableDeferred<InetSocketAddress>()
            val asked = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val access = auth()
            val server = launch {
                serveRemoteFileServer(InetSocketAddress(loopback, 0), access, root, {
                    asked.complete(Unit)
                    try { awaitCancellation() } finally { cancelled.complete(Unit) }
                }, { _, _ -> fail("Unexpected publication") }, { ready.complete(it) })
            }
            val address = ready.await()
            try {
                withContext(Dispatchers.IO) {
                    Socket(loopback, address.port).use { first ->
                        first.hello(); asked.await()
                        Socket(loopback, address.port).use { second ->
                            second.soTimeout = 5000
                            assertEquals(-1, second.getInputStream().read())
                        }
                        server.cancelAndJoin()
                        assertTrue(cancelled.isCompleted)
                        assertEquals(-1, first.getInputStream().read())
                    }
                    ServerSocket().use { it.reuseAddress = true; it.bind(address) }
                }
                val next = Any()
                assertTrue(access.begin(next, RemoteWire.hello(RemoteHello("next", "Luban", "next"))) is RemoteAdmission.ApprovalRequired)
                access.disconnected(next)
            } finally { server.cancelAndJoin(); root.toFile().deleteRecursively() }
        }
    }

    @Test fun aFailedClientDoesNotTakeDownTheListener() = runBlocking {
        withTimeout(10000) {
            val root = Files.createTempDirectory("remote-server-failure")
            val ready = CompletableDeferred<InetSocketAddress>()
            val failed = CompletableDeferred<Unit>()
            val approved = CompletableDeferred<Unit>()
            val server = launch {
                serveRemoteFileServer(InetSocketAddress(loopback, 0), auth(), root,
                    { approved.complete(Unit); false }, { _, _ -> fail("Unexpected publication") },
                    { ready.complete(it) }, onClientClosed = { _, error -> if (error != null) failed.complete(Unit) })
            }
            val address = ready.await()
            try {
                withContext(Dispatchers.IO) {
                    Socket(loopback, address.port).use { first ->
                        first.getOutputStream().write(SacpCodec.encode(SacpFrame(2, 0, 0, 0, 99, 99, byteArrayOf())))
                        failed.await()
                    }
                    Socket(loopback, address.port).use { next ->
                        next.hello()
                        val decoder = SacpStreamDecoder()
                        val bytes = ByteArray(128)
                        var replies = emptyList<SacpFrame>()
                        while (replies.isEmpty()) {
                            val count = next.getInputStream().read(bytes)
                            check(count > 0)
                            replies = decoder.feed(bytes.copyOf(count))
                        }
                        assertArrayEquals(RemoteWire.helloReply(200), replies.single().payload)
                    }
                    assertTrue(approved.isCompleted)
                }
            } finally { server.cancelAndJoin(); root.toFile().deleteRecursively() }
        }
    }
}
