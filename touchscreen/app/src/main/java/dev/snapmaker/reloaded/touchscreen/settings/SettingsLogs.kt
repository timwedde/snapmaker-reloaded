package dev.snapmaker.reloaded.touchscreen.settings

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The rest of cacheDir includes in-flight Luban uploads. Never traverse it or the job store. */
internal class SettingsLogs(cache: Path) {
    private val directory = cache.resolve("settings-logs")

    private val streams = listOf("SC", "FW")
    private val history = streams.flatMap { listOf("$it.log.1", "$it.log") }

    @Synchronized
    fun record(screen: String, controller: String) {
        Files.createDirectories(directory)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return
        for ((name, value) in streams.zip(listOf(screen, controller))) {
            val file = directory.resolve("$name.log")
            val bytes = (value.take(16_384) + "\n").toByteArray()
            if (Files.exists(file, NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) continue
                if (Files.size(file) + bytes.size > 512 * 1024) {
                    Files.move(file, directory.resolve("$name.log.1"), REPLACE_EXISTING)
                }
            }
            Files.write(file, bytes, CREATE, APPEND, NOFOLLOW_LINKS)
        }
    }

    @Synchronized
    fun clear(): Int {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return 0
        return Files.newDirectoryStream(directory).use { files ->
            files.count {
                val name = it.fileName.toString()
                (name in history || name.startsWith("artisan-") && name.endsWith(".zip")) &&
                    Files.isRegularFile(it, NOFOLLOW_LINKS) && Files.deleteIfExists(it)
            }
        }
    }

    @Synchronized
    fun export(root: Path, screen: String, controller: String): String {
        Files.createDirectories(directory)
        check(Files.isDirectory(directory, NOFOLLOW_LINKS))
        val archive = Files.createTempFile(directory, "artisan-", ".zip")
        try {
            ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
                for (name in history) {
                    val file = directory.resolve(name)
                    if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) continue
                    zip.putNextEntry(ZipEntry("history/$name"))
                    Files.newInputStream(file, NOFOLLOW_LINKS).use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                for ((name, log) in listOf("SC.log" to screen, "FW.log" to controller)) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(log.toByteArray())
                    zip.closeEntry()
                }
            }
            // Copy via a newly created file. An existing USB file is never replaced.
            val partial = Files.createTempFile(root, ".artisan-", ".part")
            try {
                Files.newOutputStream(partial).use { Files.copy(archive, it) }
                Files.move(partial, root.resolve(archive.fileName))
            } finally {
                Files.deleteIfExists(partial)
            }
            return archive.fileName.toString()
        } finally {
            Files.deleteIfExists(archive)
        }
    }
}
