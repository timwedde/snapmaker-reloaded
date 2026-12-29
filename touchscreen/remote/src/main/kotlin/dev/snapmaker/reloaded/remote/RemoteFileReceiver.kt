package dev.snapmaker.reloaded.remote

import java.io.Closeable
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

data class VerifiedRemoteFile(val path: Path, val fileName: String, val length: Long, val md5: String, val sha256: String)

/** A single offline transfer. Stage files are private and removed on close, including after finish.
 * Consume/import the verified result before closing. No network, retries, callbacks or machine API.
 */
class RemoteFileReceiver private constructor(val descriptor: RemoteFile, private val directory: Path,
    private val spool: RandomAccessFile) : Closeable {
    // Wire package count is uint16; only offsets/lengths are retained, never all package bytes.
    private val offsets = LongArray(descriptor.packages) { -1L }
    private val lengths = IntArray(descriptor.packages)
    private var received = 0L
    private var count = 0
    private var nextExpectedIndex = 0
    private var inOrder = true
    private var spoolClosed = false
    private var closed = false
    private var finished = false

    @Synchronized
    fun accept(chunk: RemoteChunk) {
        check(!closed && !finished)
        require(chunk.md5 == descriptor.md5) { "Transfer identity mismatch" }
        require(chunk.index in offsets.indices && chunk.bytes.isNotEmpty() && chunk.bytes.size <= 65535) { "Invalid package" }
        val index = chunk.index
        if (offsets[index] >= 0) {
            require(lengths[index] == chunk.bytes.size) { "Duplicate package length changed" }
            spool.seek(offsets[index])
            val original = ByteArray(lengths[index]).also(spool::readFully)
            require(original.contentEquals(chunk.bytes)) { "Duplicate package contents changed" }
            return
        }
        require(chunk.bytes.size <= descriptor.length - received) { "Transfer exceeds declared file length" }
        if (index == nextExpectedIndex) nextExpectedIndex++ else inOrder = false
        spool.seek(spool.length())
        offsets[index] = spool.filePointer
        spool.write(chunk.bytes)
        lengths[index] = chunk.bytes.size
        received += chunk.bytes.size
        count++
    }

    @Synchronized
    fun finish(checkCancelled: () -> Unit = {}): VerifiedRemoteFile {
        check(!closed && !finished)
        check(count == descriptor.packages && received == descriptor.length) { "Transfer incomplete" }
        val output = directory.resolve("verified.gcode")
        val md5 = MessageDigest.getInstance("MD5")
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(IO_BUFFER_SIZE)
        try {
            if (inOrder && offsets.isNotEmpty()) {
                spool.seek(0)
                var remaining = received
                while (remaining > 0) {
                    checkCancelled()
                    val size = minOf(remaining, buffer.size.toLong()).toInt()
                    spool.readFully(buffer, 0, size)
                    md5.update(buffer, 0, size); sha.update(buffer, 0, size)
                    remaining -= size
                }
                val actual = toHex(md5.digest())
                check(actual.equals(descriptor.md5, ignoreCase = true)) { "Received file MD5 does not match declaration" }
                spool.close()
                spoolClosed = true
                Files.move(directory.resolve("packages.bin"), output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                finished = true
                return VerifiedRemoteFile(output, descriptor.fileName, received, actual, toHex(sha.digest()))
            } else {
                Files.newOutputStream(output, java.nio.file.StandardOpenOption.CREATE_NEW).use { target ->
                    for (index in offsets.indices) {
                        spool.seek(offsets[index])
                        var remaining = lengths[index]
                        while (remaining > 0) {
                            checkCancelled()
                            val size = minOf(remaining, buffer.size)
                            spool.readFully(buffer, 0, size)
                            target.write(buffer, 0, size); md5.update(buffer, 0, size); sha.update(buffer, 0, size)
                            remaining -= size
                        }
                    }
                }
                val actual = toHex(md5.digest())
                check(actual.equals(descriptor.md5, ignoreCase = true)) { "Received file MD5 does not match declaration" }
                finished = true
                return VerifiedRemoteFile(output, descriptor.fileName, received, actual, toHex(sha.digest()))
            }
        } catch (failure: Throwable) { Files.deleteIfExists(output); throw failure }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try { if (!spoolClosed) spool.close() } finally {
            Files.list(directory).use { children -> children.forEach(Files::deleteIfExists) }
            Files.deleteIfExists(directory)
        }
    }

    companion object {
        private const val IO_BUFFER_SIZE = 65536
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        fun create(descriptor: RemoteFile, directory: Path): RemoteFileReceiver {
            RemoteWire.validate(descriptor)
            Files.createDirectory(directory)
            try {
                return RemoteFileReceiver(descriptor, directory, RandomAccessFile(directory.resolve("packages.bin").toFile(), "rw"))
            } catch (failure: Throwable) {
                Files.deleteIfExists(directory.resolve("packages.bin")); Files.deleteIfExists(directory); throw failure
            }
        }

        internal fun toHex(bytes: ByteArray): String {
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(out)
        }
    }
}
