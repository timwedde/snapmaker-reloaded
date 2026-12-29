package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.SacpCodec
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertNotNull
import java.io.ByteArrayOutputStream

/** Decodes, inspects, and optionally rewrites complete SACP frames over a peer transport. */
internal class InterceptingTransport(
    private val peer: ByteTransport,
    private val readBufferSize: Int = 4096,
    private val onOutgoing: (SacpFrame) -> SacpFrame? = { it },
    private val afterOutgoing: (List<SacpFrame>) -> Unit = {},
    private val onIncoming: (SacpFrame) -> List<SacpFrame> = { listOf(it) },
) : ByteTransport {
    private val incoming = SacpStreamDecoder()
    private val outgoing = SacpStreamDecoder()
    private val pending = ArrayDeque<Byte>()

    override fun read(buffer: ByteArray): Int {
        while (pending.isEmpty()) {
            val raw = ByteArray(readBufferSize)
            val count = peer.read(raw)
            if (count <= 0) return count
            for (frame in incoming.feed(raw, 0, count)) {
                for (mapped in onIncoming(frame)) {
                    for (b in SacpCodec.encode(mapped)) pending.addLast(b)
                }
            }
        }
        val count = minOf(buffer.size, pending.size)
        for (i in 0 until count) buffer[i] = pending.removeFirst()
        return count
    }

    override fun write(bytes: ByteArray) {
        val frames = outgoing.feed(bytes)
        if (frames.isEmpty()) {
            peer.write(bytes)
            return
        }
        val rewritten = ByteArrayOutputStream()
        for (frame in frames) {
            val mapped = onOutgoing(frame) ?: continue
            rewritten.write(SacpCodec.encode(mapped))
        }
        if (rewritten.size() > 0) peer.write(rewritten.toByteArray())
        afterOutgoing(frames)
    }

    override fun close() = peer.close()
}

internal suspend fun rejects(message: String = "Expected rejection", block: suspend () -> Unit) {
    val error = runCatching { block() }.exceptionOrNull()
    if (error is CancellationException || error is AssertionError) throw error
    assertNotNull(message, error)
}
