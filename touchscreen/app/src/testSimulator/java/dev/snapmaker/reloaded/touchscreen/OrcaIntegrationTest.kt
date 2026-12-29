package dev.snapmaker.reloaded.touchscreen

import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.remote.RemoteSettings
import dev.snapmaker.reloaded.simulator.SimulatedJobController
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import dev.snapmaker.reloaded.touchscreen.remote.*
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = ArtisanApplication::class)
class OrcaIntegrationTest {
    @Test fun uploadThenStartOverHttp() = runBlocking {
        withTimeout(30000) {
            val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
            val dir = Files.createTempDirectory("orca-test")
            val service = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val machine = SimulatedJobController(subscriptionScope = service.reportScope())
            val library = app.filesDir.toPath().resolve("jobs")
            val journal = JobRunJournal(dir.resolve("journal"))
            val owner = PrintOwner(service, journal, RecoveryIntentStore(dir.resolve("intent")),
                { ControllerLease.owned(service, { machine }) }, library, foreground = {})
            val server = RemoteServerOwner(app, service, InetSocketAddress("127.0.0.1", 0), {})
            try {
                owner.busy.first { !it }
                val backend = RetainedRemotePrint(owner, RemotePrintFiles(library)) { 13 }
                server.start(print = backend, orcaPort = 0)
                val state = server.state.first { it.orcaPort != null || it.error != null }
                check(state.error == null) { state.error!! }
                fun request(path: String, data: String? = null): Int {
                    val http = URI("http://127.0.0.1:${state.orcaPort}$path").toURL().openConnection() as HttpURLConnection
                    http.readTimeout = 5000
                    try {
                        if (data != null) {
                            http.doOutput = true
                            http.setRequestProperty("Content-Type", "multipart/form-data; boundary=TEST")
                            http.outputStream.use { it.write(data.toByteArray()) }
                        }
                        return http.responseCode
                    } finally { http.disconnect() }
                }
                val code = "G1 X1\n".repeat(5000)
                fun send(flag: String, name: String = "test print.gcode", body: String = code) =
                    request("/api/files/local", "--TEST\r\nContent-Disposition: form-data; name=\"select\"\r\n\r\ntrue\r\n" +
                        "--TEST\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$name\"\r\n\r\n$body\r\n" +
                        "--TEST\r\nContent-Disposition: form-data; name=\"print\"\r\n\r\n$flag\r\n--TEST--\r\n")
                assertEquals(200, request("/api/version"))
                assertEquals(200, request("/"))
                assertEquals(400, send("true", "../bad.gcode"))
                assertEquals(400, send("true", "laser.nc"))
                assertEquals(400, send("true", body = ""))
                assertEquals(400, send("maybe"))
                assertNull(server.state.value.lastImported)
                assertEquals(200, send("false"))
                val first = server.state.value.lastImported!!
                assertEquals(code, Files.readString(first.directory.resolve("original.gcode")))
                assertFalse(machine.state.value.started)
                server.configure(RemoteSettings(enabled = false))
                assertEquals(403, request("/api/version"))
                assertEquals(403, send("true"))
                server.configure(RemoteSettings())
                assertEquals(200, send("true", body = code + "G1 X2\n"))
                owner.state.first { it.phase == JobPhase.WORKING }
                assertTrue(machine.state.value.started)
                assertNotEquals(first.identity, journal.read()!!.identity)
                assertEquals(server.state.value.lastImported!!.identity, journal.read()!!.identity)
                assertEquals(503, send("true"))
            } finally {
                server.stop()
                owner.close()
                owner.busy.first { !it }
                machine.close()
                service.coroutineContext[Job]!!.cancelAndJoin()
                dir.toFile().deleteRecursively()
            }
        }
    }
}
