package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.touchscreen.StockAlertDialog as AlertDialog
import androidx.compose.foundation.layout.*
import dev.snapmaker.reloaded.touchscreen.settings.TextKeyboard
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import dev.snapmaker.reloaded.touchscreen.StockFullscreenDialog
import dev.snapmaker.reloaded.touchscreen.stockClick
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.job.FilamentRefillGuidance
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.LocalManagedConnection
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.collectProjectedWithLifecycle

@Composable
fun SharedPrintWorkspace(state: JobLibraryState, consumePrintRequest: () -> Unit, import: () -> Unit,
    remove: (StoredJob) -> Unit, cancel: () -> Unit,
    model: PrintOwner, connect: (action: () -> Unit) -> Unit,
    home: () -> Unit, rename: (StoredJob, String) -> Unit, removeAll: (List<StoredJob>) -> Unit, connectionsAllowed: Boolean = true,
    banner: @Composable () -> Unit = {}, idleControls: @Composable () -> Unit = {},
    progressDetails: @Composable () -> Unit = {}, batchControl: @Composable () -> Unit = {},
    recoveryFixtures: @Composable () -> Unit = {}, reports: @Composable () -> Unit = {},
    refillFixtures: @Composable (FilamentRefillGuidance, Boolean, Boolean) -> Unit = { _, _, _ -> }) {
    val type = LocalWorkType.current
    val hasRecord by model.hasRecord.collectAsStateWithLifecycle()
    val job by model.state.collectProjectedWithLifecycle { it.copy(servedThroughLine = null) }
    val busy by model.busy.collectAsStateWithLifecycle()
    val error by model.error.collectAsStateWithLifecycle()
    val recoveryAvailable by model.recoveryAvailable.collectAsStateWithLifecycle()
    val recoveryMode by model.recoveryMode.collectAsStateWithLifecycle()
    val declineAvailable by model.declineAvailable.collectAsStateWithLifecycle()
    var confirmDecline by remember { mutableStateOf(false) }
    if (confirmDecline && declineAvailable) AlertDialog(
        onDismissRequest = { confirmDecline = false },
        title = { Text(stringResource(R.string.decline_recovery_title)) },
        text = { Text(stringResource(R.string.decline_recovery_help)) },
        confirmButton = { TextButton(onClick = stockClick({ confirmDecline = false; model.declineRecovery() }), enabled = !busy) {
            Text(stringResource(R.string.decline_recovery_confirm))
        } },
        dismissButton = { TextButton(onClick = stockClick({ confirmDecline = false })) { Text(stringResource(R.string.cancel)) } },
    )
    val tuning by model.tuning.collectAsStateWithLifecycle()
    val missingTelemetry by model.unavailableTelemetry.collectAsStateWithLifecycle()
    LaunchedEffect(job.phase, job.connected, busy) {
        if (job.identity?.workType == WorkType.FDM && job.connected && !busy && tuning == null && error == null &&
            job.phase in setOf(JobPhase.WORKING, JobPhase.PAUSED)) model.refreshTuning()
    }
    val startReview by model.startReview.collectAsStateWithLifecycle()
    var reviewAfterPrepare by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(job.phase, job.connected, job.identity, busy, error, reviewAfterPrepare) {
        val expected = reviewAfterPrepare
        if (expected != null && !busy) {
            if (error != null || !job.connected && job.phase != JobPhase.EMPTY) reviewAfterPrepare = null
            else if (job.phase == JobPhase.READY && job.identity?.originalSha256 == expected) {
                reviewAfterPrepare = null
                if (job.identity?.workType == WorkType.FDM) model.reviewStart() else model.reviewMachining()
            }
        }
    }
    var selectionError by remember { mutableStateOf<String?>(null) }
    val unavailableSelection = stringResource(R.string.file_print_workflow_unavailable)
    LaunchedEffect(state.pendingPrint) {
        val request = state.pendingPrint ?: return@LaunchedEffect
        // Consume before admission or connection: recreation/reconnect cannot replay a Print tap.
        consumePrintRequest()
        if (busy || hasRecord || !connectionsAllowed || job.identity != null || request.job.identity.workType != type) {
            selectionError = unavailableSelection
        } else {
            selectionError = null
            connect {
                reviewAfterPrepare = request.job.identity.originalSha256
                model.prepare(request.job.directory, request.bedMode, request.job.identity)
            }
        }
    }
    val startBedMode by model.startBedMode.collectAsStateWithLifecycle()
    val selectedFile = state.jobs.firstOrNull { it.identity == job.identity }
    val identity = job.identity
    if (identity != null && identity.workType != WorkType.FDM) {
        Column(Modifier.fillMaxSize()) {
            banner()
            if (recoveryMode && job.phase == JobPhase.READY || !job.connected && job.phase == JobPhase.UNKNOWN) {
                MachiningRecovery(model, job, busy, error, type == identity.workType, connectionsAllowed,
                    inspect = { connect { model.inspectRecovery() } }, discard = { confirmDecline = true })
            } else MachiningJobScreen(model, job, selectedFile, busy, error, home, type == identity.workType) {
                progressDetails()
                batchControl()
            }
        }
        return
    }
    var returnToDetail by rememberSaveable(job.identity?.originalSha256) { mutableStateOf(false) }
    startReview?.let { review ->
        StartReviewDialog(review, selectedFile?.displayName ?: job.identity?.fileName.orEmpty(), busy,
            cancel = { model.cancelStartReview(); returnToDetail = true }, proceed = model::continueStartReview)
    }
    if (returnToDetail && selectedFile != null && job.connected && job.phase == JobPhase.READY && !recoveryMode && startReview == null) {
        FileDetailDialog(selectedFile.displayName, selectedFile.directory.resolve("original.gcode"),
            selectedFile.identity.originalBytes, selectedFile.modified, selectedFile.metadata,
            dismiss = { returnToDetail = false; model.close() }, initialBedMode = startBedMode) { mode ->
            StockPrimaryButton({
                returnToDetail = false
                model.reviewStart(mode)
            }, Modifier.fillMaxWidth().height(92.dp), enabled = !busy) { Text(stringResource(R.string.stock_print)) }
        }
        return
    }
    LaunchedEffect(job.phase, startReview) {
        if (job.phase != JobPhase.READY || startReview != null) returnToDetail = false
    }
    var adjustmentsOpen by remember(job.identity) { mutableStateOf(false) }
    var adjustmentTab by remember(job.identity) { mutableIntStateOf(0) }
    var temperatureInput by remember(job.identity) { mutableStateOf<Int?>(null) }
    val temperatureAllowed = tuning != null && !busy && job.connected &&
        !job.emergencyStopReported && job.phase in setOf(JobPhase.WORKING, JobPhase.PAUSED)
    LaunchedEffect(temperatureAllowed, missingTelemetry, temperatureInput) {
        if (!temperatureAllowed || (if (temperatureInput == 2) PrintTelemetry.BED else PrintTelemetry.NOZZLES) in missingTelemetry)
            temperatureInput = null
    }
    temperatureInput?.let { index ->
        val values = tuning
        val allowed = temperatureAllowed && (if (index == 2) PrintTelemetry.BED else PrintTelemetry.NOZZLES) !in missingTelemetry
        if (allowed) {
            val current = if (index == 2) values!!.bed.zones.single { it.index == 0 }.targetTemperature
                else values!!.fdm.extruders.single { it.index == index }.targetTemperature.toInt()
            val range = if (index == 2) 0..110 else values.nozzleRange
            val title = stringResource(when (index) { 0 -> R.string.stock_left_temp; 1 -> R.string.stock_right_temp; else -> R.string.stock_bed_temp })
            TextKeyboard(title, current.toString(), "",
                valid = { it.toIntOrNull() != null }, onDismiss = { temperatureInput = null },
                onDone = { text ->
                    temperatureInput = null
                    val target = text.toInt().coerceIn(range)
                    if (index == 2) model.setBedTemperature(target) else model.setNozzleTemperature(index, target)
                }, numeric = true)
        }
    }
    Column(Modifier.fillMaxSize()) {
        banner()
        if (job.identity == null) {
            idleControls()
            (selectionError ?: error)?.let { Text(it, Modifier.padding(horizontal = 24.dp), color = MaterialTheme.colorScheme.error) }
            Box(Modifier.weight(1f)) {
                JobLibraryScreen(state, import, remove, cancel, rename, removeAll, modificationAllowed = !busy && !hasRecord, tools = { dismiss ->
            OutlinedButton(onClick = { dismiss(); connect { model.inspectRecovery() } },
                enabled = !busy && !job.connected && connectionsAllowed) {
                Text(stringResource(R.string.check_controller_recovery))
            }
            if (declineAvailable) OutlinedButton(onClick = { dismiss(); confirmDecline = true }, enabled = !busy) {
                Text(stringResource(R.string.decline_recovery))
            }
            if (hasRecord || job.connected) OutlinedButton({ dismiss(); model.close() }, enabled = !(busy && recoveryMode)) { Text(stringResource(if (LocalManagedConnection.current) R.string.maintenance_back else R.string.close_print_connection)) }
            }) { file, bedMode ->
                    StockPrimaryButton(onClick = { selectionError = null; connect { reviewAfterPrepare = file.identity.originalSha256; model.prepare(file.directory, bedMode, file.identity) } }, modifier = Modifier.fillMaxWidth().height(92.dp), enabled = !busy && !state.busy && !hasRecord && connectionsAllowed && file.identity.workType == type && file.metadata.matchesWorkType(type)) {
                        Text(stringResource(if (type == WorkType.FDM) R.string.stock_print else R.string.stock_next))
                    }
                }
            }
        } else {
            val terminal = job.phase in setOf(JobPhase.COMPLETED, JobPhase.STOPPED)
            PrintActionDialogs(model, home) { pause, resume, stop, canStop ->
            StockPrintScreen(job, selectedFile, tuning, missingTelemetry, model.observedSeconds,
                { model.displayProgress(job) }, busy, canStop,
                home,
                pause, resume, stop, if (recoveryMode) null else ({ model.reviewStart() }),
                settings = { adjustmentTab = 0; adjustmentsOpen = true; model.refreshTuning() },
                temperature = { temperatureInput = it }, again = model::printAgain, next = model::close, complete = { model.close(); home() },
                nozzleSlots = model.nozzleSlots.collectAsStateWithLifecycle().value,
                notices = {
                    JobIssueNotice(job, tuning, !busy && !adjustmentsOpen && startReview == null, {
                        adjustmentTab = 8
                        adjustmentsOpen = true
                        if (!job.idleRunout) model.refreshTuning()
                    }, stop = stop.takeIf { canStop })
                    if (missingTelemetry.isNotEmpty()) Text(stringResource(R.string.live_telemetry_unavailable))
                    if (job.phase in setOf(JobPhase.UNKNOWN, JobPhase.FAILED) && error == null && job.error == null)
                        Text(stringResource(R.string.connection_error), color = MaterialTheme.colorScheme.error)
                    (error ?: job.error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (!terminal && !job.connected) {
                        OutlinedButton({ connect { model.inspectRecovery() } }, enabled = !busy && connectionsAllowed) {
                            Text(stringResource(R.string.check_controller_recovery))
                        }
                    }
                    if (recoveryAvailable) Button(model::recover, enabled = !busy && job.connected && !job.emergencyStopReported) {
                        Text(stringResource(if (job.recoveryRefused) R.string.retry_recovery else R.string.recover_print))
                    }
                    if (!job.connected || job.phase == JobPhase.READY || job.emergencyStopReported) OutlinedButton(model::close,
                        enabled = !(busy && recoveryMode)) {
                        Text(stringResource(if (LocalManagedConnection.current) R.string.maintenance_back else R.string.close_print_connection))
                    }
                    if (declineAvailable) OutlinedButton({ confirmDecline = true }, enabled = !busy) { Text(stringResource(R.string.decline_recovery)) }
                }, fixtures = { if (!terminal) { progressDetails(); batchControl(); recoveryFixtures(); reports() } })
            }
            if (adjustmentsOpen && !terminal && !job.emergencyStopReported) StockFullscreenDialog({ adjustmentsOpen = false }) {
                PrintAdjustments(tuning, busy, job.connected && !job.emergencyStopReported && job.phase in setOf(JobPhase.WORKING, JobPhase.PAUSED),
                    error, model, refillFixtures, adjustmentTab, { adjustmentTab = it }, { adjustmentsOpen = false })
            }
        }
    }
}

@Composable
internal fun duration(seconds: Long): String = if (seconds < 3600)
    stringResource(R.string.stock_time_minute_second, seconds / 60, seconds % 60)
else stringResource(R.string.stock_time_hour_minute, seconds / 3600, seconds / 60 % 60)
