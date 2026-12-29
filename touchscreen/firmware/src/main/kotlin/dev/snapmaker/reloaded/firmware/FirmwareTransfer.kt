package dev.snapmaker.reloaded.firmware

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path

/** Sequence is supplied by the caller, never allocated here. */
data class FirmwareUpdatePayload(val commandId: Int, val sequence: Int, val attribute: Int, val payload: ByteArray) {
    val commandSet: Int get() = 0xad
    init { require(sequence in 0..65535) }
}

data class FirmwareChunkRequest(val sequence: Int, val index: Long, val maxSpace: Int) {
    init {
        require(sequence in 0..65535 && index in 0..0xffffffffL && maxSpace in 0..65535)
    }
}

object FirmwareTransfer {
    fun decodeChunkRequest(sequence: Int, payload: ByteArray): FirmwareChunkRequest {
        require(payload.size == 6) { "Expected uint32 index and uint16 capacity" }
        val bytes = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        return FirmwareChunkRequest(sequence, bytes.int.toLong() and 0xffffffffL, bytes.short.toInt() and 65535)
    }

    fun decodeFinishResult(payload: ByteArray): Int {
        require(payload.size == 1) { "Expected one-byte finish result" }
        return payload[0].toInt() and 255
    }

    /** Stock acknowledges receipt with zero even when the reported upgrade result is nonzero. */
    fun finishAcknowledgement(sequence: Int): FirmwareUpdatePayload =
        FirmwareUpdatePayload(3, sequence, 1, byteArrayOf(0))
}

/** Read directly for inspection, or from a verified in-memory snapshot during flashing. */
class FirmwareChunkSupplier private constructor(inspected: InspectedPayload,
    private val readInto: (Long, ByteArray, Int, Int) -> Unit) {
    constructor(path: Path, inspected: InspectedPayload) : this(inspected, { offset, dst, start, count ->
        RandomAccessFile(path.toFile(), "r").use { file ->
            val entry = inspected.entry
            require(entry.offset <= file.length() && entry.length <= file.length() - entry.offset) { "Truncated inspected entry" }
            file.seek(entry.offset + offset)
            file.readFully(dst, start, count)
        }
    })

    internal constructor(image: ByteArray, inspected: InspectedPayload) : this(inspected, { offset, dst, start, count ->
        image.copyInto(dst, start, offset.toInt(), offset.toInt() + count)
    })

    private val entry = inspected.entry
    private val bodyLength = requireNotNull(inspected.controller) { "Controller inspection required" }.bodyLength

    init {
        require(entry.kind == PayloadKind.CONTROLLER && entry.offset >= 0 && bodyLength > 0 &&
            bodyLength <= 0xffffffffL && entry.length == 256 + bodyLength)
    }

    /** AD/01 request: BytesProp's uint16 length followed by the original 256-byte header. */
    fun startRequest(sequence: Int): FirmwareUpdatePayload {
        val payload = ByteArray(258)
        payload[0] = 0; payload[1] = 1 // 256 LE
        readInto(0, payload, 2, 256)
        return FirmwareUpdatePayload(1, sequence, 0, payload)
    }

    /** AD/02 ACK echoes the controller's sequence and byte offset, including repeated/out-of-order requests. */
    fun chunkResponse(request: FirmwareChunkRequest): FirmwareUpdatePayload {
        if (request.index >= bodyLength) return FirmwareUpdatePayload(2, request.sequence, 1, byteArrayOf(1))
        val count = minOf(request.maxSpace.toLong(), bodyLength - request.index).toInt()
        val payload = ByteArray(7 + count)
        ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
            .put(0).putInt(request.index.toInt()).putShort(count.toShort())
        readInto(256 + request.index, payload, 7, count)
        return FirmwareUpdatePayload(2, request.sequence, 1, payload)
    }
}
