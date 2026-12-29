package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.touchscreen.jobs.SimulatedPrintService

class TestSimulatorService : SimulatedPrintService() {
    val lifetime get() = checkNotNull(scope.coroutineContext[kotlinx.coroutines.Job])
    override val simulationScope by lazy { scope.reportScope() }
}
