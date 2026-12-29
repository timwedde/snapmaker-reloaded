package dev.snapmaker.reloaded.touchscreen

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.remote.*
import dev.snapmaker.reloaded.touchscreen.remote.RemoteServerOwner
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RemoteServerOwnerTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private fun Socket.hello() {
        soTimeout = 2000
        getOutputStream().write(SacpCodec.encode(SacpFrame(2, 0, 0, 0, 1, 5,
            RemoteWire.hello(RemoteHello("desktop", "Luban", "test")))))
    }
    private fun Socket.assertDisconnected() {
        // Closing with pending ACKs is reported as a TCP reset on some hosts.
        try { assertEquals(-1, getInputStream().read()) }
        catch (_: SocketException) { }
    }

    private fun Socket.reply(): SacpFrame {
        val decoder = SacpStreamDecoder()
        val buffer = ByteArray(128)
        while (true) {
            val count = getInputStream().read(buffer)
            check(count > 0)
            decoder.feed(buffer.copyOf(count)).firstOrNull()?.let { return it }
        }
    }

    @Test fun disabledSettingsKeepAuthorizedClientAndSafeModeButRefuseNewClients() = runBlocking {
        withTimeout(10000) {
            val app = ApplicationProvider.getApplicationContext<Application>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val foreground = CopyOnWriteArrayList<Boolean>()
            val owner = RemoteServerOwner(app, scope, InetSocketAddress(loopback, 0), { foreground.add(it) })
            try {
                assertNull(owner.state.value.address)
                assertTrue(foreground.isEmpty())
                val address = owner.start()
                val configured = RemoteSettings(false, RemoteVerification.EVERY_CONNECTION, false)
                withContext(Dispatchers.IO) {
                    Socket(loopback, address.port).use { first ->
                        first.hello()
                        val prompt = owner.approvals.request.first { it != null }!!
                        owner.approvals.respond(prompt, true)
                        assertArrayEquals(RemoteWire.helloReply(0), first.reply().payload)
                        owner.state.first { it.client != null }
                        assertTrue(owner.state.value.safeMode)
                        // Cancel after the settings transaction starts, before its caller resumes.
                        launch(start = CoroutineStart.UNDISPATCHED) { owner.configure(configured) }.cancelAndJoin()
                        assertEquals(configured, owner.state.value.settings)
                        assertNull(owner.approvals.request.value)
                        assertTrue(owner.state.value.hasClient)
                        assertTrue(owner.state.value.safeMode)
                        owner.disconnectClient()
                        assertFalse(owner.state.value.hasClient)
                        first.assertDisconnected()
                    }
                    Socket(loopback, address.port).use { second ->
                        second.hello()
                        assertArrayEquals(RemoteWire.helloReply(201), second.reply().payload)
                    }
                }
                assertEquals(address, owner.state.value.address)
                assertEquals(configured, RemoteSettingsStore(app.filesDir.toPath().resolve("remote/settings")).read())
                owner.stop()
                assertEquals(listOf(true, false), foreground)
                assertNull(owner.state.value.address)
            } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
        }
    }

    @Test fun approvedIdentityAndRememberedTrustSurviveClientDisconnect() = runBlocking {
        withTimeout(10000) {
            val app = ApplicationProvider.getApplicationContext<Application>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val owner = RemoteServerOwner(app, scope, InetSocketAddress(loopback, 0), {})
            try {
                val address = owner.start()
                withContext(Dispatchers.IO) {
                    repeat(2) { attempt -> Socket(loopback, address.port).use { peer ->
                        peer.hello()
                        if (attempt == 0) {
                            val prompt = owner.approvals.request.first { it != null }!!
                            owner.approvals.respond(prompt, true)
                        }
                        assertArrayEquals(RemoteWire.helloReply(0), peer.reply().payload)
                        owner.state.first { it.client != null }
                        assertEquals(RemoteClientName("desktop", "Luban"), owner.state.value.client)
                        assertNull(owner.approvals.request.value)
                        owner.disconnectClient()
                        assertFalse(owner.state.value.hasClient)
                        assertNull(owner.state.value.client)
                        peer.assertDisconnected()
                    } }
                }
            } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
        }
    }

    @Test fun failedBindReleasesForegroundAndScopeCancellationJoinsTheReplacementListener() = runBlocking {
        withTimeout(10000) {
            val app = ApplicationProvider.getApplicationContext<Application>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val foreground = CopyOnWriteArrayList<Boolean>()
            val occupied = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(loopback, 0), 1)
            }
            val address = InetSocketAddress(loopback, occupied.localPort)
            val owner = RemoteServerOwner(app, scope, address, { foreground.add(it) })
            try {
                assertTrue(runCatching { owner.start() }.isFailure)
                assertNull(owner.state.value.address)
                assertNotNull(owner.state.value.error)
                assertEquals(listOf(true, false), foreground)
                occupied.close()
                assertEquals(address, owner.start())
                scope.coroutineContext[Job]!!.cancelAndJoin()
                assertNull(owner.state.value.address)
                assertEquals(listOf(true, false, true, false), foreground)
                ServerSocket().use {
                    it.reuseAddress = true
                    it.bind(address)
                }
            } finally { occupied.close(); scope.coroutineContext[Job]!!.cancelAndJoin() }
        }
    }

    @Test fun corruptSettingsCannotBindOrAcquireForeground() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val file = app.filesDir.toPath().resolve("remote/settings")
        Files.createDirectories(file.parent)
        Files.write(file, byteArrayOf(1, 8, 1))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val foreground = CopyOnWriteArrayList<Boolean>()
        val owner = RemoteServerOwner(app, scope, InetSocketAddress(loopback, 0), { foreground.add(it) })
        try {
            assertTrue(runCatching { owner.start() }.isFailure)
            assertTrue(foreground.isEmpty())
            assertNull(owner.state.value.address)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }
}
