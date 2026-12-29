package dev.snapmaker.reloaded.touchscreen

import android.app.Service
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Job
import org.robolectric.android.controller.ServiceController
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowPausedLooper
import java.util.concurrent.TimeUnit

/** Wake on a posted callback rather than sleeping between checks of a main-thread state. */
internal fun awaitMainState(timeoutSeconds: Long = 5, runDelayed: Boolean = true, ready: () -> Boolean) {
    val main = shadowOf(Looper.getMainLooper()) as ShadowPausedLooper
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
    while (true) {
        if (runDelayed) main.runToEndOfTasks() else main.idle()
        if (ready()) return
        val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
        check(remaining > 0) { "Timed out waiting for main-thread state" }
        main.poll(remaining)
    }
}

/** Close the actual listener and transport before another Robolectric test claims them. */
internal fun <T : Service> ServiceController<T>.destroyAndAwait(lifetime: Job) {
    destroy()
    lifetime.awaitTeardown()
}

internal fun Job.awaitTeardown() {
    val main = Handler(Looper.getMainLooper())
    var released = false
    invokeOnCompletion { main.post { released = true } }
    awaitMainState(timeoutSeconds = 8, runDelayed = false) { released }
}
