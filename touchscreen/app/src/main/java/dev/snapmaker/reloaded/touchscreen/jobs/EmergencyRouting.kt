package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.touchscreen.StockAlertDialog as AlertDialog
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import dev.snapmaker.reloaded.touchscreen.R
import kotlinx.coroutines.*

/** Operator-requested handoff joins teardown, but never opens another connection or restarts. */
@Composable
internal fun EmergencyHandoff(request: Long, disconnect: suspend () -> Unit,
    closeCurrent: suspend () -> Unit, routed: () -> Unit) {
    var retry by remember { mutableIntStateOf(0) }
    var running by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(request, retry) {
        if (request == 0L) { running = false; error = null; return@LaunchedEffect }
        running = true; error = null
        try { disconnect(); closeCurrent(); routed() }
        catch (failure: Exception) { ensureActive(); error = failure.message ?: "Connection teardown failed" }
        finally { running = false }
    }
    if (running || error != null) AlertDialog(onDismissRequest = {},
        title = { Text(stringResource(R.string.emergency_title)) },
        text = { if (running) Text(stringResource(R.string.emergency_handoff)) else Text(checkNotNull(error)) },
        confirmButton = { if (!running) TextButton({ retry++ }) { Text(stringResource(R.string.emergency_retry)) } })
}
