package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.job.JobState
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton

@Composable
internal fun MachiningRecovery(model: PrintOwner, job: JobState, busy: Boolean, error: String?,
    matching: Boolean, connectionsAllowed: Boolean, inspect: () -> Unit, discard: () -> Unit) {
    val identity = checkNotNull(job.identity)
    val review by model.machiningReview.collectAsStateWithLifecycle()
    val available by model.recoveryAvailable.collectAsStateWithLifecycle()
    val decline by model.declineAvailable.collectAsStateWithLifecycle()
    val checked = review?.takeIf { it.identity == identity && it.checkpoint != null }
    val admitted = matching && !busy && !job.emergencyStopReported
    var setup by remember(checked) { mutableStateOf(false) }
    var clearance by remember(checked) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(36.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(R.string.mr_title), style = MaterialTheme.typography.headlineLarge)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(identity.fileName, style = MaterialTheme.typography.titleLarge)
            if (!matching) Text(stringResource(R.string.machining_job_wrong_mode))
            (error ?: job.error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text(stringResource(R.string.mr_warning))
            checked?.checkpoint?.let { saved ->
                Text(stringResource(R.string.mr_checkpoint, saved.line + 1, saved.origin[0], saved.origin[1], saved.origin[2]))
                Row {
                    Checkbox(setup, { setup = it }, enabled = admitted)
                    Text(stringResource(if (identity.workType == WorkType.CNC) R.string.mr_tool else R.string.mr_focus))
                }
                Row {
                    Checkbox(clearance, { clearance = it }, enabled = admitted)
                    Text(stringResource(R.string.mr_clearance))
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            StockSecondaryButton(if (checked == null) model::close else model::cancelMachiningReview, enabled = !busy) {
                Text(stringResource(R.string.maintenance_back))
            }
            if (decline && job.connected) StockSecondaryButton(discard, enabled = !busy) {
                Text(stringResource(R.string.decline_recovery))
            }
            Spacer(Modifier.weight(1f))
            if (!job.connected) StockPrimaryButton(inspect, enabled = admitted && connectionsAllowed) {
                Text(stringResource(R.string.check_controller_recovery))
            } else if (checked == null) StockPrimaryButton(model::reviewMachining, enabled = available && admitted) {
                Text(stringResource(R.string.machining_job_review))
            } else StockPrimaryButton({ model.confirmMachining(checked) }, enabled = available && admitted && setup && clearance) {
                Text(stringResource(R.string.mr_resume))
            }
        }
    }
}
