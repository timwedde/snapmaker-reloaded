package dev.snapmaker.reloaded.protocol

class ProtocolException(message: String) : IllegalArgumentException(message)

data class SacpFrame(
    val receiverId: Int,
    val senderId: Int,
    val attribute: Int,
    val sequence: Int,
    val commandSet: Int,
    val commandId: Int,
    val payload: ByteArray,
)

/** SACP v1 only. Multi-byte header fields and trailing checksum are little-endian. */
object SacpCodec {
    const val MAX_FRAME_SIZE = 1024
    const val WIRE_MAX_FRAME_SIZE = 65535 + 7

    fun encode(frame: SacpFrame, maxFrameSize: Int = MAX_FRAME_SIZE): ByteArray {
        require(maxFrameSize in 15..WIRE_MAX_FRAME_SIZE)
        require(frame.receiverId in 0..255 && frame.senderId in 0..255 && frame.attribute in 0..255 &&
            frame.commandSet in 0..255 && frame.commandId in 0..255)
        require(frame.sequence in 0..65535)
        require(frame.payload.size <= maxFrameSize - 15)
        val out = ByteArray(frame.payload.size + 15)
        out[0] = 0xaa.toByte(); out[1] = 0x55
        put16(out, 2, out.size - 7)
        out[4] = 1; out[5] = frame.receiverId.toByte()
        out[6] = crc8(out, 0, 6).toByte()
        out[7] = frame.senderId.toByte(); out[8] = frame.attribute.toByte()
        put16(out, 9, frame.sequence)
        out[11] = frame.commandSet.toByte(); out[12] = frame.commandId.toByte()
        frame.payload.copyInto(out, 13)
        put16(out, out.size - 2, checksum(out, 7, out.size - 9))
        return out
    }

    private val CRC8_TABLE = ByteArray(256) { i ->
        var crc = i
        repeat(8) { crc = ((crc shl 1) xor if (crc and 0x80 != 0) 7 else 0) and 255 }
        crc.toByte()
    }

    internal fun crc8(bytes: ByteArray, start: Int, count: Int): Int {
        var crc = 0
        for (index in start until start + count) {
            crc = CRC8_TABLE[crc xor bytes[index].u()].u()
        }
        return crc
    }

    /** Sums 16-bit big-endian words (odd trailing byte unshifted), masked to uint32. */
    fun sumChecksumWords(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset, initialSum: Long = 0L): Long {
        var sum = initialSum
        var index = 0
        while (index + 1 < length) {
            sum += (bytes[offset + index].u() shl 8) or bytes[offset + index + 1].u()
            index += 2
        }
        if (index < length) sum += bytes[offset + index].u()
        return sum and 0xffffffffL
    }

    internal fun checksum(bytes: ByteArray, start: Int, count: Int): Int {
        var sum = sumChecksumWords(bytes, start, count).toInt()
        while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
        return sum.inv() and 65535
    }

    private fun put16(out: ByteArray, offset: Int, value: Int) {
        out[offset] = value.toByte(); out[offset + 1] = (value ushr 8).toByte()
    }
}

/** Bounded incremental decoder; discards noise and recovers after invalid headers/checksums. */
class SacpStreamDecoder(private val maxFrameSize: Int = SacpCodec.MAX_FRAME_SIZE) {
    init { require(maxFrameSize in 15..SacpCodec.WIRE_MAX_FRAME_SIZE) }
    private val pending = ByteArray(maxFrameSize)
    private var start = 0
    private var end = 0
    private var frameSize = 0

    fun reset() {
        start = 0
        end = 0
        frameSize = 0
    }

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): List<SacpFrame> {
        var frames: MutableList<SacpFrame>? = null
        feed(bytes, offset, length) { frame ->
            (frames ?: mutableListOf<SacpFrame>().also { frames = it }).add(frame)
        }
        return frames ?: emptyList()
    }

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset, onFrame: (SacpFrame) -> Unit) {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size)
        if (length == 0) return
        var pos = offset
        val limit = offset + length
        while (pos < limit) {
            if (end == pending.size) {
                pending.copyInto(pending, 0, start, end)
                end -= start
                start = 0
            }
            val chunk = minOf(pending.size - end, limit - pos)
            bytes.copyInto(pending, end, pos, pos + chunk)
            end += chunk
            pos += chunk
            drain(onFrame)
        }
    }

    private fun discard(count: Int) {
        start += count
        frameSize = 0
        if (start == end) reset()
    }

    private fun drain(onFrame: (SacpFrame) -> Unit) {
        while (end - start >= 2) {
            if (pending[start].u() != 0xaa || pending[start + 1].u() != 0x55) {
                discard(1)
                continue
            }
            if (frameSize == 0) {
                if (end - start < 7) return
                val length = pending[start + 2].u() or (pending[start + 3].u() shl 8)
                if (pending[start + 4].u() != 1 || length !in 8..(maxFrameSize - 7) ||
                    SacpCodec.crc8(pending, start, 6) != pending[start + 6].u()) {
                    discard(1)
                    continue
                }
                frameSize = length + 7
            }
            if (end - start < frameSize) return
            val limit = start + frameSize
            val expected = pending[limit - 2].u() or (pending[limit - 1].u() shl 8)
            if (SacpCodec.checksum(pending, start + 7, frameSize - 9) != expected) {
                discard(1)
                continue
            }
            onFrame(SacpFrame(pending[start + 5].u(), pending[start + 7].u(), pending[start + 8].u(),
                pending[start + 9].u() or (pending[start + 10].u() shl 8),
                pending[start + 11].u(), pending[start + 12].u(), pending.copyOfRange(start + 13, limit - 2)))
            discard(frameSize)
        }
    }
}

internal fun Byte.u() = toInt() and 255
