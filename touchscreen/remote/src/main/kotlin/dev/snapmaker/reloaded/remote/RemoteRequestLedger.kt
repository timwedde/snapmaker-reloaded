package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.protocol.ProtocolException
import dev.snapmaker.reloaded.protocol.SacpFrame

/** One recent request/reply per supported command; never an unbounded packet history. */
internal class RemoteRequestLedger(private val commands: Set<Pair<Int, Int>>) {
    class Call internal constructor(val frame: SacpFrame, internal val position: Long) {
        internal var processing = true
        internal var response: ByteArray? = null
        internal var replayRequested = false
    }
    private val calls = mutableMapOf<Pair<Int, Int>, Call>()
    private var sequence: Int? = null
    private var position = 0L

    /** null means an in-progress duplicate or an older request that must not repeat effects. */
    @Synchronized fun accept(frame: SacpFrame): Call? {
        require(frame.receiverId == 2 && frame.senderId == 0 && frame.attribute == 0)
        val command = frame.commandSet to frame.commandId
        if (command !in commands) throw ProtocolException("Unsupported remote screen command")
        val previous = sequence
        if (previous == null) sequence = frame.sequence else {
            val distance = (frame.sequence - previous) and 65535
            if (distance == 32768) throw ProtocolException("Ambiguous remote request sequence")
            if (distance in 1..32767) { position += distance; sequence = frame.sequence }
        }
        val observed = position - ((checkNotNull(sequence) - frame.sequence) and 65535)
        val old = calls[command]
        if (old != null) {
            if (observed < old.position) return null
            if (observed == old.position) {
                if (!frame.payload.contentEquals(old.frame.payload)) throw ProtocolException("Remote request sequence changed payload")
                if (old.processing) {
                    if (old.response != null) old.replayRequested = true
                    return null
                }
                check(old.response != null) { "Remote request ended without a reply" }
                old.processing = true
                return old
            }
            check(!old.processing || old.response != null) { "Previous remote command is still pending" }
        }
        val next = Call(frame.copy(payload = frame.payload.copyOf()), observed)
        calls[command] = next
        // A response can reach the peer before the writer has finished its local cleanup.
        // That handler will pick up the next call; never launch another action worker here.
        return next.takeUnless { old?.processing == true }
    }
    @Synchronized fun reply(call: Call): ByteArray? = call.response?.copyOf()
    @Synchronized fun complete(call: Call, response: ByteArray) {
        check(call.processing && (calls[call.frame.commandSet to call.frame.commandId] === call || call.response != null))
        check(call.response == null || call.response!!.contentEquals(response)) { "A remote reply cannot change" }
        call.response = response.copyOf()
    }
    /** Atomically release this handler, replay its cached result, or hand it the queued next call. */
    @Synchronized fun next(call: Call): Call? {
        check(call.processing)
        call.processing = false
        val latest = checkNotNull(calls[call.frame.commandSet to call.frame.commandId])
        if (latest !== call) return latest
        if (!call.replayRequested) return null
        call.replayRequested = false
        call.processing = true
        return call
    }
}
