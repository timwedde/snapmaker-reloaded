package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.protocol.payload
import dev.snapmaker.reloaded.protocol.readPayload
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

/** Screen offers B0:00, Luban pulls B0:01 chunks then acknowledges with B0:02. */
internal class RemotePhotoTransfer {
    private class Photo(val file: RemoteFile, val bytes: ByteArray) {
        val finished = CompletableDeferred<Boolean>()
    }
    @Volatile private var current: Photo? = null

    suspend fun send(connection: RemoteTcpConnection, name: String, jpeg: ByteArray, guard: () -> Unit): ByteArray {
        check(jpeg.isNotEmpty())
        val md5 = RemoteFileReceiver.toHex(MessageDigest.getInstance("MD5").digest(jpeg))
        val file = RemoteFile(name, jpeg.size.toLong(), (jpeg.size - 1) / CHUNK + 1, md5)
        val photo = Photo(file, jpeg)
        current = photo
        return try {
            val success = withTimeout(60_000) {
                connection.request(0xb0, 0, RemoteWire.file(file), guard).contentEquals(byteArrayOf(0)) &&
                    photo.finished.await()
            }
            if (success) payload { u8(0); string(name); string(md5) } else byteArrayOf(201.toByte())
        } finally { current = null }
    }

    suspend fun handle(id: Int, bytes: ByteArray, respond: suspend (ByteArray) -> Unit) {
        val photo = current ?: return respond(byteArrayOf(200.toByte()))
        val file = photo.file
        var uploaded: Boolean? = null
        val reply = try {
            if (id == 1) {
                val (md5, index) = RemoteWire.decodeChunkRequest(bytes)
                require(md5 == file.md5 && index < file.packages)
                val start = index * CHUNK
                val chunk = photo.bytes.copyOfRange(start, minOf(start + CHUNK, photo.bytes.size))
                RemoteWire.chunkReply(0, RemoteChunk(md5, index, chunk))
            } else {
                uploaded = readPayload(bytes) {
                    val ok = !it.bool() // SacpClient sends result 0 when file length matches.
                    require(it.string() == file.fileName && it.string() == file.md5)
                    ok
                }
                byteArrayOf(0)
            }
        } catch (_: IllegalArgumentException) { byteArrayOf(6) }
        respond(reply)
        uploaded?.let { photo.finished.complete(it) }
    }

    private companion object { const val CHUNK = 61_440 }
}
