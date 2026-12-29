package dev.snapmaker.reloaded.touchscreen

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.machine.DashboardState
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.touchscreen.machining.*

internal data class HomeGuide(val head: ModuleInfo, val plan: MachiningSetup) {
    val key get() = plan.key
}

internal fun homeGuide(serial: Long, modules: List<ModuleInfo>): HomeGuide? {
    val plan = MachiningSetup.from(serial, modules) ?: return null
    return HomeGuide(checkNotNull(modules.activeHead()), plan)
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

private fun HomeGuide.offer(context: Context): GuideOffer? {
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
