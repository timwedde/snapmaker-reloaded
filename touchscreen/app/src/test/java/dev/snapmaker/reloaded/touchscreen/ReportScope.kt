package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.simulator.SimulationReportClock
import kotlinx.coroutines.CoroutineScope

// Pace synthetic telemetry at one controller tick per UI frame. Assertions wait for actual events.
internal fun CoroutineScope.reportScope() = SimulationReportClock(this, tickMillis = 1000L / 60).scope
