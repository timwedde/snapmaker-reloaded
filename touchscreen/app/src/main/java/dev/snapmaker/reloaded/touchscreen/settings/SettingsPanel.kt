package dev.snapmaker.reloaded.touchscreen.settings

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import dev.snapmaker.reloaded.touchscreen.StockPopupSurface
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.core.content.edit
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.touchscreen.DashboardViewModel
import dev.snapmaker.reloaded.touchscreen.stockClick
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import java.util.Locale
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.jobs.LocalWorkType
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockSectionLayout
import dev.snapmaker.reloaded.touchscreen.ModuleAssistantContent
import dev.snapmaker.reloaded.touchscreen.idleGuide
import dev.snapmaker.reloaded.touchscreen.collectProjectedWithLifecycle
import dev.snapmaker.reloaded.touchscreen.connectedModuleNames
import dev.snapmaker.reloaded.touchscreen.remote.LubanOwner

internal enum class SettingsSection(val title: Int, val icon: Int) {
    WIFI(R.string.settings_wifi, R.drawable.stock_settings_wifi),
    FIRMWARE(R.string.settings_firmware, R.drawable.stock_settings_firmware),
    MODULES(R.string.stock_module_assistant, R.drawable.stock_modules),
    ABOUT(R.string.settings_about, R.drawable.stock_settings_about),
    REMOTE(R.string.stock_remote, R.drawable.stock_remote),
    MAINTENANCE(R.string.settings_maintenance, R.drawable.stock_maintenance),
}

private val SETTINGS_ICONS = SettingsSection.entries.map { it.icon }

@Composable
internal fun SettingsPanel(owner: AndroidSettingsOwner, luban: LubanOwner?, back: () -> Unit,
    tools: (String) -> Unit, overview: () -> Unit, diagnostics: () -> Unit, section: SettingsSection, selectSection: (SettingsSection) -> Unit, remote: @Composable () -> Unit) {
    val type = LocalWorkType.current
    val state by owner.state.collectAsStateWithLifecycle()
    val app = LocalContext.current.applicationContext
    val model: DashboardViewModel = viewModel()
    val actions: SettingsActions = viewModel()
    val exportUsb = rememberUsbExport(actions, owner.appVersion, model.state)
    val preferences = remember { app.getSharedPreferences("developer", 0) }
    var developer by remember { mutableStateOf(preferences.getBoolean("overlay", false)) }
    val sections = SettingsSection.entries
    Box(Modifier.fillMaxSize()) {
        StockSectionLayout(sections.map { stringResource(it.title) }, section.ordinal, { selectSection(sections[it]) },
            title = stringResource(R.string.stock_home_settings), back = back,
            icons = SETTINGS_ICONS, contentPadding = PaddingValues(0.dp)) {
            val fixedHeader = section == SettingsSection.ABOUT
            if (section == SettingsSection.MODULES) SettingsModulesTab(model, tools, type)
            else Column(Modifier.fillMaxSize().then(if (fixedHeader) Modifier else Modifier.verticalScroll(key(section) { rememberScrollState() }))) {
                if (state.failure) {
                    Text(stringResource(R.string.settings_failure), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = stockClick(owner::clearFailure)) { Text(stringResource(R.string.settings_dismiss)) }
                }
                when (section) {
                    SettingsSection.WIFI -> WifiSettingsPanel()
                    SettingsSection.FIRMWARE -> FirmwareSettingsPanel(rememberSettingsProduct(model, luban))
                    SettingsSection.MODULES -> Unit // Uses the full panel above.
                    SettingsSection.REMOTE -> remote()
                    SettingsSection.MAINTENANCE -> {
                        SettingsHeaderWithMore(section, dividerBelow = true) { close ->
                            val fdm = type == WorkType.FDM
                            SettingsMenuRow(stringResource(if (fdm) R.string.fdm_setup_title else R.string.machining_setup_title),
                                onClick = { close(); tools(if (fdm) "setup" else "machiningSetup") })
                            SettingsMenuRow(stringResource(R.string.emergency_title), onClick = { close(); tools("emergency") })
                        }
                        if (type == WorkType.FDM)
                            MaintenanceRow(stringResource(R.string.maintenance_offsets_tab)) { tools("parameters") }
                        if (type == WorkType.LASER)
                            MaintenanceRow(stringResource(R.string.machining_laser_parameters)) { tools("laserParameters") }
                        MaintenanceRow(stringResource(R.string.machine_information_title)) { tools("machineInformation") }
                        MaintenanceRow(stringResource(R.string.settings_action_reset)) { actions.dialog = SettingsAction.RESET }
                    }
                    SettingsSection.ABOUT -> {
                        val product = rememberSettingsProduct(model, luban)
                        LaunchedEffect(actions) { actions.refreshStorage() }
                        var editName by rememberSaveable { mutableStateOf(false) }
                        SettingsHeaderWithMore(section) { close ->
                            SettingsMenuRow(stringResource(R.string.overview), onClick = { close(); overview() })
                            SettingsMenuRow(stringResource(R.string.diagnostics), onClick = { close(); diagnostics() })
                            SettingsMenuRow(stringResource(R.string.settings_app_version_label), owner.appVersion)
                            if (product == null) Text(stringResource(R.string.settings_about_disconnected), Modifier.padding(48.dp), color = Color(0xFF6E6E6E))
                            else {
                                SettingsMenuRow(stringResource(R.string.settings_controller_version_label), product.firmwareVersion)
                                SettingsMenuRow(stringResource(R.string.settings_hardware_label), product.hardwareVersion.toString())
                            }
                        }
                        if (editName) TextKeyboard(title = "", initial = state.machineName,
                            help = "", maxLength = 32, valid = MachineName::valid,
                            onDismiss = { editName = false }, onDone = { owner.setMachineName(it); editName = false })
                        AboutList {
                            SettingsInfoRow(stringResource(R.string.settings_machine_name), state.machineName, edit = true, onClick = { editName = true })
                            SettingsInfoRow(stringResource(R.string.stock_about_model), stringResource(R.string.stock_about_model_value))
                            SettingsInfoRow(stringResource(R.string.stock_about_area), stringResource(R.string.stock_about_area_value))
                            val network = rememberAboutNetwork()
                            SettingsInfoRow(stringResource(R.string.stock_about_ip), network.first)
                            SettingsInfoRow(stringResource(R.string.stock_about_mac), network.second.uppercase(Locale.ROOT))
                            val serial = product?.productSerialNumber?.takeIf { it.length >= 4 }
                            SettingsInfoRow(stringResource(R.string.settings_details_serial), serial?.dropLast(4) ?: "N/A")
                            SettingsInfoRow(stringResource(R.string.settings_action_verify), serial?.takeLast(4) ?: "N/A")
                            SettingsInfoRow(stringResource(R.string.settings_details_storage), actions.storage)
                            ExportLogsRow(exportUsb) { actions.runAction(SettingsAction.LUBAN, owner.appVersion, model.state) }
                            Box(Modifier.fillMaxWidth().height(126.dp).clickable(onClick = stockClick({ actions.dialog = SettingsAction.CLEAR }))
                                .padding(horizontal = 48.dp), contentAlignment = Alignment.CenterStart) {
                                Text(stringResource(R.string.settings_action_clear), color = Color(0xFFD0021B), fontSize = 28.sp)
                            }
                        }
                    }
                }
            }
        }
        var previous by remember { mutableLongStateOf(0L) }
        var taps by remember { mutableIntStateOf(0) }
        Box(Modifier.offset(x = 100.dp).size(250.dp, 132.dp).clickable(
            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
            indication = null) {
            val now = SystemClock.elapsedRealtime()
            taps = if (now - previous < 500) taps + 1 else 1
            previous = now
            if (taps == 5) { taps = 0; actions.dialog = SettingsAction.DEVELOPER }
        })
        if (developer) DeveloperOverlay(model, Modifier.align(Alignment.TopEnd))
        SettingsDialogs(actions, model.state, owner.appVersion, developer) {
            developer = !developer
            preferences.edit { putBoolean("overlay", developer) }
        }
    }
}

@Composable
private fun rememberSettingsProduct(model: DashboardViewModel, luban: LubanOwner?): ProductInfo? {
    val lubanProduct = luban?.product?.collectAsStateWithLifecycle()?.value
    val snapshotProduct by model.state.collectProjectedWithLifecycle { it.snapshot?.product }
    return lubanProduct ?: snapshotProduct
}

@Composable
private fun SettingsModulesTab(model: DashboardViewModel, tools: (String) -> Unit, type: WorkType) {
    val modules by model.state.collectProjectedWithLifecycle { it.snapshot?.modules.orEmpty() }
    val canReplaceHotend = dev.snapmaker.reloaded.touchscreen.Connections.simulated ||
        modules.any { it.deviceId == 13 && it.status == 2 }
    val setup by model.state.collectProjectedWithLifecycle { it.idleGuide() }
    ModuleAssistantContent(connectedModuleNames(modules), hotendEnabled = true,
        guide = setup?.let { guide -> { tools(guide.route) } },
        openHotend = { tools("hotendReplacement") }, canReplaceHotend = type == WorkType.FDM && canReplaceHotend,
        replaceModule = if (dev.snapmaker.reloaded.touchscreen.Connections.simulated) null else ({ tools("moduleReplacement") }))
}

@Composable
private fun DeveloperOverlay(model: DashboardViewModel, modifier: Modifier) {
    val dashboard by model.state.collectAsStateWithLifecycle()
    var position by remember { mutableStateOf(IntOffset.Zero) }
    val diagnostics = dashboard.diagnostics
    Text("${dashboard.connection} · ${dashboard.controllerState?.mode ?: "—"}" +
        " · ${diagnostics.completedQueries} / ${diagnostics.lastQueryDurationMs ?: "—"} ms",
        modifier.offset { position }
            .pointerInput(Unit) {
                detectDragGestures { change, distance ->
                    change.consume()
                    position += IntOffset(distance.x.toInt(), distance.y.toInt())
                }
            }.background(Color.Black.copy(alpha = .8f)).padding(12.dp),
        color = Color.White, fontSize = 18.sp)
}

@Composable
private fun AboutList(content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    var entering by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { entering = false }
    val visible = entering || scroll.isScrollInProgress
    val alpha by animateFloatAsState(
        if (visible) 1f else 0f,
        animationSpec = if (visible) tween(0) else tween(250, delayMillis = 300),
        label = "About scrollbar"
    )
    Column(Modifier.fillMaxSize().drawWithContent {
        drawContent()
        if (alpha > 0f && scroll.maxValue > 0) {
            val scale = size.height / (size.height + scroll.maxValue)
            val width = 4.dp.toPx()
            drawRect(Color(0xFF6E6E6E), Offset(size.width - width, scroll.value * scale),
                Size(width, size.height * scale), alpha)
        }
    }.padding(bottom = 28.dp).verticalScroll(scroll), content = content)
}

@Composable
private fun SettingsHeaderWithMore(section: SettingsSection, dividerBelow: Boolean = false,
                                   content: @Composable (close: () -> Unit) -> Unit) {
    var expanded by remember(section) { mutableStateOf(false) }
    val close = { expanded = false }
    StockSettingsHeader(stringResource(section.title), dividerBelow = dividerBelow) {
        Box {
            val more = stringResource(R.string.settings_details_more)
            IconButton(onClick = stockClick({ expanded = true }), modifier = Modifier.size(92.dp)) {
                Icon(painterResource(R.drawable.stock_settings_more), more, Modifier.size(50.dp), tint = Color(0xFF6E6E6E))
            }
            DropdownMenu(expanded, close, Modifier.width(760.dp), shape = RoundedCornerShape(12.dp),
                containerColor = Color(0xFF2E2E2E)) {
                content(close)
            }
        }
    }
}

@Composable
private fun MaintenanceRow(label: String, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(124.dp).clickable(onClick = stockClick(onClick))) {
        Row(Modifier.fillMaxSize().padding(horizontal = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), fontSize = 28.sp, color = Color(0xFFC9C9C9))
            Icon(painterResource(R.drawable.stock_settings_forward), null, Modifier.size(68.dp), tint = Color(0xFF6E6E6E))
        }
        Box(Modifier.align(Alignment.BottomStart)) { StockSettingsDivider(48.dp) }
    }
}

@Composable
private fun ExportLogsRow(exportUsb: () -> Unit, exportLuban: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().height(126.dp).clickable(onClick = stockClick({ expanded = true }))
            .padding(start = 48.dp, end = 28.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.settings_details_logs), Modifier.weight(1f), fontSize = 28.sp, color = Color(0xFFC9C9C9))
            Text(stringResource(R.string.settings_details_export), fontSize = 28.sp, color = Color(0xFF6E6E6E))
            Icon(painterResource(R.drawable.stock_settings_dropdown), null,
                Modifier.size(68.dp).rotate(if (expanded) 180f else 0f), tint = Color.White)
        }
        if (expanded) {
            val offset = with(LocalDensity.current) { IntOffset((-48).dp.roundToPx(), (-224).dp.roundToPx()) }
            StockPopupSurface({ expanded = false }, Modifier.size(360.dp, 218.dp),
                Alignment.TopEnd, offset, shadowElevation = 8.dp) {
                listOf(R.string.settings_action_usb to exportUsb, R.string.settings_action_luban to exportLuban).forEach { (label, action) ->
                    Box(Modifier.fillMaxWidth().height(109.dp).clickable(onClick = stockClick({ expanded = false; action() }))
                        .padding(horizontal = 48.dp), contentAlignment = Alignment.CenterStart) {
                        Text(stringResource(label), color = Color.White, fontSize = 28.sp)
                    }
                }
            }
        }
    }
    StockSettingsDivider(48.dp)
}

@Composable
private fun SettingsMenuRow(label: String, value: String = "", onClick: (() -> Unit)? = null) {
    SettingsInfoRow(label, value, height = 104.dp, onClick = onClick)
}

@Composable
private fun SettingsInfoRow(label: String, value: String, edit: Boolean = false,
                            height: Dp = 126.dp, onClick: (() -> Unit)? = null) {
    val clickable = if (onClick == null) Modifier else Modifier.clickable(onClick = stockClick(onClick))
    Row(Modifier.fillMaxWidth().height(height).then(clickable).padding(start = 48.dp, end = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 28.sp, color = Color(0xFFC9C9C9))
        Spacer(Modifier.width(24.dp))
        Text(value, Modifier.weight(1f), fontSize = 28.sp, color = Color(0xFF6E6E6E), textAlign = androidx.compose.ui.text.style.TextAlign.End)
        if (onClick != null) Icon(painterResource(if (edit) R.drawable.stock_settings_edit else R.drawable.stock_settings_forward), null, Modifier.size(68.dp), tint = Color(0xFF6E6E6E))
    }
    StockSettingsDivider(48.dp)
}


/** Same Wi-Fi status as stock About; listen only while the page is displayed. */
@Composable
@Suppress("DEPRECATION")
@android.annotation.SuppressLint("HardwareIds") // Stock About displays this appliance's own network address.
private fun rememberAboutNetwork(): Pair<String, String> {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    fun read(): Pair<String, String> {
        val info = context.getSystemService(android.net.wifi.WifiManager::class.java).connectionInfo
        val ip = info.ipAddress
        return (if (ip == 0) "—" else (0..3).joinToString(".") { ((ip ushr (8 * it)) and 255).toString() }) to
            (info.macAddress?.takeUnless { it == "02:00:00:00:00:00" } ?: "—")
    }
    var network by remember { mutableStateOf(read()) }
    DisposableEffect(context) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: android.content.Intent) { network = read() }
        }
        val filter = android.content.IntentFilter(android.net.wifi.WifiManager.NETWORK_STATE_CHANGED_ACTION).apply {
            addAction(android.net.wifi.WifiManager.WIFI_STATE_CHANGED_ACTION)
        }
        androidx.core.content.ContextCompat.registerReceiver(context, receiver, filter, androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    return network
}
