package dev.snapmaker.reloaded.machine

import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import java.nio.file.Paths

fun main(args: Array<String>) {
    require(args.size == 1) { "Pass one local .trace path" }
    val received = SacpStreamDecoder()
    val transmitted = SacpStreamDecoder()
    var frames = 0L
    val summary = ProtocolTraceReader.read(Paths.get(args.single())) { kind, nanos, bytes ->
        val decoder = when (kind) {
            TraceKind.RECEIVED -> received
            TraceKind.WRITE_ATTEMPT -> transmitted
            else -> null
        }
        decoder?.feed(bytes)?.forEach { frame ->
            frames++
            println("${nanos / 1_000_000}ms ${kind.name} ${frame.senderId}->${frame.receiverId} attr=${frame.attribute} seq=${frame.sequence} command=%02x:%02x payload=%d".format(frame.commandSet, frame.commandId, frame.payload.size))
        }
    }
    println("source=${summary.source} captureClosed=${summary.closed} rxBytes=${summary.receivedBytes} attemptedTxBytes=${summary.attemptedBytes} completedWrites=${summary.completedWrites} validFrames=$frames")
}
