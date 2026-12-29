package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.touchscreen.StockAlertDialog as AlertDialog
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import dev.snapmaker.reloaded.touchscreen.settings.TextKeyboard
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import dev.snapmaker.reloaded.touchscreen.StockFullscreenDialog
import dev.snapmaker.reloaded.touchscreen.stockClick
import dev.snapmaker.reloaded.touchscreen.settings.StockSettingsSwitch
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.job.FilamentRefillGuidance
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.job.PrintAdjustment
import dev.snapmaker.reloaded.touchscreen.LocalManagedConnection
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.collectProjectedWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt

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

private val ADJUSTMENT_TABS = listOf(
    R.string.stock_print_left_z, R.string.stock_print_right_z, R.string.stock_print_fan,
    R.string.stock_print_left_flow, R.string.stock_print_right_flow, R.string.stock_print_sensor,
    R.string.stock_print_speed, R.string.enclosure_status, R.string.open_filament_refill, R.string.stock_purifier,
)
private val ADJUSTMENT_ICONS = listOf(
    R.drawable.stock_print_setting_left_z_move, R.drawable.stock_print_setting_right_z_move,
    R.drawable.stock_print_setting_fan, R.drawable.stock_print_setting_left_extruder, R.drawable.stock_print_setting_right_extruder,
    R.drawable.stock_print_setting_extruder_filament, R.drawable.stock_print_setting_work_pacing, R.drawable.stock_print_setting_enclosure,
    R.drawable.stock_print_setting_extruder_filament, R.drawable.stock_print_setting_air_purifier,
)
private val ADJUSTMENT_IDLE_ICONS = listOf(
    R.drawable.stock_print_setting_left_z_move_idle,
    R.drawable.stock_print_setting_right_z_move_idle,
    R.drawable.stock_print_setting_fan_idle,
    R.drawable.stock_print_setting_left_extruder_idle,
    R.drawable.stock_print_setting_right_extruder_idle,
    R.drawable.stock_print_setting_extruder_filament_idle,
    R.drawable.stock_print_setting_work_pacing_idle,
    R.drawable.stock_print_setting_enclosure_idle,
    R.drawable.stock_print_setting_extruder_filament_idle,
    R.drawable.stock_print_setting_air_purifier_idle,
)
private val DUAL_ONLY_TABS = setOf(1, 4)
private val PURIFIER_GEARS = listOf(R.string.purifier_low, R.string.purifier_medium, R.string.purifier_high)
private val LIVE_Z_STEPS = listOf(20, 50, 100)
private val LIVE_Z_DIRECTIONS = listOf(1, -1)

@Composable
internal fun PrintAdjustments(values: PrintTuningState?, busy: Boolean, allowed: Boolean, error: String?,
    model: PrintOwner, refillFixtures: @Composable (FilamentRefillGuidance, Boolean, Boolean) -> Unit, tab: Int, selectTab: (Int) -> Unit, close: () -> Unit,
    reviewStart: () -> Unit = { model.reviewStart() }) {
    val accessory by model.accessories.collectAsStateWithLifecycle()
    val job by model.state.collectProjectedWithLifecycle { it.copy(servedThroughLine = null) }
    val filamentRefill by model.filamentRefill.collectAsStateWithLifecycle()
    val unavailableTelemetry by model.unavailableTelemetry.collectAsStateWithLifecycle()
    val selectedTab = tab.coerceIn(ADJUSTMENT_TABS.indices)
    val accessorySelected = selectedTab == 7 || selectedTab == 9
    LaunchedEffect(model, allowed, accessorySelected) {
        // A refresh racing the initial tuning read may be refused. Retry as soon as it settles.
        while (allowed) {
            if (model.refreshAccessories()) {
                if (!accessorySelected) break
                delay(PrintOwner.ACCESSORY_POLL_MS)
            } else if (model.busy.value) {
                model.busy.first { !it }
            } else {
                delay(PrintOwner.ACCESSORY_POLL_MS)
            }
        }
    }
    Row(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).fillMaxHeight().background(Color(0xFF0A0A0A))
            .verticalScroll(rememberScrollState()).padding(horizontal = 48.dp, vertical = 42.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
        Text(stringResource(ADJUSTMENT_TABS[selectedTab]), fontSize = 34.sp, lineHeight = 42.sp, fontWeight = FontWeight.Bold,
            color = Color(0xFF818181))
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (busy) Text(stringResource(R.string.adjustments_pending))
        if (unavailableTelemetry.isNotEmpty()) Text(stringResource(R.string.live_telemetry_unavailable))
        if (!allowed && !job.idleRunout) Text(stringResource(R.string.adjustments_unavailable))
        if (selectedTab == 8) {
            val enabled = !busy && job.canRefill && (job.idleRunout || values != null && PrintTelemetry.NOZZLES !in unavailableTelemetry)
            val active = values?.fdm?.extruders?.singleOrNull { it.activeStatus == 1 }
            if (!job.idleRunout && active == null && !busy) Text(stringResource(R.string.filament_load_no_active_nozzle))
            FilamentRefillControls(filamentRefill, enabled, job.canRefill, model::prepareFilamentRefill, model::loadFilament, refillFixtures)
            if (filamentRefill?.step == dev.snapmaker.reloaded.job.FilamentRefillStep.COMPLETE) {
                Text(stringResource(R.string.print_refill_check))
                StockPrimaryButton({
                    close()
                    when {
                        job.recoveryRefused -> model.recover()
                        job.startRunout -> reviewStart()
                        else -> model.resume()
                    }
                }, enabled = enabled && filamentRefill?.canLoad == true) {
                    Text(stringResource(if (job.recoveryRefused) R.string.retry_recovery else R.string.print_continue))
                }
            }
        } else if (values == null) {
            if (!busy && allowed) Text(stringResource(R.string.adjustments_not_read))
        } else {
            val enabled = !busy && allowed && unavailableTelemetry.isEmpty()
            when (selectedTab) {
                0, 1 -> if (selectedTab < values.extruders) LiveZControls(values, selectedTab, enabled, model::setLiveZOffset)
                2 -> {
                    // Stock converts the controller byte to percent using integer division.
                    val percent = values.fdm.fans.single { it.index == 0 }.speed * 100 / 255
                    AdjustmentEditor(null, listOf(percent), 0..100, "%", enabled, model::setPartCooling)
                }
                3, 4 -> {
                    val extruder = selectedTab - 3
                    if (extruder < values.extruders) key(extruder) {
                        AdjustmentEditor(null, listOf(values.flow[extruder]), PrintAdjustment.FLOW.operatorRange, "%", enabled) {
                            model.setFlow(extruder, it)
                        }
                    }
                }
                5 -> {
                    Spacer(Modifier.height(94.dp))
                    ReportedSwitch(stringResource(R.string.filament_detection), values.filamentDetectionEnabled,
                        enabled, model::setFilamentDetection)
                    Text(stringResource(if (values.filamentDetectionEnabled) R.string.filament_detection_enabled else R.string.filament_detection_disabled))
                }
                6 -> AdjustmentEditor(null, values.feedrate.take(values.extruders),
                    PrintAdjustment.FEEDRATE.operatorRange, "%", enabled, model::setWorkSpeed)
                7, 9 -> AccessoryControls(accessory, enabled, model, selectedTab == 7)
            }
        }
        }
        Column(Modifier.width(580.dp).fillMaxHeight().background(Color.Black)) {
            Row(Modifier.fillMaxWidth().height(132.dp).padding(start = 48.dp, end = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.stock_printing_settings), Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                IconButton(stockClick(close), Modifier.size(68.dp)) {
                    Image(painterResource(R.drawable.ic_white_close_128x128), stringResource(R.string.files_close), Modifier.size(68.dp))
                }
            }
            HorizontalDivider(color = Color(0xFF161616))
            Column(Modifier.verticalScroll(rememberScrollState()).padding(top = 24.dp)) {
                ADJUSTMENT_TABS.forEachIndexed { index, label ->
                    if (job.idleRunout && index != 8 || index == 7 && accessory.enclosure == null && accessory.error == null ||
                        index == 9 && accessory.purifier == null || index in DUAL_ONLY_TABS && values?.extruders == 1) return@forEachIndexed
                    Surface(onClick = stockClick({ selectTab(index) }), color = if (selectedTab == index) Color(0xFF081321) else Color.Black,
                        border = if (selectedTab == index) BorderStroke(4.dp, Color(0xFF1A41F5)) else null,
                        shape = RoundedCornerShape(50.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp).semantics { selected = selectedTab == index }) {
                        Row(Modifier.padding(horizontal = 24.dp, vertical = 16.dp).heightIn(min = 68.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            Image(painterResource(if (selectedTab == index) ADJUSTMENT_ICONS[index] else ADJUSTMENT_IDLE_ICONS[index]), null, Modifier.size(64.dp))
                            Text(stringResource(label), style = MaterialTheme.typography.titleLarge)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReportedSwitch(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 84.dp).padding(start = 4.dp, end = 20.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Text(label, Modifier.weight(1f), fontSize = 28.sp, lineHeight = 34.sp)
        StockSettingsSwitch(label, checked, enabled, change)
    }
}

@Composable
internal fun AccessoryControls(values: PrintAccessories, enabled: Boolean, model: PrintOwner, enclosurePage: Boolean) {
    values.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (values.enclosure == null && values.purifier == null && values.error == null)
        Text(stringResource(R.string.accessories_loading))
    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        if (enclosurePage) values.enclosure?.let { enclosure ->
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (enclosure.doorOpen) Text(stringResource(R.string.door_open), fontSize = 28.sp)
                Image(painterResource(R.drawable.stock_print_enclosure_cover), null, Modifier.size(434.dp, 384.dp))
                EnclosureActions(enclosure, enabled && enclosure.status == 2, model::setEnclosureLight,
                    model::setEnclosureFan, Modifier.padding(top = 32.dp))
            }
        }
        else values.purifier?.let { purifier ->
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (purifier.externalPower) R.string.purifier_power_available else R.string.purifier_power_missing))
                ReportedSwitch(stringResource(R.string.purifier_blower), purifier.fanWorking,
                    enabled && purifier.status == 2 && purifier.externalPower, model::setPurifierEnabled)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PURIFIER_GEARS.forEachIndexed { index, label ->
                        FilterChip(selected = purifier.fanGear == index + 1, onClick = { model.setPurifierGear(index + 1) },
                            enabled = enabled && purifier.status == 2 && purifier.externalPower, label = { Text(stringResource(label)) })
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveZControls(values: PrintTuningState, extruder: Int, enabled: Boolean, apply: (Int, Int) -> Unit) {
    var step by remember(extruder) { mutableIntStateOf(50) }
    val offset = values.liveZ.single { it.extruder == extruder }.millimeters
    val milliunits = (offset * 1000).roundToInt()
    Column(Modifier.fillMaxWidth().padding(top = 95.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val value = stringResource(R.string.print_z_value, offset)
        Text(buildAnnotatedString {
            append(value)
            value.indexOf(' ').takeIf { it >= 0 }?.let { addStyle(SpanStyle(fontSize = 34.sp), it, value.length) }
        }, fontSize = 72.sp, lineHeight = 90.sp, fontWeight = FontWeight.Bold)
        Row(Modifier.padding(top = 84.dp, start = 20.dp, end = 20.dp).fillMaxWidth().height(72.dp).background(Color.Black, RoundedCornerShape(36.dp)).padding(2.dp)) {
            LIVE_Z_STEPS.forEach { amount ->
                Surface(stockClick({ step = amount }), enabled = enabled, shape = RoundedCornerShape(34.dp),
                    modifier = Modifier.weight(1f).fillMaxHeight().semantics { selected = step == amount },
                    color = if (step == amount) Color(0xFF212121) else Color.Transparent) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.z_step, amount / 1000.0), fontSize = 26.sp,
                            color = if (step == amount) Color.White else Color(0xFF818181))
                    }
                }
            }
        }
        Row(Modifier.padding(top = 68.dp), horizontalArrangement = Arrangement.spacedBy(80.dp)) {
            for (direction in LIVE_Z_DIRECTIONS) {
                val target = milliunits + direction * step
                val allowed = enabled && target in -500..500
                val label = stringResource(if (direction > 0) R.string.z_increase else R.string.z_decrease, step / 1000.0)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    IconButton(onClick = stockClick({ apply(extruder, target) }), enabled = allowed, modifier = Modifier.size(120.dp)) {
                        Image(painterResource(when {
                            direction > 0 && allowed -> R.drawable.stock_control_btn_control_up_normal_88x88
                            direction > 0 -> R.drawable.stock_control_btn_control_up_disabled_88x88
                            allowed -> R.drawable.stock_control_btn_control_down_normal_88x88
                            else -> R.drawable.stock_control_btn_control_down_disabled_88x88
                        }), label, Modifier.fillMaxSize())
                    }
                    Text(stringResource(if (direction > 0) R.string.print_z_up else R.string.print_z_down), Modifier.padding(top = 8.dp), fontSize = 24.sp)
                }
            }
        }
    }
}
