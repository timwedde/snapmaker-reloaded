package dev.snapmaker.reloaded.touchscreen.settings

import dev.snapmaker.reloaded.machine.DashboardState
import dev.snapmaker.reloaded.touchscreen.MachineConnection
import java.time.Instant
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest

/** Record transitions and periodic samples without serials, wire payloads, job names or free-form errors. */
internal suspend fun SettingsLogs.observe(connections: StateFlow<MachineConnection?>) {
    connections.collectLatest { connection ->
        if (connection == null) return@collectLatest
        var previous: DashboardState? = null
        var lastSample = 0L
        connection.state.collect { state ->
            val old = previous
            val now = System.nanoTime()
            if (old != null && old.connection == state.connection && old.controllerState == state.controllerState &&
                old.faults == state.faults && old.snapshot?.modules == state.snapshot?.modules &&
                now - lastSample < 60_000_000_000L) return@collect
            previous = state
            lastSample = now
            val time = Instant.now()
            try {
                record("$time ${state.connection} ${state.diagnostics} error=${state.error != null}",
                    "$time ${state.controllerDiagnostics()}")
            } catch (_: java.io.IOException) {
                // Cache pressure must never interrupt control or telemetry.
            }
        }
    }
}

internal fun DashboardState.controllerDiagnostics() = buildString {
    appendLine(controllerState)
    snapshot?.let {
        appendLine(it.product.firmwareVersion)
        it.modules.forEach { module -> appendLine("Module ${module.deviceId}: ${module.status}") }
        appendLine(it.fdm)
        appendLine(it.beds)
        appendLine(it.cnc)
        appendLine(it.lasers)
        appendLine(it.dryers)
    }
    appendLine(faults)
}
