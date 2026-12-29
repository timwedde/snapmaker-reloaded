package dev.snapmaker.reloaded.machine

/** Opt-in monotonic request milestones. Write return is kernel acceptance, not UART drain.
 * Reader/writer fields are published through the existing coroutine completion boundaries.
 */
class RequestTiming(val set: Int, val id: Int) {
    val start = System.nanoTime()
    var locked = 0L
    var encoded = 0L
    var writeLocked = 0L
    var writeStart = 0L
    var writeEnd = 0L
    var writeResumed = 0L
    var writeCleanupStart = 0L
    var writeCleanupEnd = 0L
    var awaitStart = 0L
    var readEnd = 0L
    var decodeStart = 0L
    var decodeEnd = 0L
    var matched = 0L
    var resumed = 0L
    var cleanupStart = 0L
    var cleanupEnd = 0L
    var end = 0L
    var requestBytes = 0
    var responseBytes = 0

    /** Absolute timestamps preserve overlaps between reply arrival and write cleanup. */
    fun csv(): String = listOf(set, id, requestBytes, responseBytes, start, locked, encoded,
        writeLocked, writeStart, writeEnd, writeResumed, writeCleanupStart, writeCleanupEnd,
        awaitStart, readEnd, decodeStart, decodeEnd, matched, resumed, cleanupStart, cleanupEnd, end).joinToString(",")
}
