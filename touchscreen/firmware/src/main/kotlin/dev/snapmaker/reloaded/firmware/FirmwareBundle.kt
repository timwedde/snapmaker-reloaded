package dev.snapmaker.reloaded.firmware

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.nio.file.Path
import java.security.MessageDigest

enum class PayloadKind(val id: Int) { CONTROLLER(0), MODULES(1), SECONDARY(2), TOUCHSCREEN_APK(3) }
data class BundleEntry(val type: Int, val offset: Long, val length: Long) {
    val kind: PayloadKind? get() = PayloadKind.entries.find { it.id == type }
}
data class ControllerImage(val protocol: Int, val packageType: Int, val version: String,
    val timestamp: String, val bodyLength: Long, val runAddress: Long)
data class InspectedPayload(val entry: BundleEntry, val sha256: String,
    val controller: ControllerImage? = null, val apkZipHeader: Boolean = false)
data class FirmwareBundle(val version: String, val flags: Long, val length: Long, val payloads: List<InspectedPayload>)

/** Offline format/checksum inspection only. No install, extraction, reboot or flash methods. */
object FirmwareBundleReader {
    private const val IO_BUFFER_SIZE = 65536 // even-sized chunks preserve checksum word boundaries
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun inspect(path: Path, onProgress: (Int) -> Unit = {}, checkCancelled: () -> Unit = {}): FirmwareBundle = RandomAccessFile(path.toFile(), "r").use { file ->
        val size = file.length()
        require(size >= 39) { "Truncated bundle header" }
        val headerLength = file.readUnsignedShort()
        val version = fixedString(ByteArray(32).also(file::readFully))
        val flags = file.readInt().toLong() and 0xffffffffL
        val count = file.readUnsignedByte()
        require(count > 0 && headerLength == 39 + count * 9 && headerLength <= size) { "Invalid payload table length/count" }
        val entries = List(count) {
            BundleEntry(file.readUnsignedByte(), file.readInt().toLong() and 0xffffffffL, file.readInt().toLong() and 0xffffffffL)
        }
        require(entries.map { it.type }.distinct().size == entries.size) { "Duplicate payload types" }
        var previousEnd = headerLength.toLong()
        for (entry in entries.sortedBy { it.offset }) {
            require(entry.length > 0 && entry.offset >= previousEnd && entry.offset <= size && entry.length <= size - entry.offset) {
                "Overlapping, truncated or invalid payload type ${entry.type}"
            }
            previousEnd = entry.offset + entry.length
        }
        val total = entries.sumOf { it.length }
        var hashed = 0L
        var percent = 0
        onProgress(0)
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val sha256 = MessageDigest.getInstance("SHA-256")
        val payloads = entries.map { entry ->
            checkCancelled()
            inspectPayload(file, entry, buffer, sha256, checkCancelled) { readCount ->
                hashed += readCount
                // Reserve completion for validation, including the last controller checksum.
                val next = (hashed * 99 / total).toInt()
                if (next != percent) {
                    percent = next
                    onProgress(next)
                }
            }
        }
        require(file.length() == size) { "Bundle length changed during inspection" }
        onProgress(100)
        FirmwareBundle(version, flags, size, payloads)
    }

    private fun inspectPayload(
        file: RandomAccessFile,
        entry: BundleEntry,
        buffer: ByteArray,
        hash: MessageDigest,
        checkCancelled: () -> Unit,
        advance: (Int) -> Unit,
    ): InspectedPayload {
        val kind = entry.kind
        var controllerHeader: ByteArray? = null
        var controllerImage: ControllerImage? = null
        var controllerChecksum = 0L
        var controllerBodySum = 0L
        var apkMagicValid = false

        if (kind == PayloadKind.CONTROLLER) require(entry.length >= 256) { "Truncated controller header" }
        else if (kind == PayloadKind.TOUCHSCREEN_APK) require(entry.length >= 4) { "Truncated APK header" }

        file.seek(entry.offset)
        hash.reset()
        var posInEntry = 0L
        var remaining = entry.length
        while (remaining > 0) {
            checkCancelled()
            val count = minOf(buffer.size.toLong(), remaining).toInt()
            file.readFully(buffer, 0, count)
            hash.update(buffer, 0, count)

            if (kind == PayloadKind.CONTROLLER) {
                if (posInEntry == 0L) {
                    val header = buffer.copyOfRange(0, 256)
                    controllerHeader = header
                    val parsed = validateControllerHeader(header, entry)
                    controllerImage = parsed.first
                    controllerChecksum = parsed.second
                    if (count > 256) {
                        controllerBodySum = accumulateChecksumWords(controllerBodySum, buffer, 256, count - 256)
                    }
                } else {
                    controllerBodySum = accumulateChecksumWords(controllerBodySum, buffer, 0, count)
                }
            } else if (kind == PayloadKind.TOUCHSCREEN_APK && posInEntry == 0L) {
                apkMagicValid = buffer[0] == 0x50.toByte() && buffer[1] == 0x4b.toByte() &&
                    buffer[2] == 3.toByte() && buffer[3] == 4.toByte()
                require(apkMagicValid) { "Touchscreen payload is not a ZIP/APK local header" }
            }

            posInEntry += count
            remaining -= count
            advance(count)
        }

        val digest = toHex(hash.digest())
        return when (kind) {
            PayloadKind.CONTROLLER -> {
                checkNotNull(controllerHeader)
                val bodyChecksum = controllerBodySum.inv() and 0xffffffffL
                require(bodyChecksum == controllerChecksum) { "Controller firmware checksum mismatch" }
                InspectedPayload(entry, digest, controllerImage)
            }
            PayloadKind.TOUCHSCREEN_APK -> InspectedPayload(entry, digest, apkZipHeader = apkMagicValid)
            else -> InspectedPayload(entry, digest)
        }
    }

    private fun validateControllerHeader(header: ByteArray, entry: BundleEntry): Pair<ControllerImage, Long> {
        require(fixedString(header.copyOfRange(0, 21)) == "snapmaker update.bin") { "Invalid controller magic" }
        val bytes = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val protocol = header[21].toInt() and 255
        val type = bytes.getShort(22).toInt() and 65535
        val length = bytes.getInt(83).toLong() and 0xffffffffL
        val checksum = bytes.getInt(87).toLong() and 0xffffffffL
        val address = bytes.getInt(91).toLong() and 0xffffffffL
        val headerChecksum = bytes.getInt(97).toLong() and 0xffffffffL
        require(protocol == 1 && type == 2 && address == 0x08010000L) { "Not an A400 application image" }
        require(length > 0 && length == entry.length - 256) { "Controller body length mismatch" }
        require(complementChecksum(header, 0, 97) == headerChecksum) { "Controller header checksum mismatch" }
        return ControllerImage(protocol, type, fixedString(header.copyOfRange(29, 61)),
            fixedString(header.copyOfRange(61, 81)), length, address) to checksum
    }

    /** Snapmaker complement of uint32 sum of big-endian words; odd final byte is unshifted. */
    fun complementChecksum(bytes: ByteArray): Long = complementChecksum(bytes, 0, bytes.size)

    private fun complementChecksum(bytes: ByteArray, offset: Int, length: Int): Long =
        accumulateChecksumWords(0L, bytes, offset, length).inv() and 0xffffffffL

    private fun accumulateChecksumWords(initialSum: Long, bytes: ByteArray, offset: Int, length: Int): Long {
        var sum = initialSum
        var i = 0
        while (i + 1 < length) {
            sum += ((bytes[offset + i].toInt() and 255) shl 8) or (bytes[offset + i + 1].toInt() and 255)
            i += 2
        }
        if (i < length) sum += bytes[offset + i].toInt() and 255
        return sum and 0xffffffffL
    }

    private fun fixedString(bytes: ByteArray): String {
        val end = bytes.indexOf(0).let { if (it == -1) bytes.size else it }
        return Charsets.US_ASCII.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, 0, end)).toString()
    }

    private fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }
}
