package dev.snapmaker.reloaded.job

/** App-observed active time, not physical print duration. [nowMillis] must be monotonic. */
class ObservedJobClock(private val nowMillis: () -> Long) {
    private var accumulatedMillis = 0L
    private var startedAtMillis: Long? = null

    val running: Boolean
        @Synchronized get() = startedAtMillis != null

    @Synchronized
    fun update(phase: JobPhase) {
        when (phase) {
            JobPhase.WORKING -> if (startedAtMillis == null) startedAtMillis = nowMillis()
            JobPhase.PAUSING, JobPhase.STOPPING -> Unit
            else -> {
                startedAtMillis?.let { accumulatedMillis += nowMillis() - it }
                startedAtMillis = null
            }
        }
    }

    @Synchronized
    fun restore(elapsedMillis: Long) {
        require(elapsedMillis >= 0)
        accumulatedMillis = elapsedMillis
        startedAtMillis = null
    }

    @Synchronized
    fun elapsedMillis(): Long =
        accumulatedMillis + (startedAtMillis?.let { nowMillis() - it } ?: 0L)
}
