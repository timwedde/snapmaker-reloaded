package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobState
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockAlertDialog
import dev.snapmaker.reloaded.touchscreen.StockFullscreenDialog
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton

@Composable
internal fun HomeInterruption(owner: PrintOwner, job: JobState, view: () -> Unit) {
    if (job.identity == null || job.emergencyStopReported ||
        job.phase in setOf(JobPhase.PAUSING, JobPhase.RESUMING, JobPhase.STOPPING, JobPhase.COMPLETED)) return
    val busy by owner.busy.collectAsStateWithLifecycle()
    val error by owner.error.collectAsStateWithLifecycle()
    val tuning by owner.tuning.collectAsStateWithLifecycle()
    val notice = job.interruption()
    var refill by remember(job.identity, job.phase, notice) { mutableStateOf(false) }
    if (notice != null && (!busy || refill)) {
        JobIssueNotice(job, tuning, !refill, refill = {
            refill = true
            if (!job.idleRunout) owner.refreshTuning()
        }, dialogOnly = true)
    }
    if (refill && job.canRefill) {
        var tab by remember { mutableIntStateOf(8) }
        StockFullscreenDialog({ refill = false }) {
            PrintAdjustments(tuning, busy, job.phase == JobPhase.PAUSED, error, owner,
                { _, _, _ -> }, tab, { tab = it }, { refill = false },
                reviewStart = { owner.reviewStart(); view() })
        }
        return
    }
    if (busy || notice != null) return
    // A transport failure can leave no controller result or issue code.
    val failure = error ?: job.error ?: return
    var dismissed by remember(job.identity, job.phase, failure) { mutableStateOf(false) }
    if (!dismissed) StockAlertDialog(onDismissRequest = { dismissed = true },
        title = { Text(stringResource(R.string.print_action_failed)) },
        text = { Text(failure) },
        confirmButton = { StockPrimaryButton(view) { Text(stringResource(R.string.stock_view)) } },
        dismissButton = { StockSecondaryButton({ dismissed = true }) { Text(stringResource(R.string.settings_dismiss)) } })
}
