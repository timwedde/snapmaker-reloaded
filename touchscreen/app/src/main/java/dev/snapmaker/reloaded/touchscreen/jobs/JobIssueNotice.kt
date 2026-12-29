package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobState
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockAlertDialog
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.stockClick

/** Stop opens the existing confirmation. Only an eligible FDM interruption can route to refill. */
@Composable
internal fun JobIssueNotice(job: JobState, tuning: PrintTuningState?, available: Boolean,
    refill: () -> Unit, stop: (() -> Unit)? = null, dialogOnly: Boolean = false) {
    val notice = job.interruption() ?: return
    val title = stringResource(notice.title)
    val detail = stringResource(notice.detail)
    var dismissed by remember(job.identity, job.phase, notice) { mutableStateOf(false) }
    if (dialogOnly && (!available || dismissed || job.phase == JobPhase.STOPPING)) return
    if (job.phase == JobPhase.STOPPING) {
        Text(title, color = MaterialTheme.colorScheme.error)
        Text(detail)
        return
    }
    if (dismissed) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(stockClick({ dismissed = false })) { Text(title) }
            if (notice.refill) OutlinedButton(stockClick(refill), enabled = available) {
                Text(stringResource(R.string.open_filament_refill))
            }
        }
        return
    }
    val active = tuning?.fdm?.extruders?.singleOrNull { it.activeStatus == 1 && it.index in 0..1 }
    StockAlertDialog(onDismissRequest = { dismissed = true }, title = { Text(title) },
        text = {
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Image(painterResource(notice.illustration), null, Modifier.size(112.dp))
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (notice.refill && active != null) Text(stringResource(if (active.index == 0)
                        R.string.filament_active_left else R.string.filament_active_right))
                    notice.guidance?.let { Text(stringResource(it)) }
                    Text(detail)
                    notice.result?.let { Text(stringResource(R.string.fr_result, it), style = MaterialTheme.typography.labelLarge) }
                    notice.issue?.let { Text(stringResource(R.string.job_issue_code, it), style = MaterialTheme.typography.labelLarge) }
                }
            }
        },
        confirmButton = {
            if (notice.refill) StockPrimaryButton({ dismissed = true; refill() }, enabled = available) {
                Text(stringResource(R.string.open_filament_refill))
            } else StockPrimaryButton({ dismissed = true }) { Text(stringResource(R.string.settings_dismiss)) }
        },
        dismissButton = {
            if (notice.refill) StockSecondaryButton({ dismissed = true }) { Text(stringResource(R.string.cancel)) }
            else if (stop != null && job.connected && job.phase in setOf(JobPhase.PAUSED, JobPhase.FAILED, JobPhase.WORKING))
                StockSecondaryButton({ dismissed = true; stop() }) { Text(stringResource(R.string.stop_job)) }
        })
}
