package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.jobs.GcodeBatch
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.protocol.ProtocolException
import dev.snapmaker.reloaded.protocol.PayloadReader
import dev.snapmaker.reloaded.protocol.readPayload as read
import dev.snapmaker.reloaded.protocol.payload as write
import dev.snapmaker.reloaded.protocol.SacpFrame

enum class JobAction(val requestCommand: Int, val completionCommand: Int) {
    START(0x03, 0x14), PAUSE(0x04, 0x15), RESUME(0x05, 0x16), STOP(0x06, 0x17), RECOVER(0x08, 0x18),
}
data class JobRequest(val commandId: Int, val payload: ByteArray) { val commandSet: Int get() = JobWire.COMMAND_SET }
data class BatchRequest(val startLine: Long, val byteLimit: Int)
data class BatchResponse(val result: Int, val startLine: Long, val endLineInclusive: Long, val content: ByteArray)
data class StartJob(val md5: String, val fileName: String, val workType: Int)
data class RecoveryIdentity(val md5: String, val fileName: String)
data class RecoveryInfo(val result: Int, val md5: String?, val fileName: String?)
data class MachiningCheckpoint(val headId: Int, val line: Long, val checksum: Long, val origin: List<Double>)
data class ConsumedLines(val result: Int, val count: Long?)

/** A400 client_node.cpp and emergency_handler.cpp payloads, without transport or retry policy. */
object JobWire {
    const val COMMAND_SET = 0xac
    const val ISSUE = 0x01
    const val BATCH = 0x02
    const val CONSUMED_LINES = 0xa0
    const val LAST_BATCH = 201

    fun start(identity: JobIdentity): JobRequest = JobRequest(0x03, identityPayload(identity) + identity.workType.wireValue.toByte())
    fun pause() = JobRequest(0x04, byteArrayOf())
    fun resume() = JobRequest(0x05, byteArrayOf())
    fun stop() = JobRequest(0x06, byteArrayOf())
    fun recoveryInfo() = JobRequest(0x07, byteArrayOf())
    fun recover(identity: JobIdentity, checkpoint: MachiningCheckpoint? = null) =
        JobRequest(0x08, identityPayload(identity) + write { checkpoint?.let { u32(it.checksum) } })

    internal fun machiningCheckpoint(payload: ByteArray, identity: JobIdentity): MachiningCheckpoint {
        check(payload.size == 24) { "No verified machining checkpoint. Check firmware, homing and the original G54 origin." }
        return read(payload) { r ->
            check(r.u8() == 0 && r.u8() == identity.workType.wireValue) { "Recovery type mismatch" }
            MachiningCheckpoint(r.u16(), r.u32(), r.u32(), List(3) { r.fixed() }).also {
                check(it.line in 1 until identity.physicalLineCount) { "Invalid recovery line" }
            }
        }
    }
    /** ACK-only handler return; native flash erase failure is not reported. */
    fun clearRecovery() = JobRequest(0x09, byteArrayOf())

    fun decodeStart(payload: ByteArray): StartJob = read(payload) { r ->
        val identity = r.identity()
        StartJob(identity.md5, identity.fileName, r.u8())
    }
    fun decodeRecoveryRequest(payload: ByteArray): RecoveryIdentity = read(payload) { it.identity() }
    fun immediateResult(payload: ByteArray): Int = read(payload) { it.u8() }
    fun decodeCompletion(payload: ByteArray): Int = immediateResult(payload)
    fun decodeIssue(payload: ByteArray): Int = immediateResult(payload)
    fun completionAction(commandId: Int): JobAction? = JobAction.entries.find { it.completionCommand == commandId }

    fun batchRequest(startLine: Long, byteLimit: Int): ByteArray {
        require(byteLimit in 1..65535)
        return write { u32(startLine); u16(byteLimit) }
    }
    fun decodeBatchRequest(payload: ByteArray): BatchRequest = read(payload) {
        BatchRequest(it.u32(), it.u16()).also { request ->
            if (request.byteLimit == 0) throw ProtocolException("Zero batch capacity")
        }
    }
    fun batchResponse(batch: GcodeBatch): ByteArray {
        require(batch.startLine in 0..0xffffffffL)
        require(batch.endLineInclusive in -1..0xffffffffL)
        val content = batch.content
        var count = 0L
        for (i in content.indices) {
            val b = content[i]
            require(b != 0.toByte()) { "NUL in batch" }
            if (b == '\n'.code.toByte()) count++
        }
        if (content.isEmpty()) {
            require(batch.isEndOfFile && batch.endLineInclusive == batch.startLine - 1) { "Empty batch must be EOF" }
        } else {
            require(content[content.lastIndex] == '\n'.code.toByte() && batch.endLineInclusive >= batch.startLine &&
                count == batch.endLineInclusive - batch.startLine + 1) { "Invalid batch line interval" }
        }
        return encodeBatch(if (batch.isEndOfFile) LAST_BATCH else 0, batch.startLine, batch.endLineInclusive, content)
    }
    /** Error responses retain the full controller batch structure, with no consumed lines. */
    fun batchError(startLine: Long, result: Int): ByteArray {
        require(result in 1..255 && result != LAST_BATCH)
        return encodeBatch(result, startLine, startLine - 1, byteArrayOf())
    }
    fun decodeBatchResponse(payload: ByteArray): BatchResponse = read(payload) { r ->
        val result = r.u8(); val start = r.u32(); val end = r.u32(); val bytes = r.bytes()
        // Keep ordinary uint32 0xffffffff intact; -1 is only the EOF-at-zero sentinel.
        BatchResponse(result, start, if (start == 0L && bytes.isEmpty() && end == 0xffffffffL) -1 else end, bytes)
    }
    fun recoveryInfoResponse(result: Int, md5: String? = null, fileName: String? = null): ByteArray = write {
        u8(result)
        if (result == 0) { validateIdentity(requireNotNull(md5), requireNotNull(fileName)); string(md5); string(fileName) }
        else require(md5 == null && fileName == null)
    }
    /** Supplied A400 handler returns no work-type byte. Toolhead validation happens on controller. */
    fun decodeRecoveryInfo(payload: ByteArray): RecoveryInfo = read(payload) { r ->
        val result = r.u8()
        if (result == 0) r.identity().let { RecoveryInfo(result, it.md5, it.fileName) }
        else RecoveryInfo(result, null, null)
    }
    fun consumedLines(count: Long, result: Int = 0): ByteArray = write { u8(result); if (result == 0) u32(count) }
    fun decodeConsumedLines(payload: ByteArray): ConsumedLines = read(payload) { r ->
        val result = r.u8(); ConsumedLines(result, if (result == 0) r.u32() else null)
    }
    /** ACK a controller request using its sequence; completion uses a new controller sequence. */
    fun responseFrame(request: SacpFrame, payload: ByteArray = byteArrayOf(0)): SacpFrame =
        responseFrameOwned(request, payload.copyOf())

    internal fun responseFrameOwned(request: SacpFrame, payload: ByteArray): SacpFrame {
        require(request.attribute == 0 && request.commandSet == COMMAND_SET)
        return SacpFrame(request.senderId, request.receiverId, 1, request.sequence, request.commandSet, request.commandId, payload)
    }

    private fun identityPayload(identity: JobIdentity): ByteArray {
        validateIdentity(identity.originalMd5, identity.fileName)
        return write { string(identity.originalMd5); string(identity.fileName) }
    }
    internal fun validateIdentity(md5: String, fileName: String) {
        require(md5.length == 32 && md5.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) { "MD5 must be 32 textual hex bytes" }
        require(fileName.isNotEmpty() && '\u0000' !in fileName && Charsets.UTF_8.newEncoder().canEncode(fileName) &&
            fileName.toByteArray(Charsets.UTF_8).size <= 127) { "Invalid controller filename" }
    }
    private fun encodeBatch(result: Int, start: Long, end: Long, content: ByteArray) = write {
        require(end in -1..0xffffffffL)
        u8(result); u32(start); u32(end and 0xffffffffL); bytes(content)
    }
    private fun PayloadReader.identity(): RecoveryIdentity {
        val md5 = string(); val name = string()
        try { validateIdentity(md5, name) } catch (error: IllegalArgumentException) { throw ProtocolException(error.message ?: "Invalid job identity") }
        return RecoveryIdentity(md5, name)
    }
}
