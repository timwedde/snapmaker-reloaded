package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobState
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockFullscreenDialog
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton

@Composable
internal fun MachiningJobScreen(model: PrintOwner, job: JobState, file: StoredJob?, busy: Boolean,
    error: String?, home: () -> Unit, matchingMode: Boolean, fixtures: @Composable () -> Unit) {
    val identity = checkNotNull(job.identity)
    val review by model.machiningReview.collectAsStateWithLifecycle()
    val report by model.machiningTelemetry.collectAsStateWithLifecycle()
    val terminal = job.phase in setOf(JobPhase.COMPLETED, JobPhase.STOPPED)
    val active = job.phase in setOf(JobPhase.WORKING, JobPhase.PAUSED)
    val admitted = job.connected && matchingMode && !job.emergencyStopReported
    val checked = review?.takeIf { admitted && it.identity == identity && it.phase == job.phase &&
        job.phase in setOf(JobPhase.READY, JobPhase.PAUSED) }
    val telemetry = report?.takeIf { admitted && active && it.phase == job.phase && it.fresh }
    val name = file?.displayName ?: identity.fileName
    val exitSetup = { model.close(); home() }
    var tab by remember(identity, job.phase, admitted, checked) { mutableStateOf<MachiningTab?>(null) }

    PrintActionDialogs(model, home) { pause, _, stop, canStop ->
        if (checked != null) {
            key(checked.identity, checked.phase) {
                MachiningPreparation(checked, name, busy, model::cancelMachiningReview, exitSetup,
                    { model.confirmMachining(checked) }, stop.takeIf { canStop },
                    { model.positionMachining(checked, it) }) {
                    MachiningNotices(job, error, matchingMode, busy, stop.takeIf { canStop })
                }
            }
        } else if (job.phase == JobPhase.READY) {
            Column(Modifier.fillMaxSize().padding(48.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.headlineLarge)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(48.dp)) {
                    file?.let { JobThumbnail(it, 320.dp) }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        Text(stringResource(R.string.machining_job_ready), style = MaterialTheme.typography.headlineMedium)
                        MachiningNotices(job, error, matchingMode, busy, stop.takeIf { canStop })
                        Text(stringResource(R.string.setup_ready))
                        fixtures()
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    StockSecondaryButton(model::close, enabled = !busy) { Text(stringResource(R.string.maintenance_back)) }
                    StockSecondaryButton(exitSetup, enabled = !busy) { Text(stringResource(R.string.mj_control)) }
                    Spacer(Modifier.weight(1f))
                    StockPrimaryButton(model::reviewMachining, enabled = !busy && admitted) {
                        Text(stringResource(R.string.machining_job_review))
                    }
                }
            }
        } else {
            val laser = identity.workType == WorkType.LASER
            StockPrintScreen(job, file, null, emptySet(), model.observedSeconds, { model.displayProgress(job) },
                busy, canStop, home, pause, model::reviewMachining, stop,
                review = model::reviewMachining, settings = { tab = MachiningTab.SPEED }, temperature = {},
                again = model::printAgain, next = model::close, complete = exitSetup,
                notices = {
                    MachiningNotices(job, error, matchingMode, busy, stop.takeIf { canStop })
                    if (admitted && active && telemetry == null && !busy) Text(stringResource(R.string.live_telemetry_unavailable))
                    if (!terminal && (!job.connected || job.emergencyStopReported))
                        StockSecondaryButton(model::close, enabled = !busy) { Text(stringResource(R.string.maintenance_back)) }
                },
                fixtures = { if (!terminal) fixtures() },
                machiningPanel = {
                    MachiningCards(laser, telemetry, model.observedSeconds, job, !busy && admitted && active) { tab = it }
                }, adjustmentsAllowed = admitted && active, matchingMode = matchingMode)
            val selected = tab
            if (selected != null && active && admitted) StockFullscreenDialog({ tab = null }) {
                MachiningAdjustments(model, telemetry, laser, selected, { tab = it }, busy, error,
                    { tab = null }, if (canStop) ({ tab = null; stop() }) else null)
            }
        }
    }
}

@Composable
private fun MachiningNotices(job: JobState, error: String?, matchingMode: Boolean, busy: Boolean, stop: (() -> Unit)?) {
    if (!matchingMode) Text(stringResource(R.string.machining_job_wrong_mode))
    if (!job.connected && job.phase !in setOf(JobPhase.COMPLETED, JobPhase.STOPPED))
        Text(stringResource(R.string.machining_job_unknown))
    (error ?: job.error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    JobIssueNotice(job, null, !busy, refill = {}, stop = stop)
}
