package dev.snapmaker.reloaded.simulator

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.ExperimentalCoroutinesApi

/** Advances only simulated module/report timers; session IO and cancellation keep real dispatchers. */
@OptIn(ExperimentalCoroutinesApi::class)
class SimulationReportClock(owner: CoroutineScope, tickMillis: Long = 10) {
    private val scheduler = TestCoroutineScheduler()
    val scope = CoroutineScope(UnconfinedTestDispatcher(scheduler) + SupervisorJob(owner.coroutineContext[Job]))

    init {
        owner.launch(Dispatchers.Default) {
            while (isActive) {
                scheduler.advanceTimeBy(500)
                scheduler.runCurrent()
                // Let the real blocking reader drain reports before advancing the next sample.
                delay(tickMillis)
            }
        }
    }
}
