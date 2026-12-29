package dev.snapmaker.reloaded.touchscreen

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.machine.DashboardState

@Composable
fun DiagnosticsScreen(state: DashboardState, trace: TraceState, record: (Boolean) -> Unit, export: () -> Unit) {
    val idle = state.connection in setOf(ConnectionState.DISCONNECTED, ConnectionState.ERROR)
    LazyColumn(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { Text(stringResource(R.string.diagnostics), style = MaterialTheme.typography.headlineMedium) }
        item { Panel(stringResource(R.string.protocol_recording)) {
            Row {
                Checkbox(trace.enabled, record, enabled = idle)
                Text(stringResource(R.string.record_protocol), Modifier.padding(top = 12.dp))
            }
            Text(stringResource(R.string.protocol_recording_help))
            trace.file?.let { Text(it.fileName.toString(), style = MaterialTheme.typography.bodySmall) }
            Button(export, enabled = idle && trace.file != null && !trace.exporting) { Text(stringResource(R.string.export_trace)) }
            trace.message?.let { Text(it) }
        } }
        item { Panel(stringResource(R.string.connection_diagnostics)) {
            Text(stringResource(R.string.query_count, state.diagnostics.completedQueries))
            state.diagnostics.lastQueryDurationMs?.let { Text(stringResource(R.string.query_time, it)) }
            state.diagnostics.lastRefreshDurationMs?.let { Text(stringResource(R.string.refresh_time, it)) }
        } }
    }
}
