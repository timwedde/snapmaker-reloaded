package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.protocol.readPayload as read
import dev.snapmaker.reloaded.protocol.payload as write

data class RemoteHello(val deviceName: String, val clientName: String, val token: String)
data class RemoteFile(val fileName: String, val length: Long, val packages: Int, val md5: String)
data class RemoteChunk(val md5: String, val index: Int, val bytes: ByteArray)
data class RemoteChunkReply(val result: Int, val chunk: RemoteChunk?)
data class RemotePrintMetadata(val fileName: String, val totalLines: Long, val estimatedSeconds: Long) {
    init {
        require(fileName.none { it == '\u0000' })
        require(totalLines in 0..0xffffffffL && estimatedSeconds in 0..0xffffffffL)
    }
}
data class RemotePrintStart(val headType: Int, val fileName: String, val md5: String) {
    init {
        require(headType in 0..255)
        RemoteWire.validateName(fileName)
        RemoteWire.validateMd5(md5)
    }
}

/** Android S30RemoteService protocol formats only. No sockets, server, authentication or routing side effects. */
object RemoteWire {
    const val DISCOVERY_PORT = 20054
    const val TCP_PORT = 8888
    internal val DISCOVER_BYTES = "discover".toByteArray(Charsets.US_ASCII)
    fun isDiscovery(bytes: ByteArray): Boolean = isDiscovery(bytes, bytes.size)
    internal fun isDiscovery(bytes: ByteArray, length: Int): Boolean {
        if (length != DISCOVER_BYTES.size) return false
        for (i in 0 until length) if (bytes[i] != DISCOVER_BYTES[i]) return false
        return true
    }
    fun discoveryReply(machineName: String, ipv4: String, modelName: String = "Artisan"): ByteArray {
        require(machineName.none { it in "@|\r\n\u0000" } && modelName.none { it in "|\r\n\u0000" })
        val octets = ipv4.split('.')
        require(octets.size == 4 && octets.all { it.isNotEmpty() && it.all(Char::isDigit) && it.toIntOrNull() in 0..255 })
        return "$machineName@$ipv4|model:Snapmaker $modelName|SACP:1".toByteArray(Charsets.UTF_8)
    }
    // Request01:05 contains three StringProps. Approval policy is not encoded here.
    fun hello(value: RemoteHello): ByteArray = write { string(value.deviceName); string(value.clientName); string(value.token) }
    fun decodeHello(bytes: ByteArray): RemoteHello = read(bytes) { RemoteHello(it.string(), it.string(), it.string()) }
    fun helloReply(result: Int, token: String = ""): ByteArray = write { u8(result); string(token) }
    // b0:08 names a screen-owned file. The stock handler logs, but does not use, headType.
    fun startPrint(value: RemotePrintStart): ByteArray = write { u8(value.headType); string(value.fileName); string(value.md5) }
    fun decodeStartPrint(bytes: ByteArray): RemotePrintStart = read(bytes) { r -> RemotePrintStart(r.u8(), r.string(), r.string()) }
    // Luban SacpClient.getPrintingFileInfo: ac:1a byte0; result + filename + uint32 lines/time.
    fun validPrintMetadataRequest(bytes: ByteArray): Boolean = bytes.contentEquals(byteArrayOf(0))
    fun printMetadata(value: RemotePrintMetadata): ByteArray = write {
        u8(0); string(value.fileName); u32(value.totalLines); u32(value.estimatedSeconds)
    }
    // b0:00 transfer descriptor: name, uint32 file length, uint16 package count, textual MD5.
    fun file(value: RemoteFile): ByteArray {
        validate(value)
        return write { string(value.fileName); u32(value.length); u16(value.packages); string(value.md5) }
    }
    fun decodeFile(bytes: ByteArray): RemoteFile = read(bytes) { r ->
        RemoteFile(r.string(), r.u32(), r.u16(), r.string()).also(::validate)
    }
    fun requestChunk(md5: String, index: Int): ByteArray = write { validateMd5(md5); string(md5); u16(index) }
    fun decodeChunkRequest(bytes: ByteArray): Pair<String, Int> = read(bytes) { r ->
        val md5 = r.string().also(::validateMd5); md5 to r.u16()
    }
    fun chunkReply(result: Int, chunk: RemoteChunk? = null): ByteArray = write {
        u8(result)
        if (result == 0) {
            val value = requireNotNull(chunk); validateMd5(value.md5)
            string(value.md5); u16(value.index); bytes(value.bytes)
        } else require(chunk == null)
    }
    fun decodeChunkReply(bytes: ByteArray): RemoteChunkReply = read(bytes) { r ->
        val result = r.u8()
        RemoteChunkReply(result, if (result == 0) RemoteChunk(r.string().also(::validateMd5), r.u16(), r.bytes()) else null)
    }
    /** Screen request b0:02 reports transfer completion, not a print-start result. */
    fun transmissionResult(success: Boolean): ByteArray = byteArrayOf(if (success) 0 else 1)

    internal fun validate(file: RemoteFile) {
        validateName(file.fileName)
        require(file.length in 0..0xffffffffL && file.packages in 0..65535)
        require((file.length == 0L) == (file.packages == 0)) { "Empty file/package count mismatch" }
        validateMd5(file.md5)
    }
    internal fun validateName(name: String) {
        require(name.isNotEmpty() && name.none { it in "/\\\u0000" } && name != "." && name != "..") { "Invalid remote leaf filename" }
    }
    internal fun validateMd5(md5: String) { require(md5.length == 32 && md5.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) }
}
