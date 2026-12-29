package dev.snapmaker.reloaded.simulator

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlin.coroutines.CoroutineContext

/** Accelerates simulated module/report timers without racing a test scheduler. */
@OptIn(ExperimentalCoroutinesApi::class, InternalCoroutinesApi::class)
class SimulationReportClock(owner: CoroutineScope, private val tickMillis: Long = 10) {
    private val dispatcher = object : CoroutineDispatcher(), Delay {
        override fun dispatch(context: CoroutineContext, block: Runnable) =
            Dispatchers.Default.dispatch(context, block)

        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            val scaled = if (timeMillis <= 0L) 0L else minOf(timeMillis, tickMillis).coerceAtLeast(1L)
            val future = timer.schedule({
                Dispatchers.Default.dispatch(continuation.context, Runnable {
                    if (continuation.isActive) with(continuation) { resumeUndispatched(Unit) }
                })
            }, scaled, TimeUnit.MILLISECONDS)
            continuation.invokeOnCancellation { future.cancel(false) }
        }

        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
            val future = timer.schedule({ Dispatchers.Default.dispatch(context, block) }, timeMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            return DisposableHandle { future.cancel(false) }
        }
    }

    val scope = CoroutineScope(SupervisorJob(owner.coroutineContext[Job]) + dispatcher)

    private companion object {
        val timer = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "SimulationReportClock-Timer").apply { isDaemon = true }
        }
    }
}
