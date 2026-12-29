package dev.snapmaker.reloaded.remote

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import kotlinx.coroutines.*

data class RemoteAdvertisement(val machineName: String, val ipv4: String, val modelName: String = "Artisan")

/** Explicitly bound stock UDP discovery. Cancellation closes and joins the listener.
 * The provider reads current metadata; null suppresses replies while it is unavailable.
 * This does not start a TCP/HTTP server or advertise an endpoint's readiness on its behalf.
 */
suspend fun serveRemoteDiscovery(bind: InetSocketAddress, advertisement: () -> RemoteAdvertisement?,
    onBound: (InetSocketAddress) -> Unit = {}) = withContext(Dispatchers.IO) {
    require(bind.address is Inet4Address) { "Stock discovery requires a resolved IPv4 bind address" }
    DatagramSocket(null).use { socket ->
        coroutineScope {
            // Default dispatcher remains available when receive blocks an I/O worker.
            val closer = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { socket.close() }
            }
            try {
                try { socket.bind(bind) }
                catch (failure: java.net.BindException) {
                    throw java.net.BindException("UDP discovery port ${bind.port}: ${failure.message}").apply { initCause(failure) }
                }
                onBound(socket.localSocketAddress as InetSocketAddress)
                // One extra byte distinguishes an exact probe from a truncated longer prefix.
                val buffer = ByteArray(9)
                val packet = DatagramPacket(buffer, buffer.size)
                while (true) {
                    ensureActive()
                    packet.length = buffer.size // receive changes length, including after short probes.
                    socket.receive(packet)
                    ensureActive()
                    if (!RemoteWire.isDiscovery(buffer, packet.length)) continue
                    val current = advertisement() ?: continue
                    val reply = RemoteWire.discoveryReply(current.machineName, current.ipv4, current.modelName)
                    ensureActive()
                    socket.send(DatagramPacket(reply, reply.size, packet.socketAddress))
                }
            } catch (failure: Exception) {
                ensureActive()
                throw failure
            } finally {
                socket.close()
                withContext(NonCancellable) { closer.cancelAndJoin() }
            }
        }
    }
}
