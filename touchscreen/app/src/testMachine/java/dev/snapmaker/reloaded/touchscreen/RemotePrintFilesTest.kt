package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.remote.RemotePrintStart
import dev.snapmaker.reloaded.touchscreen.jobs.JobImporter
import dev.snapmaker.reloaded.touchscreen.remote.RemotePrintFiles
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class RemotePrintFilesTest {
    @Test fun resolvesPublishedContentByNameAndHashAndRevalidatesSelectedBytes() {
        val root = Files.createTempDirectory("remote-print-files")
        try {
            val importer = JobImporter(root)
            val first = importer.import("part.gcode", { "G1 X1\n".byteInputStream() })
            val second = importer.import("part.gcode", { "G1 X2\n".byteInputStream() })
            val duplicate = importer.import("part.gcode", { "G1 X1\n".byteInputStream() })
            val privateArtifact = JobArtifact.import("G1 X3\n".byteInputStream(), root.resolve(".xy-private"), "private.gcode")
            Files.createDirectories(root.resolve("unreadable"))
            Files.write(root.resolve("unreadable/identity.bin"), byteArrayOf(1))
            val files = RemotePrintFiles(root)
            for (name in listOf("mill.cnc", "cut.nc")) {
                val local = importer.import(name, { "G1 X1\n".byteInputStream() })
                assertNull(files.resolve(RemotePrintStart(0, name, local.identity.originalMd5)))
            }
            val request = RemotePrintStart(0, "part.gcode", second.identity.originalMd5.uppercase())
            assertEquals(second.directory, files.resolve(request)!!.directory)
            for (head in listOf(1, 2, 15, 20)) assertNull(files.resolve(request.copy(headType = head)))
            assertEquals(listOf(first.directory, duplicate.directory).sorted().first(),
                files.resolve(request.copy(md5 = first.identity.originalMd5))!!.directory)
            assertNull(files.resolve(request.copy(md5 = "0".repeat(32))))
            assertNull(files.resolve(RemotePrintStart(0, "private.gcode", privateArtifact.identity.originalMd5)))
            Files.write(second.directory.resolve("original.gcode"), "G1 X9\n".toByteArray())
            assertThrows(IllegalStateException::class.java) { files.resolve(request) }
        } finally { root.toFile().deleteRecursively() }
    }
}
