package dev.snapmaker.reloaded.machine

import java.io.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/** Source tag prevents a synthetic capture from being presented as physical-device evidence. */
enum class TraceSource { MACHINE, SIMULATOR }
enum class TraceKind(val wire: Int) { RECEIVED(0), WRITE_ATTEMPT(1), WRITE_COMPLETED(2), CLOSED(3) }
data class TraceSummary(val source: TraceSource, val receivedBytes: Long, val attemptedBytes: Long,
    val completedWrites: Long, val closed: Boolean)

/** Optional byte-level diagnostic capture. Caller runs all I/O off the main thread. */
class TracedTransport private constructor(
    private val delegate: ByteTransport,
    private val trace: DataOutputStream,
    private val maxBytes: Long,
    initialBytes: Long,
) : ByteTransport {
    private val started = System.nanoTime()
    private val closed = AtomicBoolean()
    private var transportClosed = false
    private var traceClosed = false
    private var writtenBytes = initialBytes
    private var capped = false
    private var unflushedBytes = 0
    private var lastFlushNanos = started
    private val traceLock = Any()
    private val writeLock = Any()

    override fun read(buffer: ByteArray): Int {
        val count = delegate.read(buffer)
        if (count > 0) record(TraceKind.RECEIVED, buffer, count)
        return count
    }
    override fun write(bytes: ByteArray) = synchronized(writeLock) {
        // Log intent first: a native write can fail after sending only a prefix.
        record(TraceKind.WRITE_ATTEMPT, bytes, bytes.size)
        delegate.write(bytes)
        record(TraceKind.WRITE_COMPLETED, EMPTY_BYTES, 0)
    }
    @Synchronized override fun close() {
        if (transportClosed) return
        closed.set(true)
        // Never hold a log lock while interrupting a blocked native read/write.
        var failure: Throwable? = null
        try { delegate.close(); transportClosed = true }
        catch (error: Throwable) { failure = error }
        synchronized(traceLock) {
            if (!traceClosed) {
                traceClosed = true
                try {
                    try { if (transportClosed) append(TraceKind.CLOSED, EMPTY_BYTES, 0, forceFlush = true) }
                    finally { trace.close() }
                } catch (error: Throwable) {
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            }
        }
        // A failed delegate close must be retried, not reported as successful on the next call.
        failure?.let { throw it }
    }
    private fun record(kind: TraceKind, bytes: ByteArray, count: Int) = synchronized(traceLock) {
        if (closed.get()) throw IOException("Protocol capture closed")
        append(kind, bytes, count, forceFlush = false)
    }
    private fun append(kind: TraceKind, bytes: ByteArray, count: Int, forceFlush: Boolean) {
        if (capped) return
        val recordBytes = 13L + count
        if (writtenBytes + recordBytes > maxBytes) {
            capped = true
            trace.flush()
            return
        }
        val now = System.nanoTime()
        trace.writeByte(kind.wire)
        trace.writeLong(now - started)
        trace.writeInt(count)
        if (count > 0) trace.write(bytes, 0, count)
        writtenBytes += recordBytes
        unflushedBytes += recordBytes.toInt()
        if (forceFlush || unflushedBytes >= FLUSH_INTERVAL_BYTES || now - lastFlushNanos >= FLUSH_INTERVAL_NANOS) {
            trace.flush()
            unflushedBytes = 0
            lastFlushNanos = now
        }
    }
    companion object {
        const val DEFAULT_MAX_BYTES = 16L * 1024 * 1024
        private const val FLUSH_INTERVAL_BYTES = 4096
        private const val FLUSH_INTERVAL_NANOS = 250_000_000L
        internal val EMPTY_BYTES = ByteArray(0)
        internal val MAGIC = "SACPLOG1".toByteArray(Charsets.US_ASCII)

        /** A new private trace file is created before the transport opens; failures close both. */
        fun open(path: Path, source: TraceSource, openTransport: () -> ByteTransport): TracedTransport =
            open(path, source, DEFAULT_MAX_BYTES, openTransport)

        fun open(path: Path, source: TraceSource, maxBytes: Long, openTransport: () -> ByteTransport): TracedTransport {
            require(maxBytes > 0) { "Invalid trace size cap" }
            val output = DataOutputStream(Files.newOutputStream(path, java.nio.file.StandardOpenOption.CREATE_NEW).buffered())
            try {
                output.write(MAGIC)
                output.writeUTF(source.name)
                output.flush()
                return TracedTransport(openTransport(), output, maxBytes, output.size().toLong())
            } catch (failure: Throwable) {
                try { output.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
    }
}

object ProtocolTraceReader {
    /** Streams record fragments with bounded buffers. A truncated capture returns closed=false.
     * Writes are attempts until a separate WRITE_COMPLETED event. This never opens a transport.
     */
    fun read(path: Path, fragment: (TraceKind, Long, ByteArray) -> Unit): TraceSummary {
        DataInputStream(Files.newInputStream(path).buffered()).use { input ->
            val magic = ByteArray(TracedTransport.MAGIC.size).also(input::readFully)
            require(magic.contentEquals(TracedTransport.MAGIC)) { "Unknown trace format" }
            val source = TraceSource.valueOf(input.readUTF())
            var received = 0L; var attempted = 0L; var completed = 0L
            var previous = 0L
            while (true) {
                val kindByte = input.read()
                if (kindByte == -1) return TraceSummary(source, received, attempted, completed, false)
                val kind = TraceKind.entries.getOrNull(kindByte)?.takeIf { it.wire == kindByte }
                    ?: error("Unknown trace event $kindByte")
                val elapsed: Long
                val count: Int
                try { elapsed = input.readLong(); count = input.readInt() }
                catch (_: EOFException) { return TraceSummary(source, received, attempted, completed, false) }
                require(elapsed >= previous && count >= 0) { "Invalid trace event" }
                previous = elapsed
                require(kind == TraceKind.RECEIVED || kind == TraceKind.WRITE_ATTEMPT || count == 0) { "Unexpected control-event bytes" }
                var remaining = count
                while (remaining > 0) {
                    val bytes = ByteArray(minOf(8192, remaining))
                    try { input.readFully(bytes) } catch (_: EOFException) { return TraceSummary(source, received, attempted, completed, false) }
                    fragment(kind, elapsed, bytes)
                    if (kind == TraceKind.RECEIVED) received += bytes.size else attempted += bytes.size
                    remaining -= bytes.size
                }
                if (count == 0) fragment(kind, elapsed, TracedTransport.EMPTY_BYTES)
                if (kind == TraceKind.WRITE_COMPLETED) completed++
                if (kind == TraceKind.CLOSED) {
                    require(input.read() == -1) { "Bytes after trace closure" }
                    return TraceSummary(source, received, attempted, completed, true)
                }
            }
        }
    }
}
