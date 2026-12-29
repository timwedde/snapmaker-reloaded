package dev.snapmaker.reloaded.touchscreen

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.ContextCompat
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Page groups follow stock navigation; workflow ownership remains in the service. */
enum class WorkspaceSection { FILES, CONTROL, CALIBRATION, ASSISTANCE }

@Composable
fun StockPageHeader(title: String, back: () -> Unit, height: androidx.compose.ui.unit.Dp = 132.dp, titleWeight: FontWeight = FontWeight.Bold, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().height(height).padding(start = 26.dp, end = 24.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.dp)) {
        IconButton(stockClick(back), Modifier.size(68.dp)) {
            Icon(painterResource(R.drawable.stock_back), stringResource(R.string.stock_back), Modifier.size(68.dp))
        }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium, fontWeight = titleWeight)
        actions()
    }
}

private val StockPillShape = RoundedCornerShape(50.dp)
private val StockPrimaryButtonShape = RoundedCornerShape(111.dp)
private val StockSecondaryButtonShape = RoundedCornerShape(46.dp)
private val StockDialogShape = RoundedCornerShape(16.dp)
private val StockSectionBorderBrush = Brush.linearGradient(
    listOf(Color(0xFF1A41F5), Color(0xFF1A8CF5)),
    start = Offset(0f, Float.POSITIVE_INFINITY),
    end = Offset(Float.POSITIVE_INFINITY, 0f),
)
internal val StockBlueGradient = Brush.horizontalGradient(listOf(Color(0xFF1A41F5), Color(0xFF1A8CF5)))
internal val StockPressedBlueGradient = Brush.horizontalGradient(listOf(Color(0xFF0F278A), Color(0xFF153AC4)))
private val StockFooterShadowColors = listOf(Color.Black, Color.Transparent)

@Composable
fun StockSectionLayout(sections: List<String>, selected: Int, onSelect: (Int) -> Unit,
    title: String? = null, back: (() -> Unit)? = null, icons: List<Int> = emptyList(), contentPadding: PaddingValues = PaddingValues(24.dp), content: @Composable () -> Unit) {
    Row(Modifier.fillMaxSize()) {
        Column(Modifier.width(350.dp).fillMaxHeight()) {
            if (title != null && back != null) StockPageHeader(title, back)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                sections.forEachIndexed { index, label ->
                    val checked = index == selected
                    val select = stockClick({ onSelect(index) })
                    Surface(onClick = select, modifier = Modifier.semantics { this.selected = checked }, shape = StockPillShape,
                        border = if (checked) BorderStroke(4.dp, StockSectionBorderBrush) else null,
                        color = if (checked) Color(0xFF09121F) else MaterialTheme.colorScheme.background,
                        contentColor = if (checked) Color.White else Color(0xFF6E6E6E)) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 100.dp).padding(horizontal = 24.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            icons.getOrNull(index)?.let { Icon(painterResource(it), null, Modifier.size(68.dp)) }
                            Text(label, style = MaterialTheme.typography.titleMedium, lineHeight = 28.sp,
                                fontWeight = if (checked) FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight().background(MaterialTheme.colorScheme.surface).padding(contentPadding)) { content() }
    }
}

private val LocalDecisionFooter = staticCompositionLocalOf { false }

@Composable
fun StockPrimaryButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    disabledBackground: Color = Color(0xFF595A66), content: @Composable RowScope.() -> Unit) {
    if (LocalDecisionFooter.current) {
        TextButton(stockClick(onClick), modifier, enabled = enabled, content = content)
        return
    }
    val interaction = remember { MutableInteractionSource() }
    Button(stockClick(onClick), modifier.heightIn(min = 64.dp).then(
        if (enabled) Modifier.pressBackground(interaction.pressState(), StockPrimaryButtonShape, StockBlueGradient, StockPressedBlueGradient)
        else Modifier.background(disabledBackground, StockPrimaryButtonShape)),
        enabled = enabled, interactionSource = interaction,
        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent, disabledContainerColor = Color.Transparent,
            contentColor = Color.White, disabledContentColor = Color.White),
        shape = StockPrimaryButtonShape, contentPadding = PaddingValues(horizontal = 28.dp, vertical = 14.dp)) {
        ProvideTextStyle(MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)) { content() }
    }
}

@Composable
fun StockSecondaryButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit) {
    if (LocalDecisionFooter.current) {
        TextButton(stockClick(onClick), modifier, enabled = enabled, content = content)
        return
    }
    val interaction = remember { MutableInteractionSource() }
    val outline = if (enabled) Color(0xFFC9C9C9) else Color(0xFF2E2E2E)
    val pressed = interaction.pressState()
    OutlinedButton(stockClick(onClick), modifier.heightIn(min = 64.dp)
        .pressBackground(pressed, StockSecondaryButtonShape, SolidColor(Color.Transparent), SolidColor(Color(0xFF212121))),
        enabled = enabled,
        interactionSource = interaction, shape = StockSecondaryButtonShape, border = BorderStroke(4.dp, outline),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = Color.Transparent,
            contentColor = outline, disabledContentColor = outline),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp)) {
        ProvideTextStyle(MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Normal)) {
            Row(Modifier.graphicsLayer {
                colorFilter = if (pressed.value) ColorFilter.tint(Color(0xFFA6A6A6)) else null
            }, horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically, content = content)
        }
    }
}

@Composable
fun StockAlertDialog(onDismissRequest: () -> Unit, confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier, dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null, text: (@Composable () -> Unit)? = null,
    properties: androidx.compose.ui.window.DialogProperties = androidx.compose.ui.window.DialogProperties(),
    sound: StockSound? = StockSound.DIALOG_TIP) {
    val sounds = (androidx.compose.ui.platform.LocalContext.current.applicationContext as? ArtisanApplication)?.sounds
    androidx.compose.runtime.DisposableEffect(sounds, sound) {
        val stream = sound?.let { sounds?.play(it) } ?: 0
        onDispose { sounds?.stop(stream) }
    }
    Dialog(onDismissRequest, properties = androidx.compose.ui.window.DialogProperties(
        dismissOnBackPress = properties.dismissOnBackPress, dismissOnClickOutside = properties.dismissOnClickOutside,
        securePolicy = properties.securePolicy, usePlatformDefaultWidth = false,
        decorFitsSystemWindows = properties.decorFitsSystemWindows)) {
        Surface(modifier.width(780.dp), shape = StockDialogShape, color = Color(0xFF212121)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 64.dp, vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    if (title != null) ProvideTextStyle(MaterialTheme.typography.headlineMedium.copy(
                        fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, color = Color.White), title)
                    // Some decision pages provide their own scrollable review.
                    if (text != null) Box(Modifier.heightIn(max = 590.dp)) {
                        ProvideTextStyle(MaterialTheme.typography.bodyLarge.copy(
                            textAlign = TextAlign.Center, color = Color(0xFFC9C9C9)), text)
                    }
                }
                StockDecisionActions(dismissButton, confirmButton)
            }
        }
    }
}

/** dialog_decision.xml divides the footer equally among visible actions. A busy dialog can emit none. */
@Composable
private fun StockDecisionActions(dismiss: (@Composable () -> Unit)?, confirm: @Composable () -> Unit) {
    val typography = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    CompositionLocalProvider(LocalDecisionFooter provides true) {
        Layout(content = {
            if (dismiss != null) MaterialTheme(colorScheme = colors.copy(primary = Color(0xFFC4C5CC)),
                typography = typography.copy(labelLarge = typography.titleLarge.copy(fontWeight = FontWeight.Normal)),
                content = dismiss)
            MaterialTheme(colorScheme = colors.copy(primary = Color.White),
                typography = typography.copy(labelLarge = typography.titleLarge.copy(fontWeight = FontWeight.Bold)),
                content = confirm)
            Spacer(Modifier.background(Color(0xFF090909)))
        }, modifier = Modifier.fillMaxWidth().drawWithCache {
            val gradient = Brush.verticalGradient(StockFooterShadowColors, endY = 4.dp.toPx())
            onDrawBehind { if (size.height > 0) drawRect(gradient) }
        }) { children, constraints ->
            val count = children.size - 1
            val height = if (count == 0) 0 else 108.dp.roundToPx().coerceAtMost(constraints.maxHeight)
            val width = constraints.maxWidth / count.coerceAtLeast(1)
            val buttons = children.take(count).map { it.measure(Constraints.fixed(width, height)) }
            val inset = 12.dp.roundToPx()
            val divider = children.last().measure(Constraints.fixed(1.dp.roundToPx(),
                (height - 2 * inset).coerceAtLeast(0)))
            layout(constraints.maxWidth, height) {
                buttons.forEachIndexed { index, button -> button.placeRelative(index * width, 0) }
                if (count == 2) divider.placeRelative(width, inset)
            }
        }
    }
}

/** Full-screen stock sheets own their immersive window, including numeric keyboards above them. */
@Composable
fun StockFullscreenDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
    androidx.compose.ui.window.Dialog(onDismissRequest, properties = androidx.compose.ui.window.DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = androidx.compose.ui.platform.LocalView.current
        val window = (view.parent as androidx.compose.ui.window.DialogWindowProvider).window
        DisposableEffect(window, view) {
            window.setDimAmount(0f)
            androidx.core.view.WindowInsetsControllerCompat(window, view).apply {
                hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            onDispose {}
        }
        content()
    }
}

private val PopupMenuShape = RoundedCornerShape(12.dp)

@Composable
fun StockConfirmDialog(
    title: String,
    text: String? = null,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmEnabled: Boolean = true,
    useStockButtons: Boolean = false,
    textContent: (@Composable () -> Unit)? = null,
) {
    StockAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = textContent ?: text?.let { { Text(it) } },
        confirmButton = {
            if (useStockButtons) StockPrimaryButton(onConfirm, enabled = confirmEnabled) { Text(confirmLabel) }
            else TextButton(onConfirm, enabled = confirmEnabled) { Text(confirmLabel) }
        },
        dismissButton = {
            val label = stringResource(R.string.cancel)
            if (useStockButtons) StockSecondaryButton(onDismiss) { Text(label) }
            else TextButton(onDismiss) { Text(label) }
        },
    )
}

private class ProjectedFlow<T, R>(upstream: StateFlow<T>, transform: (T) -> R) {
    val initial: R = transform(upstream.value)
    val flow: Flow<R> = upstream.map(transform).distinctUntilChanged()
}

@Composable
internal fun <T, R> StateFlow<T>.collectProjectedWithLifecycle(transform: (T) -> R): State<R> {
    val projected = remember(this) { ProjectedFlow(this, transform) }
    return projected.flow.collectAsStateWithLifecycle(initialValue = projected.initial)
}

@Composable
fun StockPopupSurface(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.TopStart,
    offset: IntOffset = IntOffset.Zero,
    shadowElevation: Dp = 0.dp,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: @Composable ColumnScope.() -> Unit,
) {
    Popup(alignment, offset, onDismissRequest = onDismissRequest, properties = PopupProperties(focusable = true)) {
        Surface(modifier, shape = PopupMenuShape, color = Color(0xFF2E2E2E), shadowElevation = shadowElevation) {
            Column(verticalArrangement = verticalArrangement, content = content)
        }
    }
}

@Composable
fun StockPopupMenuItem(
    selected: Boolean,
    onClick: () -> Unit,
    height: Dp = 109.dp,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    role: Role? = Role.RadioButton,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(height)
            .background(if (selected) Color(0xFF212121) else Color.Transparent)
            .selectable(selected = selected, role = role, onClick = onClick)
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
fun StockCheckRow(checked: Boolean, label: Int, enabled: Boolean = true, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheckedChange)) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Text(stringResource(label), Modifier.padding(top = 12.dp))
    }
}

@Composable
fun rememberVolumeRevision(app: Context = LocalContext.current.applicationContext): Int {
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(app) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { revision++ }
        }
        ContextCompat.registerReceiver(app, receiver, IntentFilter("android.os.storage.action.VOLUME_STATE_CHANGED"),
            ContextCompat.RECEIVER_EXPORTED)
        onDispose { app.unregisterReceiver(receiver) }
    }
    return revision
}

@Composable
fun rememberStoragePermission(
    requiresPermission: Boolean,
    app: Context = LocalContext.current.applicationContext,
): Pair<Boolean, () -> Unit> {
    var granted by remember {
        mutableStateOf(!requiresPermission || app.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    return granted to { launcher.launch(android.Manifest.permission.READ_EXTERNAL_STORAGE) }
}

@Composable
fun WorkflowPanelScaffold(
    title: Int,
    back: () -> Unit,
    hasSession: Boolean,
    busy: Boolean,
    connectLabel: Int,
    closeLabel: Int,
    connectionsAllowed: Boolean = true,
    showClose: Boolean = hasSession,
    onConnect: () -> Unit,
    onClose: () -> Unit,
    banner: @Composable () -> Unit = {},
    outerSpacing: Dp = 12.dp,
    headerActionsInHeader: Boolean = false,
    bodyVerticalPadding: Dp = 24.dp,
    dialogs: @Composable () -> Unit = {},
    body: @Composable ColumnScope.() -> Unit,
) {
    dialogs()
    val managed = LocalManagedConnection.current
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(outerSpacing)) {
        if (headerActionsInHeader) {
            StockPageHeader(stringResource(title), back) {
                @Suppress("DEPRECATION")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!managed) {
                        if (!hasSession) StockPrimaryButton(onConnect, enabled = !busy && connectionsAllowed) { Text(stringResource(connectLabel)) }
                        else if (showClose) StockSecondaryButton(onClose) { Text(stringResource(closeLabel)) }
                    }
                }
            }
        } else {
            StockPageHeader(stringResource(title), back)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = bodyVerticalPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            banner()
            if (!headerActionsInHeader && !managed) {
                if (!hasSession) StockPrimaryButton(onConnect, enabled = !busy && connectionsAllowed) { Text(stringResource(connectLabel)) }
                else if (showClose) StockSecondaryButton(onClose) { Text(stringResource(closeLabel)) }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            body()
        }
    }
}
