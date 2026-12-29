package dev.snapmaker.reloaded.remote

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import dev.snapmaker.reloaded.protocol.ProtocolException

class RemoteTransferTest {
    private val md5 = "900150983cd24fb0d6963f7d28e17f72"

    @Test fun descriptorAndChunkUseSourceByteLengthsNotCharacterCounts() {
        val file = RemoteFile("é.gcode", 3, 2, md5)
        val bytes = RemoteWire.file(file)
        assertEquals(8, bytes[0].toInt()) // UTF8 filename is 8 bytes, not 7 chars.
        assertEquals(file, RemoteWire.decodeFile(bytes))
        val reply = RemoteWire.chunkReply(0, RemoteChunk(md5, 1, byteArrayOf(0, -1)))
        val decoded = RemoteWire.decodeChunkReply(reply).chunk!!
        assertEquals(1, decoded.index)
        assertArrayEquals(byteArrayOf(0, -1), decoded.bytes)
        assertThrows(ProtocolException::class.java) { RemoteWire.decodeChunkReply(reply.copyOf(reply.size - 1)) }
    }

    @Test fun outOfOrderDuplicatePackagesAssembleOnceAndVerifyActualContent() {
        val parent = Files.createTempDirectory("remote-test")
        val directory = parent.resolve("transfer")
        try {
            RemoteFileReceiver.create(RemoteFile("test.gcode", 3, 2, md5), directory).use { receiver ->
                val last = RemoteChunk(md5, 1, "bc".toByteArray())
                receiver.accept(last); receiver.accept(last)
                assertThrows(IllegalStateException::class.java) { receiver.finish() }
                assertThrows(IllegalArgumentException::class.java) { receiver.accept(last.copy(bytes = "bd".toByteArray())) }
                receiver.accept(RemoteChunk(md5, 0, "a".toByteArray()))
                val file = receiver.finish()
                assertEquals("abc", Files.readString(file.path))
                assertEquals(md5, file.md5)
                assertThrows(IllegalStateException::class.java) { receiver.accept(last) }
            }
            assertFalse(Files.exists(directory))
        } finally { Files.delete(parent) }
    }

    @Test fun wrongHashLengthIdentityAndPathsCannotPublishAFile() {
        val parent = Files.createTempDirectory("remote-test")
        try {
            assertThrows(IllegalArgumentException::class.java) { RemoteFileReceiver.create(RemoteFile("../escape", 3, 1, md5), parent.resolve("bad")) }
            RemoteFileReceiver.create(RemoteFile("test.gcode", 3, 1, md5), parent.resolve("transfer")).use { receiver ->
                assertThrows(IllegalArgumentException::class.java) { receiver.accept(RemoteChunk("0".repeat(32), 0, "abc".toByteArray())) }
                assertThrows(IllegalArgumentException::class.java) { receiver.accept(RemoteChunk(md5, 0, "abcd".toByteArray())) }
                receiver.accept(RemoteChunk(md5, 0, "abd".toByteArray()))
                assertThrows(IllegalStateException::class.java) { receiver.finish() }
                assertFalse(Files.exists(parent.resolve("transfer/verified.gcode")))
            }
        } finally { Files.delete(parent) }
    }
}
