package dev.snapmaker.reloaded.touchscreen

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import dev.snapmaker.reloaded.touchscreen.motion.AmbientBackground
import dev.snapmaker.reloaded.touchscreen.remote.HomeLubanButton
import dev.snapmaker.reloaded.touchscreen.remote.LubanOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.touchscreen.jobs.JobThumbnail
import dev.snapmaker.reloaded.touchscreen.jobs.StoredJob
import dev.snapmaker.reloaded.touchscreen.jobs.displayProgress
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.job.JobState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.touchscreen.jobs.PrintActionDialogs
import dev.snapmaker.reloaded.touchscreen.jobs.HomeInterruption
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import dev.snapmaker.reloaded.touchscreen.machining.cncHeads
import dev.snapmaker.reloaded.job.JobPhase

data class HomeJob(val owner: PrintOwner, val state: JobState)

@Composable
fun HomeScreen(machineName: String, luban: LubanOwner?, files: List<StoredJob>, headId: Int?,
    job: HomeJob?, dialogsAllowed: Boolean, control: () -> Unit, calibration: () -> Unit,
    settings: () -> Unit, about: () -> Unit, start: () -> Unit, assistance: () -> Unit) {
    if (job != null && dialogsAllowed) {
        val recovery by job.owner.recoveryAvailable.collectAsStateWithLifecycle()
        if (recovery && !job.state.recoveryRefused) HomeRecovery(job.owner, start)
        else HomeInterruption(job.owner, job.state, start)
    }
    Box(Modifier.fillMaxSize()) {
        AmbientBackground()
        Column(Modifier.fillMaxSize().padding(horizontal = 48.dp)) {
            Row(Modifier.fillMaxWidth().height(132.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(onClick = stockClick(about), modifier = Modifier.size(68.dp), shape = RoundedCornerShape(24.dp), color = Color(0x1AECE9F7)) {
                    Box(contentAlignment = Alignment.Center) { Icon(painterResource(R.drawable.stock_about), stringResource(R.string.settings_about), Modifier.size(38.dp, 28.dp), tint = Color.White) }
                }
                Spacer(Modifier.width(18.dp))
                Text(machineName, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    IconButton(stockClick(settings), Modifier.size(68.dp)) {
                        Icon(painterResource(if (wifiLinked()) R.drawable.stock_wifi else R.drawable.home_wifi_offline),
                            stringResource(R.string.settings_wifi), Modifier.size(68.dp), tint = Color.Unspecified)
                    }
                    luban?.let { HomeLubanButton(it) }
                    IconButton(stockClick(assistance), Modifier.size(68.dp)) {
                        Icon(painterResource(R.drawable.ic_a400_home_replace_model), stringResource(R.string.stock_module_assistant),
                            Modifier.size(68.dp), tint = Color.Unspecified)
                    }
                }
            }
            Row(Modifier.weight(1f).padding(top = 16.dp, bottom = 48.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Column(Modifier.width(240.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    HomeTile(R.drawable.stock_control, stringResource(R.string.stock_home_control), control, Modifier.weight(1f))
                    val cnc = headId in cncHeads
                    HomeTile(if (cnc) R.drawable.ic_a400_tools_68x68 else R.drawable.stock_calibration,
                        stringResource(if (cnc) R.string.stock_home_tool else R.string.stock_home_calibration),
                        calibration, Modifier.weight(1f))
                    HomeTile(R.drawable.stock_settings, stringResource(R.string.stock_home_settings), settings, Modifier.weight(1f), top = 32)
                }
                Surface(Modifier.weight(1f).fillMaxHeight(), shape = RoundedCornerShape(24.dp),
                    color = Color(0x1AE9EBF7), border = BorderStroke(2.dp, Color(0x1ACCD5DF))) {
                    if (job?.state?.identity != null) {
                        PrintingHome(job, files.firstOrNull { it.identity == job.state.identity }, dialogsAllowed, start)
                    } else Box(Modifier.fillMaxSize()) {
                        val artwork = when (headId) {
                            1, 15 -> R.drawable.ic_a400_home_cnc_pic
                            2, 14 -> R.drawable.ic_a400_home_laser_pic
                            19 -> R.drawable.ic_a400_home_laser_20w_pic
                            20 -> R.drawable.ic_a400_home_laser_40w_pic
                            23 -> R.drawable.ic_a400_home_laser_2w_pic
                            0, 13 -> R.drawable.stock_home_fdm
                            else -> null
                        }
                        if (artwork != null) Image(painterResource(artwork), null,
                            Modifier.align(Alignment.TopEnd).padding(end = 23.dp).size(430.dp), contentScale = ContentScale.Fit)
                        Column(Modifier.align(Alignment.TopStart).padding(start = 48.dp, top = 60.dp)) {
                            Image(painterResource(R.drawable.stock_slogan), "Artisan",
                                Modifier.width(419.dp).height(213.dp), contentScale = ContentScale.Fit)
                            Text(stringResource(R.string.stock_home_subtitle), Modifier.padding(top = 40.dp),
                                style = MaterialTheme.typography.bodyLarge, color = Color(0xFFC9C9C9))
                        }
                        StockPrimaryButton(start, Modifier.align(Alignment.BottomEnd).padding(48.dp).width(230.dp).height(96.dp)) {
                            Text(stringResource(R.string.stock_start), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeTile(icon: Int, title: String, click: () -> Unit, modifier: Modifier, top: Int = 36) {
    Surface(stockClick(click), modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = Color(0x1AECE9F7)) {
        Column(Modifier.padding(start = 48.dp, top = top.dp), verticalArrangement = Arrangement.Top) {
            Icon(painterResource(icon), null, Modifier.size(68.dp), tint = Color.White)
            Text(title, Modifier.padding(top = 13.dp), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Normal)
        }
    }
}

@Composable
private fun wifiLinked(): Boolean {
    val manager = LocalContext.current.getSystemService(ConnectivityManager::class.java)
    fun linked() = manager.getNetworkCapabilities(manager.activeNetwork)
        ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    var connected by remember(manager) { mutableStateOf(linked()) }
    DisposableEffect(manager) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                connected = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            }
            override fun onLost(network: Network) { connected = linked() }
        }
        manager.registerDefaultNetworkCallback(callback)
        onDispose { manager.unregisterNetworkCallback(callback) }
    }
    return connected
}

@Composable
private fun PrintingHome(job: HomeJob, file: StoredJob?, dialogsAllowed: Boolean, view: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            if (file != null) JobThumbnail(file, 352.dp)
            if (dialogsAllowed && job.state.connected) {
                Row(Modifier.align(Alignment.TopEnd).padding(top = 64.dp, end = 48.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    HomePrintControls(job, view)
                }
            }
        }
        Surface(onClick = stockClick(view), modifier = Modifier.fillMaxWidth().height(132.dp),
            color = Color(0x1AE9EBF7), border = BorderStroke(2.dp, Color(0x1ACCD5DF)),
            shape = RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp)) {
            HomeProgressSummary(job.owner, job.state, file?.displayName ?: job.state.identity?.fileName.orEmpty())
        }
    }
}

@Composable
private fun HomeProgressSummary(owner: PrintOwner, jobState: JobState, fileName: String) {
    val progress = owner.displayProgress(jobState)
    Row(Modifier.padding(start = 29.dp, end = 32.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(102.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(progress = { progress.fraction }, modifier = Modifier.fillMaxSize(),
                color = Color(0xFF62C864), trackColor = Color(0xFF6E6E6E), strokeWidth = 6.dp)
            Text(progress.label, fontSize = 28.sp, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f).padding(horizontal = 18.dp)) {
            Text(fileName, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 525.dp),
                style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(progress.subtitle, Modifier.padding(top = 4.dp), color = Color(0xFFC9C9C9), fontSize = 20.sp)
        }
        Text(stringResource(R.string.stock_view), fontSize = 24.sp)
        Icon(painterResource(R.drawable.stock_settings_forward), null, Modifier.size(68.dp))
    }
}

@Composable
private fun HomePrintControls(job: HomeJob, view: () -> Unit) {
    val busy by job.owner.busy.collectAsStateWithLifecycle()
    PrintActionDialogs(job.owner, home = {}) { pause, resume, stop, canStop ->
        val paused = job.state.phase == JobPhase.PAUSED
        if (job.state.phase == JobPhase.WORKING || paused) {
            HomePrintButton(if (paused) R.drawable.stock_print_icon_a400_resume else R.drawable.stock_print_icon_a400_pause,
                stringResource(if (paused) R.string.stock_resume else R.string.stock_pause),
                !busy && !job.state.emergencyStopReported, when {
                    !paused -> pause
                    job.state.identity?.workType == WorkType.FDM -> resume
                    else -> { { job.owner.reviewMachining(); view() } }
                })
        }
        if (canStop) HomePrintButton(R.drawable.stock_print_icon_a400_stop, stringResource(R.string.stock_stop),
            enabled = true, action = stop)
    }
}

@Composable
private fun HomePrintButton(icon: Int, label: String, enabled: Boolean, action: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val stop = icon == R.drawable.stock_print_icon_a400_stop
    val background = when {
        !enabled -> Modifier.background(Color(0x1AFFFFF4), CircleShape)
        stop -> Modifier.pressBackground(interaction.pressState(), CircleShape, SolidColor(Color(0x1AFFFFF4)), SolidColor(Color(0x4DD0021B)))
        else -> Modifier.pressBackground(interaction.pressState(), CircleShape, StockBlueGradient, StockPressedBlueGradient)
    }
    IconButton(stockClick(action), Modifier.size(96.dp).then(background), enabled = enabled, interactionSource = interaction) {
        Icon(painterResource(icon), label, Modifier.size(68.dp), tint = when {
            !enabled -> Color(0xFF6E6E6E)
            stop -> Color(0xFFD0021B)
            else -> Color.White
        })
    }
}

@Composable
private fun HomeRecovery(owner: PrintOwner, openPrint: () -> Unit) {
    val available by owner.recoveryAvailable.collectAsStateWithLifecycle()
    val decline by owner.declineAvailable.collectAsStateWithLifecycle()
    val busy by owner.busy.collectAsStateWithLifecycle()
    val file by owner.state.collectAsStateWithLifecycle()
    if (!available || !file.connected || file.emergencyStopReported || busy) return
    val machining = file.identity?.workType != WorkType.FDM
    var discard by remember(file.identity) { mutableStateOf(false) }
    StockAlertDialog(onDismissRequest = { if (discard) discard = false else openPrint() },
        title = { Text(stringResource(if (discard) R.string.decline_recovery_title else if (machining) R.string.mr_title else R.string.recover_print)) },
        text = { Text(if (discard) stringResource(R.string.decline_recovery_help) else file.identity?.fileName.orEmpty()) },
        confirmButton = {
            TextButton(onClick = stockClick({
                if (discard) owner.declineRecovery() else if (!machining) owner.recover()
                openPrint()
            }), enabled = !discard || decline) {
                Text(stringResource(if (discard) R.string.decline_recovery_confirm else if (machining) R.string.machining_job_review else R.string.stock_resume))
            }
        },
        dismissButton = {
            TextButton(onClick = stockClick({ discard = !discard }), enabled = discard || decline) {
                Text(stringResource(if (discard) R.string.cancel else R.string.decline_recovery))
            }
        })
}
