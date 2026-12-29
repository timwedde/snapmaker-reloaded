package dev.snapmaker.reloaded.touchscreen

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.job.FdmSetupKey
import dev.snapmaker.reloaded.job.FdmSetupMilestone
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.machine.DashboardState
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.touchscreen.jobs.FdmSetupPreferences
import dev.snapmaker.reloaded.touchscreen.machining.*

internal data class HomeGuide(val serial: Long, val head: ModuleInfo, val plan: MachiningSetup?) {
    val key = plan?.key ?: "$serial:13:${head.serialNumber}"
    val route = if (plan == null) "setup" else "machiningSetup"
}

internal fun homeGuide(serial: Long, modules: List<ModuleInfo>): HomeGuide? {
    val head = modules.activeHead() ?: return null
    if (serial <= 0 || head.serialNumber <= 0) return null
    val plan = if (head.deviceId == 13) null else MachiningSetup.from(serial, modules) ?: return null
    return HomeGuide(serial, head, plan)
}

internal fun DashboardState.idleGuide(): HomeGuide? {
    val machine = snapshot ?: return null
    if (connection != ConnectionState.CONNECTED || controllerState?.mode != ControllerMode.IDLE ||
        controllerState?.motionQueued != false || !faults?.faults.isNullOrEmpty() ||
        !faults?.restrictions.isNullOrEmpty()) return null
    val guide = homeGuide(machine.product.serialNumber, machine.modules) ?: return null
    if (guide.head.deviceId in aimingHeads && machine.laserLocks[guide.head.key]?.enabled == true) return null
    return guide
}

private enum class GuideOffer { START, RESUME }

private suspend fun HomeGuide.offer(context: Context): GuideOffer? {
    if (plan == null) {
        return when (FdmSetupPreferences(context).read(FdmSetupKey(serial, head.serialNumber))) {
            FdmSetupMilestone.NONE -> GuideOffer.START
            FdmSetupMilestone.COMPLETE -> null
            else -> GuideOffer.RESUME
        }
    }
    val prefs = context.getSharedPreferences("machining-setup", Context.MODE_PRIVATE)
    return when (plan.resume(prefs.getString(plan.key, null), prefs.getString(plan.configurationKey, null))) {
        SetupStep.COMPLETE -> null
        SetupStep.CAMERA -> GuideOffer.RESUME
        else -> GuideOffer.START
    }
}

@Composable
internal fun HomeJob.availableForSetup(): Boolean {
    val busy by owner.busy.collectAsStateWithLifecycle()
    val retained by owner.hasRecord.collectAsStateWithLifecycle()
    val recovery by owner.recoveryMode.collectAsStateWithLifecycle()
    return !busy && !retained && !recovery && state.identity == null && state.phase == JobPhase.EMPTY &&
        !state.emergencyStopReported
}

@Composable
internal fun HomeGuidePrompt(guide: HomeGuide, dismiss: () -> Unit, open: () -> Unit) {
    val context = LocalContext.current
    var offer by remember(guide) { mutableStateOf<GuideOffer?>(null) }
    LaunchedEffect(guide) {
        offer = try { guide.offer(context) } catch (_: IllegalStateException) { null }
        if (offer == null) dismiss()
    }
    val prompt = offer ?: return
    StockAlertDialog(onDismissRequest = dismiss,
        title = { Text(moduleName(guide.head.deviceId)) },
        text = { Text(stringResource(if (prompt == GuideOffer.START) R.string.home_setup_new else R.string.home_setup_resume)) },
        confirmButton = { StockPrimaryButton(open) { Text(stringResource(R.string.home_guide)) } },
        dismissButton = { StockSecondaryButton(dismiss) { Text(stringResource(R.string.home_setup_later)) } })
}
