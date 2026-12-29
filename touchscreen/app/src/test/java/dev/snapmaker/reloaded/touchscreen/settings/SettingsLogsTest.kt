package dev.snapmaker.reloaded.touchscreen.settings

import java.nio.file.Files
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsLogsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun cleanupOnlyRemovesExportArchivesAndDoesNotFollowLinks() {
        val root = folder.root.toPath()
        val cache = Files.createDirectory(root.resolve("cache"))
        val logs = Files.createDirectory(cache.resolve("settings-logs"))
        val job = Files.createFile(root.resolve("recovery"))
        val upload = Files.createFile(Files.createDirectory(cache.resolve("remote-uploads")).resolve("artisan-upload.zip"))
        val other = Files.createFile(logs.resolve("unrelated.zip"))
        val link = Files.createSymbolicLink(logs.resolve("artisan-link.zip"), job)
        val stale = Files.createFile(logs.resolve("artisan-stale.zip"))
        assertEquals(1, SettingsLogs(cache).clear())
        assertFalse(Files.exists(stale))
        listOf(job, upload, other, link).forEach { assertTrue(Files.exists(it)) }
    }

    @Test fun boundedHistorySurvivesReopeningAndIsClearedWithoutChangingUsb() {
        val cache = folder.newFolder().toPath()
        val usb = folder.newFolder().toPath()
        val logs = SettingsLogs(cache)
        val block = "x".repeat(16000)
        repeat(70) { logs.record("screen-$it $block", "controller-$it $block") }
        val reopened = SettingsLogs(cache)
        val archive = usb.resolve(reopened.export(usb, "now", "idle"))
        assertEquals(4, reopened.clear())
        ZipFile(archive.toFile()).use { zip ->
            for ((stream, prefix) in listOf("SC" to "screen", "FW" to "controller")) {
                fun read(suffix: String) = zip.getInputStream(zip.getEntry("history/$stream.log$suffix")).bufferedReader().use { it.readText() }
                val older = read(".1")
                assertFalse(older.contains("$prefix-0 "))
                assertTrue(older.contains("$prefix-50 "))
                assertTrue(read("").contains("$prefix-69 "))
            }
        }
        assertEquals(0, reopened.clear())
    }

    @Test fun exportsSeparateLogsAndRemovesTemporaryCopiesEvenWhenUsbFails() {
        val cache = folder.newFolder().toPath()
        val usb = folder.newFolder().toPath()
        val logs = SettingsLogs(cache)
        val name = logs.export(usb, "screen", "controller")
        ZipFile(usb.resolve(name).toFile()).use { zip ->
            assertEquals(2, zip.size())
            assertEquals("screen", zip.getInputStream(zip.getEntry("SC.log")).bufferedReader().readText())
            assertEquals("controller", zip.getInputStream(zip.getEntry("FW.log")).bufferedReader().readText())
        }
        assertTrue(runCatching { logs.export(usb.resolve("missing"), "", "") }.isFailure)
        assertEquals(0, logs.clear())
        assertEquals(listOf(name), usb.toFile().list()!!.toList())
    }
}
