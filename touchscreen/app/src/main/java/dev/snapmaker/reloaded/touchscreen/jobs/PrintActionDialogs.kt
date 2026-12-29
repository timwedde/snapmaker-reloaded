package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockAlertDialog
import dev.snapmaker.reloaded.touchscreen.stockClick

private enum class Confirmation { PAUSE, STOP }

/** Home and Print share the same confirmation, admission and completion behavior. */
@Composable
fun PrintActionDialogs(model: PrintOwner, home: () -> Unit,
    controls: @Composable (pause: () -> Unit, resume: () -> Unit, stop: () -> Unit, canStop: Boolean) -> Unit) {
    val job by model.state.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val stopAvailable by model.stopAvailable.collectAsStateWithLifecycle()
    val ready = job.connected && !job.emergencyStopReported
    val canStop = ready && stopAvailable && job.phase in setOf(JobPhase.STARTING, JobPhase.RECOVERING,
        JobPhase.WORKING, JobPhase.PAUSING, JobPhase.PAUSED, JobPhase.RESUMING, JobPhase.FAILED)
    var confirm by remember(job.identity, job.phase, ready) { mutableStateOf<Confirmation?>(null) }

    controls({ confirm = Confirmation.PAUSE }, model::resume, { confirm = Confirmation.STOP }, canStop)

    // A fault stop still needs its cause and final result shown. Never close an interrupted record.
    if (ready && !busy && job.phase == JobPhase.STOPPED && job.issueCode !in setOf(4, 20, 22)) {
        LaunchedEffect(job.identity) { if (model.closeStopped(job)) home() }
    }

    val request = confirm
    if (request != null) {
        val pause = request == Confirmation.PAUSE
        StockAlertDialog(onDismissRequest = { confirm = null },
            title = { Text(stringResource(if (pause) R.string.print_pause_title else R.string.stop_print_title)) },
            text = { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Image(painterResource(R.drawable.print_warning), null, Modifier.size(112.dp))
                Text(stringResource(if (pause) R.string.print_pause_help else R.string.stop_print_help))
            } },
            confirmButton = {
                TextButton(onClick = stockClick({
                    confirm = null
                    if (pause) model.pause() else model.stop()
                }), enabled = if (pause) ready && !busy && job.phase == JobPhase.WORKING else canStop) {
                    Text(stringResource(if (pause) R.string.stock_pause else R.string.stop_job),
                        color = if (pause) Color(0xFFFFB800) else Color(0xFFFF4B4B))
                }
            },
            dismissButton = { TextButton(onClick = stockClick({ confirm = null })) { Text(stringResource(R.string.cancel)) } })
    } else if (ready && (job.phase == JobPhase.PAUSING || job.phase == JobPhase.STOPPING && job.issueCode != 22)) {
        StockAlertDialog(onDismissRequest = {}, sound = null,
            text = { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                CircularProgressIndicator()
                Text(stringResource(if (job.phase == JobPhase.PAUSING) R.string.print_pausing else R.string.print_stopping))
            } },
            confirmButton = {
                if (canStop) TextButton(onClick = stockClick({ confirm = Confirmation.STOP })) { Text(stringResource(R.string.stop_job)) }
            })
    }
}
