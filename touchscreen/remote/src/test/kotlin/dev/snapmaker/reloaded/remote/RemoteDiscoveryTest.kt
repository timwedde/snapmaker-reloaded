package dev.snapmaker.reloaded.remote

import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RemoteDiscoveryTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private fun DatagramSocket.sendTo(address: InetSocketAddress, body: String) {
        val bytes = body.toByteArray()
        send(DatagramPacket(bytes, bytes.size, address))
    }
    private fun DatagramSocket.reply(): String {
        val packet = DatagramPacket(ByteArray(1024), 1024)
        receive(packet)
        return packet.data.copyOf(packet.length).toString(Charsets.UTF_8)
    }

    @Test fun exactProbesUseCurrentMetadataAndCancellationReleasesTheBoundPort() = runBlocking {
        withTimeout(10000) {
            val lookups = AtomicInteger()
            val bound = CompletableDeferred<InetSocketAddress>()
            val server = launch {
                serveRemoteDiscovery(InetSocketAddress(loopback, 0), {
                    val name = if (lookups.incrementAndGet() == 1) "Artisan" else "Workshop"
                    RemoteAdvertisement(name, "127.0.0.1")
                }) { bound.complete(it) }
            }
            val address = bound.await()
            try {
                withContext(Dispatchers.IO) {
                    DatagramSocket(InetSocketAddress(loopback, 0)).use { client ->
                        client.soTimeout = 5000
                        // The listener must ignore malformed datagrams before consulting the provider.
                        for (invalid in listOf("?", "discover-extra", "DISCOVER")) {
                            assertFalse(RemoteWire.isDiscovery(invalid.toByteArray()))
                            client.sendTo(address, invalid)
                        }
                        client.sendTo(address, "discover")
                        assertEquals("Artisan@127.0.0.1|model:Snapmaker Artisan|SACP:1", client.reply())
                        assertEquals(1, lookups.get())
                        client.sendTo(address, "discover")
                        assertTrue(client.reply().startsWith("Workshop@"))
                    }
                }
            } finally { server.cancelAndJoin() }
            DatagramSocket(null).use { it.reuseAddress = true; it.bind(address); assertEquals(address.port, it.localPort) }
        }
    }

    @Test fun unavailableAdvertisementStaysSilentAndFailedBindDoesNotAffectTheExistingListener() = runBlocking {
        withTimeout(10000) {
            val metadata = AtomicReference<RemoteAdvertisement?>(null)
            val bound = CompletableDeferred<InetSocketAddress>()
            val skipped = CompletableDeferred<Unit>()
            val server = launch {
                serveRemoteDiscovery(InetSocketAddress(loopback, 0), {
                    metadata.get().also { if (it == null) skipped.complete(Unit) }
                }) { bound.complete(it) }
            }
            val address = bound.await()
            try {
                assertTrue(runCatching { serveRemoteDiscovery(address, metadata::get) }.exceptionOrNull() is BindException)
                withContext(Dispatchers.IO) {
                    DatagramSocket(InetSocketAddress(loopback, 0)).use { client ->
                        client.sendTo(address, "discover")
                        skipped.await()
                        metadata.set(RemoteAdvertisement("Ready", "127.0.0.1"))
                        client.soTimeout = 5000
                        client.sendTo(address, "discover")
                        assertTrue(client.reply().startsWith("Ready@"))
                    }
                }
            } finally { server.cancelAndJoin() }
        }
    }
}
