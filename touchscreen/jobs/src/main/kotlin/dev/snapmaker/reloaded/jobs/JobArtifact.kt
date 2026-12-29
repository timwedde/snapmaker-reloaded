package dev.snapmaker.reloaded.jobs

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** A400 ClientNode::req_start_job reads toolHeadType (snapmaker.h), not the file parser enum. */
enum class WorkType(val wireValue: Int) {
    FDM(0), CNC(1), LASER(2);

    companion object {
        fun fromFileName(name: String): WorkType? = when (name.substringAfterLast('.', "").lowercase()) {
            "gcode", "gco" -> FDM
            "cnc" -> CNC
            "nc" -> LASER
            else -> null
        }
    }
}

data class JobIdentity(
    val fileName: String,
    val workType: WorkType,
    val originalMd5: String,
    val originalSha256: String,
    val originalBytes: Long,
    val physicalLineCount: Long,
)

/** End line is signed so EOF at zero is -1 (encode as uint32 0xffffffff). */
data class GcodeBatch(val startLine: Long, val endLineInclusive: Long, val content: ByteArray, val isEndOfFile: Boolean)

/** App-private files are authoritative; caller must retain this entire directory for recovery. */
class JobArtifact private constructor(val directory: Path, val identity: JobIdentity,
    private val canonicalHash: String, private val indexHash: String,
    private val canonicalBytes: Long) {
    private val original = directory.resolve("original.gcode")
    private val canonical = directory.resolve("canonical.gcode")
    private val index = directory.resolve("lines.idx")

    private data class Stamp(val size: Long, val modified: java.nio.file.attribute.FileTime, val key: Any?)
    private fun stamp(path: Path): Stamp = Files.readAttributes(path, BasicFileAttributes::class.java).let { Stamp(it.size(), it.lastModifiedTime(), it.fileKey()) }
    private fun matchesStamp(path: Path, expected: Stamp?): Boolean {
        if (expected == null) return false
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
        return attrs.size() == expected.size && attrs.lastModifiedTime() == expected.modified && attrs.fileKey() == expected.key
    }
    private var validatedOriginal: Stamp? = null
    private var validatedCanonical: Stamp? = null
    private var validatedIndex: Stamp? = null
    private fun stampsMatch(): Boolean =
        matchesStamp(original, validatedOriginal) &&
            matchesStamp(canonical, validatedCanonical) &&
            matchesStamp(index, validatedIndex)

    /** Full byte validation, including derived files. Run before offering any future start/recovery. */
    fun validateIdentity(checkCancelled: () -> Unit = {}) {
        val origBefore = stamp(original)
        val canonBefore = stamp(canonical)
        val idxBefore = stamp(index)
        check(Files.size(original) == identity.originalBytes) { "Original artifact size changed" }
        val (md5, sha256) = md5AndSha256(original, checkCancelled)
        check(md5 == identity.originalMd5 && sha256 == identity.originalSha256) { "Original artifact changed" }
        check(Files.size(canonical) == canonicalBytes && sha256(canonical, checkCancelled) == canonicalHash) { "Canonical artifact changed" }
        check(Files.size(index) == identity.physicalLineCount * INDEX_ENTRY_BYTES && sha256(index, checkCancelled) == indexHash) { "Line index changed" }
        check(matchesStamp(original, origBefore) && matchesStamp(canonical, canonBefore) && matchesStamp(index, idxBefore)) { "Artifact changed during validation" }
        validatedOriginal = origBefore
        validatedCanonical = canonBefore
        validatedIndex = idxBefore
    }

    /** Deterministic random access. Limit is the controller's advertised string capacity. */
    fun batch(startLine: Long, byteLimit: Int = CONTROLLER_BYTE_LIMIT): GcodeBatch =
        openBatchReader().use { it.batch(startLine, byteLimit) }

    /** Keeps index and canonical files open across sequential batch pulls during a print session. */
    fun openBatchReader(): BatchReader = BatchReader()

    inner class BatchReader internal constructor() : Closeable {
        private val entries = RandomAccessFile(index.toFile(), "r")
        private val data = RandomAccessFile(canonical.toFile(), "r")
        private val digest = MessageDigest.getInstance("SHA-256")
        private val header = ByteArray(20)
        private val expectedHash = ByteArray(32)
        private val indexBuf = ByteArray(BULK_INDEX_LINES * INDEX_ENTRY_BYTES.toInt())
        private val lineOffsets = LongArray(BULK_INDEX_LINES)
        private val lineLengths = IntArray(BULK_INDEX_LINES)
        private val lineHashes = ByteArray(BULK_INDEX_LINES * 32)
        private val batchBuf = ByteArray(CONTROLLER_BYTE_LIMIT)

        @Synchronized
        fun batch(startLine: Long, byteLimit: Int = CONTROLLER_BYTE_LIMIT): GcodeBatch {
            require(startLine in 0..identity.physicalLineCount) { "Requested line outside artifact" }
            require(byteLimit in 1..CONTROLLER_BYTE_LIMIT) { "Invalid controller byte limit" }
            if (startLine == identity.physicalLineCount) {
                check(stampsMatch()) { "Artifact changed since validation" }
                return GcodeBatch(startLine, startLine - 1, byteArrayOf(), true)
            }

            var nextLine = startLine
            var outputSize = 0
            var done = false
            entries.seek(startLine * INDEX_ENTRY_BYTES)

            while (!done && nextLine < identity.physicalLineCount) {
                val chunkLines = minOf(BULK_INDEX_LINES.toLong(), identity.physicalLineCount - nextLine).toInt()
                entries.readFully(indexBuf, 0, chunkLines * INDEX_ENTRY_BYTES.toInt())
                val batchStartPos = outputSize
                var totalChunkBytes = 0
                var count = 0
                var contiguous = true
                var expectedOffset = -1L
                for (i in 0 until chunkLines) {
                    val base = i * INDEX_ENTRY_BYTES.toInt()
                    val offset = readLongBE(indexBuf, base)
                    val length = readIntBE(indexBuf, base + 8)
                    check(offset >= 0 && length in 1 until CONTROLLER_BYTE_LIMIT && offset + length <= canonicalBytes) { "Invalid line index" }
                    if (outputSize + length >= byteLimit) {
                        done = true
                        break
                    }
                    lineOffsets[count] = offset
                    lineLengths[count] = length
                    indexBuf.copyInto(lineHashes, count * 32, base + 12, base + 44)
                    if (count == 0) expectedOffset = offset + length
                    else {
                        if (offset != expectedOffset) contiguous = false
                        expectedOffset = offset + length
                    }
                    outputSize += length
                    totalChunkBytes += length
                    count++
                }
                if (count == 0) break

                if (contiguous) {
                    data.seek(lineOffsets[0])
                    data.readFully(batchBuf, batchStartPos, totalChunkBytes)
                } else {
                    var pos = batchStartPos
                    for (i in 0 until count) {
                        data.seek(lineOffsets[i])
                        data.readFully(batchBuf, pos, lineLengths[i])
                        pos += lineLengths[i]
                    }
                }

                var pos = batchStartPos
                for (i in 0 until count) {
                    val offset = lineOffsets[i]
                    val length = lineLengths[i]
                    computeLineDigest(digest, header, expectedHash, nextLine, offset, batchBuf, pos, length)
                    val hashOffset = i * 32
                    for (j in 0 until 32) {
                        if (expectedHash[j] != lineHashes[hashOffset + j]) throw IllegalStateException("Canonical line changed")
                    }
                    check(batchBuf[pos + length - 1] == '\n'.code.toByte()) { "Invalid canonical line" }
                    pos += length
                    nextLine++
                }
            }

            require(nextLine > startLine) { "Next executable line does not fit requested batch capacity" }
            check(stampsMatch()) { "Artifact changed since validation" }
            return GcodeBatch(startLine, nextLine - 1, batchBuf.copyOf(outputSize), false)
        }

        override fun close() {
            try { entries.close() } finally { data.close() }
        }
    }

    companion object {
        // ClientNode advertises 512 - 1; stock app uses strictly less than advertised capacity.
        const val CONTROLLER_BYTE_LIMIT = 511
        private const val INDEX_ENTRY_BYTES = 44L
        private const val BULK_INDEX_LINES = 32
        private const val IO_BUFFER_SIZE = 65536

        /** Creates a NEW directory. Input is consumed and closed; all created files are removed on failure. */
        fun import(input: InputStream, directory: Path, fileName: String, workType: WorkType? = null, checkCancelled: () -> Unit = {}): JobArtifact {
            var created = false
            try {
                input.use { ownedInput ->
                    require(Charsets.UTF_8.newEncoder().canEncode(fileName) && fileName.isNotEmpty() && '\u0000' !in fileName && fileName.toByteArray(Charsets.UTF_8).size <= 127) { "Invalid controller filename" }
                    val type = requireNotNull(WorkType.fromFileName(fileName)) { "Unsupported job filename" }
                    require(workType == null || workType == type) { "Filename and job type disagree" }
                    Files.createDirectory(directory)
                    created = true

                    val original = directory.resolve("original.gcode")
                    val canonical = directory.resolve("canonical.gcode")
                    val index = directory.resolve("lines.idx")

                    val originalMd5 = MessageDigest.getInstance("MD5")
                    val originalSha = MessageDigest.getInstance("SHA-256")
                    val canonicalSha = MessageDigest.getInstance("SHA-256")
                    val indexSha = MessageDigest.getInstance("SHA-256")
                    val lineDigest = MessageDigest.getInstance("SHA-256")

                    var originalBytes = 0L
                    var lines = 0L
                    var position = 0L

                    // Single streaming pass: write original, hash original, validate strict UTF-8, normalize canonical & index.
                    BufferedOutputStream(Files.newOutputStream(original), IO_BUFFER_SIZE).use { origOut ->
                        BufferedOutputStream(Files.newOutputStream(canonical), IO_BUFFER_SIZE).use { canonOut ->
                            BufferedOutputStream(Files.newOutputStream(index), IO_BUFFER_SIZE).use { indexOut ->
                                val readBuf = ByteArray(IO_BUFFER_SIZE)
                                val lineBuf = ByteArray(CONTROLLER_BYTE_LIMIT)
                                val entryBuf = ByteArray(INDEX_ENTRY_BYTES.toInt())
                                val digestHeader = ByteArray(20)
                                val cpBuf = ByteArray(4)
                                var lineLen = 0
                                var comment = false
                                var hasPhysicalContent = false
                                var pendingCr = false

                                var utf8Need = 0
                                var utf8CpLen = 0
                                var utf8FirstMin = 0x80
                                var utf8FirstMax = 0xBF
                                var utf8CheckingFirst = false

                                fun appendUtf8(bytes: ByteArray, len: Int) {
                                    if (comment) return
                                    require(lineLen + len + 1 < CONTROLLER_BYTE_LIMIT) { "Executable line $lines exceeds controller batch capacity" }
                                    bytes.copyInto(lineBuf, lineLen, 0, len)
                                    lineLen += len
                                    if (len == 1 && bytes[0] == ';'.code.toByte()) comment = true
                                }

                                fun appendAscii(b: Byte) {
                                    if (comment) return
                                    require(lineLen + 2 < CONTROLLER_BYTE_LIMIT) { "Executable line $lines exceeds controller batch capacity" }
                                    lineBuf[lineLen++] = b
                                    if (b == ';'.code.toByte()) comment = true
                                }

                                fun finishLine() {
                                    lineBuf[lineLen++] = '\n'.code.toByte()
                                    canonOut.write(lineBuf, 0, lineLen)
                                    canonicalSha.update(lineBuf, 0, lineLen)
                                    writeLongBE(entryBuf, 0, position)
                                    writeIntBE(entryBuf, 8, lineLen)
                                    computeLineDigest(lineDigest, digestHeader, entryBuf, lines, position, lineBuf, 0, lineLen, digestOutOffset = 12)
                                    indexOut.write(entryBuf, 0, 44)
                                    indexSha.update(entryBuf, 0, 44)
                                    position += lineLen
                                    lines++
                                    require(lines <= 0xffffffffL) { "Too many physical lines" }
                                    lineLen = 0
                                    comment = false
                                    hasPhysicalContent = false
                                }

                                while (true) {
                                    checkCancelled()
                                    val count = ownedInput.read(readBuf)
                                    if (count == -1) break
                                    originalBytes += count
                                    origOut.write(readBuf, 0, count)
                                    originalMd5.update(readBuf, 0, count)
                                    originalSha.update(readBuf, 0, count)

                                    var i = 0
                                    while (i < count) {
                                        val b = readBuf[i].toInt() and 0xFF
                                        if (utf8Need == 0) {
                                            if (b in 1..0x7F) {
                                                if (b == '\n'.code) {
                                                    pendingCr = false
                                                    finishLine()
                                                    i++
                                                    continue
                                                }
                                                hasPhysicalContent = true
                                                if (pendingCr) {
                                                    appendAscii('\r'.code.toByte())
                                                    pendingCr = false
                                                }
                                                if (b == '\r'.code) {
                                                    pendingCr = true
                                                    i++
                                                    continue
                                                }
                                                if (comment) {
                                                    // Fast scan across ASCII comment payloads while still rejecting NUL/non-ASCII/LF.
                                                    i++
                                                    while (i < count) {
                                                        val nb = readBuf[i].toInt() and 0xFF
                                                        if (nb !in 1..0x7F || nb == '\n'.code || nb == '\r'.code) break
                                                        i++
                                                    }
                                                    continue
                                                }
                                                appendAscii(b.toByte())
                                                i++
                                            } else if (b == 0) {
                                                throw IllegalArgumentException("NUL in G-code")
                                            } else {
                                                hasPhysicalContent = true
                                                if (pendingCr) {
                                                    appendAscii('\r'.code.toByte())
                                                    pendingCr = false
                                                }
                                                when {
                                                    b in 0xC2..0xDF -> {
                                                        utf8Need = 1; utf8FirstMin = 0x80; utf8FirstMax = 0xBF; utf8CheckingFirst = true
                                                    }
                                                    b == 0xE0 -> {
                                                        utf8Need = 2; utf8FirstMin = 0xA0; utf8FirstMax = 0xBF; utf8CheckingFirst = true
                                                    }
                                                    b in 0xE1..0xEC || b in 0xEE..0xEF -> {
                                                        utf8Need = 2; utf8FirstMin = 0x80; utf8FirstMax = 0xBF; utf8CheckingFirst = true
                                                    }
                                                    b == 0xED -> {
                                                        utf8Need = 2; utf8FirstMin = 0x80; utf8FirstMax = 0x9F; utf8CheckingFirst = true
                                                    }
                                                    b == 0xF0 -> {
                                                        utf8Need = 3; utf8FirstMin = 0x90; utf8FirstMax = 0xBF; utf8CheckingFirst = true
                                                    }
                                                    b in 0xF1..0xF3 -> {
                                                        utf8Need = 3; utf8FirstMin = 0x80; utf8FirstMax = 0xBF; utf8CheckingFirst = true
                                                    }
                                                    b == 0xF4 -> {
                                                        utf8Need = 3; utf8FirstMin = 0x80; utf8FirstMax = 0x8F; utf8CheckingFirst = true
                                                    }
                                                    else -> throw IllegalArgumentException("Invalid UTF-8 byte in G-code")
                                                }
                                                cpBuf[0] = b.toByte()
                                                utf8CpLen = 1
                                                i++
                                            }
                                        } else {
                                            val min = if (utf8CheckingFirst) utf8FirstMin else 0x80
                                            val max = if (utf8CheckingFirst) utf8FirstMax else 0xBF
                                            require(b in min..max) { "Malformed UTF-8 sequence in G-code" }
                                            utf8CheckingFirst = false
                                            cpBuf[utf8CpLen++] = b.toByte()
                                            utf8Need--
                                            if (utf8Need == 0) appendUtf8(cpBuf, utf8CpLen)
                                            i++
                                        }
                                    }
                                }
                                require(utf8Need == 0) { "Truncated UTF-8 sequence in G-code" }
                                if (pendingCr) appendAscii('\r'.code.toByte())
                                if (hasPhysicalContent) finishLine()
                            }
                        }
                    }

                    val artifact = JobArtifact(
                        directory,
                        JobIdentity(fileName, type, originalMd5.digest().toHexString(), originalSha.digest().toHexString(), originalBytes, lines),
                        canonicalSha.digest().toHexString(),
                        indexSha.digest().toHexString(),
                        position,
                    )
                    DataOutputStream(Files.newOutputStream(directory.resolve("identity.bin"))).use {
                        it.writeUTF(fileName); it.writeInt(type.wireValue); it.writeUTF(artifact.identity.originalMd5)
                        it.writeUTF(artifact.identity.originalSha256); it.writeLong(artifact.identity.originalBytes)
                        it.writeLong(lines); it.writeUTF(artifact.canonicalHash); it.writeUTF(artifact.indexHash); it.writeLong(position)
                    }
                    // Streams are closed and all hashes were computed in-flight; record stamps directly.
                    check(Files.size(original) == originalBytes && Files.size(canonical) == position &&
                        Files.size(index) == lines * INDEX_ENTRY_BYTES) { "Artifact changed during import" }
                    artifact.validatedOriginal = artifact.stamp(original)
                    artifact.validatedCanonical = artifact.stamp(canonical)
                    artifact.validatedIndex = artifact.stamp(index)
                    return artifact
                }
            } catch (failure: Throwable) {
                if (created) {
                    try {
                        Files.list(directory).use { children -> children.forEach { Files.deleteIfExists(it) } }
                        Files.deleteIfExists(directory)
                    } catch (cleanupFailure: Throwable) { failure.addSuppressed(cleanupFailure) }
                }
                throw failure
            }
        }

        fun open(directory: Path, checkCancelled: () -> Unit = {}): JobArtifact {
            val artifact = readRecord(directory, checkCancelled)
            artifact.validateIdentity(checkCancelled)
            return artifact
        }

        /** Metadata lookup only. It cannot authorize execution; open() validates the selected bytes and index. */
        fun readUnverifiedIdentity(directory: Path, checkCancelled: () -> Unit = {}): JobIdentity =
            readRecord(directory, checkCancelled).identity

        private fun readRecord(directory: Path, checkCancelled: () -> Unit): JobArtifact {
            checkCancelled()
            return DataInputStream(Files.newInputStream(directory.resolve("identity.bin"))).use {
                val name = it.readUTF()
                val type = requireNotNull(WorkType.fromFileName(name)) { "Unsupported job filename" }
                require(it.readInt() == type.wireValue) { "Unsupported job work type" }
                val identity = JobIdentity(name, type, it.readUTF(), it.readUTF(), it.readLong(), it.readLong())
                require(identity.originalBytes >= 0 && identity.physicalLineCount in 0..0xffffffffL) { "Invalid artifact identity" }
                val result = JobArtifact(directory, identity, it.readUTF(), it.readUTF(), it.readLong())
                require(it.read() == -1) { "Trailing artifact metadata" }
                result
            }
        }

        private fun computeLineDigest(
            digest: MessageDigest,
            header: ByteArray,
            out: ByteArray,
            line: Long,
            offset: Long,
            bytes: ByteArray,
            bytesOffset: Int,
            length: Int,
            digestOutOffset: Int = 0,
        ) {
            writeLongBE(header, 0, line)
            writeLongBE(header, 8, offset)
            writeIntBE(header, 16, length)
            digest.reset()
            digest.update(header, 0, 20)
            digest.update(bytes, bytesOffset, length)
            digest.digest(out, digestOutOffset, 32)
        }

        private fun writeLongBE(dst: ByteArray, off: Int, v: Long) {
            dst[off] = (v ushr 56).toByte()
            dst[off + 1] = (v ushr 48).toByte()
            dst[off + 2] = (v ushr 40).toByte()
            dst[off + 3] = (v ushr 32).toByte()
            dst[off + 4] = (v ushr 24).toByte()
            dst[off + 5] = (v ushr 16).toByte()
            dst[off + 6] = (v ushr 8).toByte()
            dst[off + 7] = v.toByte()
        }

        private fun writeIntBE(dst: ByteArray, off: Int, v: Int) {
            dst[off] = (v ushr 24).toByte()
            dst[off + 1] = (v ushr 16).toByte()
            dst[off + 2] = (v ushr 8).toByte()
            dst[off + 3] = v.toByte()
        }

        private fun readLongBE(src: ByteArray, off: Int): Long =
            ((src[off].toLong() and 0xFF) shl 56) or
                ((src[off + 1].toLong() and 0xFF) shl 48) or
                ((src[off + 2].toLong() and 0xFF) shl 40) or
                ((src[off + 3].toLong() and 0xFF) shl 32) or
                ((src[off + 4].toLong() and 0xFF) shl 24) or
                ((src[off + 5].toLong() and 0xFF) shl 16) or
                ((src[off + 6].toLong() and 0xFF) shl 8) or
                (src[off + 7].toLong() and 0xFF)

        private fun readIntBE(src: ByteArray, off: Int): Int =
            ((src[off].toInt() and 0xFF) shl 24) or
                ((src[off + 1].toInt() and 0xFF) shl 16) or
                ((src[off + 2].toInt() and 0xFF) shl 8) or
                (src[off + 3].toInt() and 0xFF)

        private fun sha256(path: Path, checkCancelled: () -> Unit): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val bytes = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    checkCancelled()
                    val count = input.read(bytes)
                    if (count == -1) break
                    digest.update(bytes, 0, count)
                }
            }
            return digest.digest().toHexString()
        }

        private fun md5AndSha256(path: Path, checkCancelled: () -> Unit): Pair<String, String> {
            val md5 = MessageDigest.getInstance("MD5")
            val sha256 = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val bytes = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    checkCancelled()
                    val count = input.read(bytes)
                    if (count == -1) break
                    md5.update(bytes, 0, count)
                    sha256.update(bytes, 0, count)
                }
            }
            return md5.digest().toHexString() to sha256.digest().toHexString()
        }
    }
}
