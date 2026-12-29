package dev.snapmaker.reloaded.touchscreen

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.remote.*
import dev.snapmaker.reloaded.touchscreen.jobs.JobImporter
import dev.snapmaker.reloaded.touchscreen.remote.RemoteApprovalBroker
import dev.snapmaker.reloaded.touchscreen.remote.RemoteJobPublisher
import dev.snapmaker.reloaded.touchscreen.remote.RemotePrintFiles
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RemoteAdaptersTest {
    @Test fun importRemainsHiddenUntilValidatedAndCancellationRemovesOnlyItsStage() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = app.filesDir.toPath().resolve("jobs")
        val abandoned = Files.createDirectories(root.resolve(".import-abandoned"))
        Files.write(abandoned.resolve("partial"), byteArrayOf(1))
        val calibration = Files.createDirectories(root.resolve(".xy-preserved"))
        Files.write(calibration.resolve("retained"), byteArrayOf(2))
        val importer = JobImporter(root)
        val original = "G1 X1\n".toByteArray()
        val stored = importer.import("local.gcode", { original.inputStream() }, {
            if (Files.exists(root)) Files.list(root).use { paths -> assertTrue(paths.allMatch { it.fileName.toString().startsWith(".") }) }
        })
        JobArtifact.open(stored.directory).validateIdentity()
        assertFalse(Files.exists(abandoned))
        assertArrayEquals(byteArrayOf(2), Files.readAllBytes(calibration.resolve("retained")))
        var cancelled = false
        assertTrue(runCatching { importer.import("cancelled.gcode", { original.inputStream() }, {
            if (cancelled) throw CancellationException()
        }, validate = { cancelled = true }) }.isFailure)
        Files.list(root).use { assertEquals(setOf(stored.directory, calibration), it.iterator().asSequence().toSet()) }
        JobArtifact.open(stored.directory).validateIdentity()
    }

    @Test fun remotePublicationRechecksVerifiedContentAndSurvivesTransferCleanup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = app.filesDir.toPath().resolve("jobs")
        val parent = Files.createTempDirectory("verified-remote")
        val bytes = "G1 X2\n".toByteArray()
        val md5 = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val publisher = RemoteJobPublisher(app)
        try {
            for (name in listOf("mill.cnc", "cut.nc")) {
                RemoteFileReceiver.create(RemoteFile(name, bytes.size.toLong(), 1, md5), parent.resolve("transfer")).use { receiver ->
                    receiver.accept(RemoteChunk(md5, 0, bytes))
                    val verified = receiver.finish()
                    val job = publisher.publish(verified) {}
                    val head = if (name == "mill.cnc") 15 else 20
                    assertEquals(job.directory, RemotePrintFiles(root).resolve(RemotePrintStart(head, name, md5))!!.directory)
                    assertNull(RemotePrintFiles(root).resolve(RemotePrintStart(if (head == 15) 20 else 15, name, md5)))
                }
            }
            val stored = RemoteFileReceiver.create(RemoteFile("remote.gcode", bytes.size.toLong(), 1, md5), parent.resolve("transfer")).use { receiver ->
                receiver.accept(RemoteChunk(md5, 0, bytes))
                val verified = receiver.finish()
                Files.write(verified.path, "changed".toByteArray())
                assertTrue(runCatching { publisher.publish(verified) {} }.isFailure)
                Files.list(root).use { assertEquals(2L, it.count()) }
                Files.write(verified.path, bytes)
                publisher.publish(verified) {}
            }
            assertFalse(Files.exists(parent.resolve("transfer")))
            assertEquals("remote.gcode", JobArtifact.open(stored.directory).identity.fileName)
            assertArrayEquals(bytes, Files.readAllBytes(stored.directory.resolve("original.gcode")))
            assertEquals(stored.directory,
                RemotePrintFiles(root).resolve(RemotePrintStart(0, "remote.gcode", md5))!!.directory)
            assertEquals(stored.directory,
                RemotePrintFiles(root).resolve(RemotePrintStart(0, "remote.gcode", md5.uppercase()))!!.directory)
            Files.write(stored.directory.resolve("original.gcode"), "G1 X9\n".toByteArray())
            assertThrows(IllegalStateException::class.java) {
                RemotePrintFiles(root).resolve(RemotePrintStart(0, "remote.gcode", md5))
            }
        } finally { parent.toFile().deleteRecursively() }
    }

    @Test fun cancelledApprovalCannotResolveTheNextClientsPrompt() = runBlocking {
        val broker = RemoteApprovalBroker()
        val first = async { broker.approve(RemoteClientName("one", "Luban")) }
        val retired = broker.request.first { it != null }!!
        first.cancelAndJoin()
        assertNull(broker.request.value)
        val second = async { broker.approve(RemoteClientName("two", "Luban")) }
        val current = broker.request.first { it != null }!!
        broker.respond(retired, true)
        assertFalse(second.isCompleted)
        broker.respond(current, false)
        assertFalse(second.await())
        assertNull(broker.request.value)
    }
}
