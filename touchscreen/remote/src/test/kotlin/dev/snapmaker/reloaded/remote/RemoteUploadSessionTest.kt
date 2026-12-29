package dev.snapmaker.reloaded.remote

import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RemoteUploadSessionTest {
    private fun descriptor(bytes: ByteArray, packages: Int) = RemoteFile("part.gcode", bytes.size.toLong(), packages,
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) })
    private fun access(): Pair<RemoteAuthorization, Any> {
        val access = RemoteAuthorization(object : RemoteTrustStore {
            override fun contains(token: String) = false
            override fun remember(token: String) = Unit
        }, verification = RemoteVerification.EVERY_CONNECTION)
        val connection = Any()
        val request = access.begin(connection, RemoteWire.hello(RemoteHello("desktop", "Luban", "test-token")))
        access.decide((request as RemoteAdmission.ApprovalRequired).approval, true)
        return access to connection
    }

    @Test fun boundedOutOfOrderPullsPublishVerifiedBytesOnceThenRemovePrivateFiles() = runBlocking {
        withTimeout(10000) {
            val (access, connection) = access()
            val owner = RemoteUploadSession(access, connection)
            val parent = Files.createTempDirectory("remote-upload")
            val bytes = ByteArray(23) { it.toByte() }
            val file = descriptor(bytes, bytes.size)
            val gates = List(10) { CompletableDeferred<Unit>() }
            val window = CompletableDeferred<Unit>()
            val requested = ConcurrentHashMap.newKeySet<Int>()
            val inFlight = AtomicInteger()
            val published = AtomicInteger(0)
            try {
                val transfer = async {
                    owner.receive(file, parent.resolve("transfer"), { index, guard ->
                        guard()
                        assertTrue(requested.add(index))
                        val active = inFlight.incrementAndGet()
                        assertTrue(active <= 10)
                        if (active == 10) window.complete(Unit)
                        try {
                            if (index < 10) gates[index].await()
                            RemoteChunkReply(0, RemoteChunk(file.md5, index, byteArrayOf(bytes[index])))
                        } finally { inFlight.decrementAndGet() }
                    }) { verified, guard ->
                        guard(); published.incrementAndGet()
                        assertArrayEquals(bytes, Files.readAllBytes(verified.path))
                        assertEquals(file.md5, verified.md5)
                    }
                }
                window.await()
                assertEquals(10, requested.size)
                assertTrue(runCatching { owner.receive(file, parent.resolve("other"), { _, _ -> error("Unexpected pull") }, { _, _ -> }) }.isFailure)
                assertFalse(Files.exists(parent.resolve("other")))
                gates.reversed().forEach { it.complete(Unit) }
                transfer.await()
                assertEquals(23, requested.size)
                assertEquals(1, published.get())
                assertFalse(Files.exists(parent.resolve("transfer")))
            } finally { parent.toFile().deleteRecursively() }
        }
    }

    @Test fun DisconnectOrCancellationJoinsRequestsAndPreventsPublication() = runBlocking {
        for (cancel in listOf(false, true)) withTimeout(10000) {
            val (access, connection) = access()
            val owner = RemoteUploadSession(access, connection)
            val parent = Files.createTempDirectory("remote-upload-cancel")
            val file = descriptor(byteArrayOf(1), 1)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val published = AtomicBoolean(false)
            try {
                val transfer = async {
                    runCatching { owner.receive(file, parent.resolve("transfer"), { _, guard ->
                        entered.complete(Unit); release.await(); guard()
                        RemoteChunkReply(0, RemoteChunk(file.md5, 0, byteArrayOf(1)))
                    }) { _, _ -> published.set(true) } }
                }
                entered.await()
                if (cancel) transfer.cancel() else access.disconnected(connection)
                release.complete(Unit)
                if (cancel) transfer.join() else assertTrue(transfer.await().isFailure)
                assertFalse(published.get())
                assertFalse(Files.exists(parent.resolve("transfer")))
            } finally { parent.toFile().deleteRecursively() }
        }
    }

    @Test fun invalidContentCannotPublishAndEmptyTransferNeedsNoPull() = runBlocking {
        val (access, connection) = access()
        val owner = RemoteUploadSession(access, connection)
        val parent = Files.createTempDirectory("remote-upload-content")
        val published = AtomicInteger(0)
        try {
            val file = descriptor(byteArrayOf(1), 1)
            assertTrue(runCatching { owner.receive(file, parent.resolve("bad"), { _, guard ->
                guard(); RemoteChunkReply(0, RemoteChunk(file.md5, 0, byteArrayOf(2)))
            }) { _, _ -> published.incrementAndGet() } }.isFailure)
            assertEquals(0, published.get())
            assertFalse(Files.exists(parent.resolve("bad")))
            owner.receive(descriptor(byteArrayOf(), 0), parent.resolve("empty"), { _, _ -> error("No empty-file packages") }) { file, guard ->
                guard(); published.incrementAndGet()
                assertEquals(0L, Files.size(file.path))
            }
            assertEquals(1, published.get())
            assertFalse(Files.exists(parent.resolve("empty")))
        } finally { parent.toFile().deleteRecursively() }
    }
}
