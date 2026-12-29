package dev.snapmaker.reloaded.jobs

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class JobArtifactTest {
    private fun withDirectory(block: (Path) -> Unit) {
        val parent = Files.createTempDirectory("artisan-job-test")
        try { block(parent.resolve("artifact")) } finally {
            Files.walk(parent).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }
    private fun artifact(path: Path, text: String) = JobArtifact.import(ByteArrayInputStream(text.toByteArray()), path, "test.gcode")

    @Test fun artifactReopenChecksWireTypeAgainstImmutableFilename() {
        for ((file, type) in listOf("mill.CNC" to WorkType.CNC, "engrave.nc" to WorkType.LASER, "part.gco" to WorkType.FDM)) {
            withDirectory { path ->
                val job = JobArtifact.import("G1 X1\n".byteInputStream(), path, file)
                assertEquals(type, job.identity.workType)
                assertEquals(job.identity, JobArtifact.open(path).identity)
                java.io.RandomAccessFile(path.resolve("identity.bin").toFile(), "rw").use {
                    it.readUTF()
                    it.writeInt((type.wireValue + 1) % 3)
                }
                assertThrows(IllegalArgumentException::class.java) { JobArtifact.open(path) }
            }
        }
    }

    @Test fun canonicalLinesPreserveIdentityAndAllowDuplicateBackwardAndMidBatchRequests() = withDirectory { path ->
        val original = ";色😀 huge comment\r\nG28 ;home\r\n\nG1 X1".toByteArray(Charsets.UTF_8)
        val job = JobArtifact.import(ByteArrayInputStream(original), path, "test.gcode")
        for ((algorithm, stored) in listOf("MD5" to job.identity.originalMd5, "SHA-256" to job.identity.originalSha256)) {
            val expected = MessageDigest.getInstance(algorithm).digest(original).joinToString("") { "%02x".format(it) }
            assertEquals(expected, stored)
        }
        assertEquals(4L, job.identity.physicalLineCount)
        val first = job.batch(0).content
        assertEquals(";\nG28 ;\n\nG1 X1\n", first.toString(Charsets.UTF_8))
        assertEquals("G28 ;\n\nG1 X1\n", job.batch(1).content.toString(Charsets.UTF_8))
        assertArrayEquals(first, job.batch(0).content)
        assertEquals(";\n", job.batch(0, 3).content.toString(Charsets.UTF_8))
        val eof = job.batch(4)
        assertTrue(eof.isEndOfFile); assertEquals(3L, eof.endLineInclusive)
        assertEquals(job.identity, JobArtifact.open(path).identity)
    }

    @Test fun emptyFileDoesNotInventPhysicalLines() = withDirectory { path ->
        val job = artifact(path, "")
        assertEquals(0L, job.identity.physicalLineCount)
        assertEquals(-1L, job.batch(0).endLineInclusive)
        assertTrue(job.batch(0).isEndOfFile)
    }

    @Test fun finalLfAndLoneCrHaveExactPhysicalLineMeaning() = withDirectory { path ->
        val job = artifact(path, "G28\nG1 X1\r")
        assertEquals(2L, job.identity.physicalLineCount)
        assertEquals("G28\nG1 X1\r\n", job.batch(0).content.toString(Charsets.UTF_8))
    }

    @Test fun strictCapacityAccepts510Bytes() = withDirectory { path ->
        val job = artifact(path, "X".repeat(509))
        assertEquals(510, job.batch(0).content.size)
        assertThrows(IllegalArgumentException::class.java) { job.batch(0, 510) }
    }

    @Test fun oversizedLineFailsDuringImportAndCleansUp() = withDirectory { path ->
        assertThrows(IllegalArgumentException::class.java) { artifact(path, "X".repeat(510)) }
        assertFalse(Files.exists(path))
    }

    @Test fun hugeCommentIsStreamedWithBoundedLineStorage() = withDirectory { path ->
        val source = object : InputStream() {
            var remaining = 4 * 1024 * 1024
            var first = true
            override fun read(): Int = if (first) { first = false; ';'.code } else if (remaining-- > 0) 'A'.code else -1
        }
        val job = JobArtifact.import(source, path, "large.gcode")
        assertEquals(4 * 1024 * 1024 + 1L, job.identity.originalBytes)
        assertArrayEquals(";\n".toByteArray(), job.batch(0).content)
    }

    @Test fun malformedUtf8AndNulAreRejectedEvenInsideComments() {
        for (bytes in listOf(byteArrayOf(';'.code.toByte(), 0xc0.toByte(), 0xaf.toByte()), byteArrayOf(';'.code.toByte(), 0))) {
            withDirectory { path ->
                assertThrows(Exception::class.java) { JobArtifact.import(ByteArrayInputStream(bytes), path, "bad.gcode") }
                assertFalse(Files.exists(path))
            }
        }
    }

    @Test fun everyArtifactConstituentIsValidatedIncludingSameLengthMutation() {
        for (file in listOf("original.gcode", "canonical.gcode", "lines.idx")) withDirectory { path ->
            val job = artifact(path, "G28\n")
            val bytes = Files.readAllBytes(path.resolve(file)); bytes[0] = (bytes[0].toInt() xor 1).toByte()
            Files.write(path.resolve(file), bytes)
            assertThrows(IllegalStateException::class.java) { job.batch(0) }
            assertThrows(IllegalStateException::class.java) { JobArtifact.open(path) }
        }
    }

    @Test fun selectedCanonicalLineDigestDetectsMutationWithPreservedTimestamp() = withDirectory { path ->
        val job = artifact(path, "G28\n")
        val canonical = path.resolve("canonical.gcode")
        val stamp = Files.getLastModifiedTime(canonical)
        Files.write(canonical, "G29\n".toByteArray())
        Files.setLastModifiedTime(canonical, stamp)
        assertThrows(IllegalStateException::class.java) { job.batch(0) }
    }

    @Test fun unicodeExecutableBytesUseUtf8CapacityAndSurrogatePairs() = withDirectory { path ->
        val job = artifact(path, "G1 色😀;comment")
        assertArrayEquals("G1 色😀;\n".toByteArray(Charsets.UTF_8), job.batch(0).content)
    }

    @Test fun relocatedValidIndexEntryCannotServeWrongPhysicalLine() = withDirectory { path ->
        val job = artifact(path, "G28\nG1 X1\n")
        val index = path.resolve("lines.idx")
        val stamp = Files.getLastModifiedTime(index)
        val bytes = Files.readAllBytes(index)
        bytes.copyInto(bytes, 0, 44, 88)
        Files.write(index, bytes)
        Files.setLastModifiedTime(index, stamp)
        assertThrows(IllegalStateException::class.java) { job.batch(0) }
    }

    @Test fun failedSourceClosesAndExistingDirectoryIsNeverRemoved() = withDirectory { path ->
        var closed = false
        val source = object : InputStream() {
            override fun read(): Int = throw java.io.IOException("broken input")
            override fun close() { closed = true }
        }
        assertThrows(java.io.IOException::class.java) { JobArtifact.import(source, path, "test.gcode") }
        assertTrue(closed); assertFalse(Files.exists(path))
        Files.createDirectory(path); Files.writeString(path.resolve("keep"), "mine")
        assertThrows(java.nio.file.FileAlreadyExistsException::class.java) { artifact(path, "G28") }
        assertEquals("mine", Files.readString(path.resolve("keep")))
    }

    @Test fun sourceCloseFailureRemovesCompletedButUnpublishedArtifact() = withDirectory { path ->
        val source = object : ByteArrayInputStream("G28\n".toByteArray()) {
            override fun close() { throw java.io.IOException("close failed") }
        }
        assertThrows(java.io.IOException::class.java) { JobArtifact.import(source, path, "test.gcode") }
        assertFalse(Files.exists(path))
    }

    @Test fun cancellationClosesInputAndDeletesPartialArtifact() = withDirectory { path ->
        var closed = false
        val source = object : ByteArrayInputStream("G28\n".toByteArray()) { override fun close() { closed = true; super.close() } }
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            JobArtifact.import(source, path, "cancel.gcode", checkCancelled = { throw java.util.concurrent.CancellationException() })
        }
        assertTrue(closed); assertFalse(Files.exists(path))
    }
}
