package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.touchscreen.StockAlertDialog as AlertDialog
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.foundation.shape.RoundedCornerShape
import dev.snapmaker.reloaded.machine.ConnectionState
import dev.snapmaker.reloaded.machine.DashboardState

private val ArtisanColorScheme = darkColorScheme(
    primary = Color(0xFF1A41F5), onPrimary = Color.White,
    primaryContainer = Color(0xFF1534C4), onPrimaryContainer = Color.White,
    secondary = Color(0xFFC4C5CC), onSecondary = Color(0xFF212121),
    secondaryContainer = Color(0xFF1534C4), onSecondaryContainer = Color.White,
    background = Color(0xFF090909), surface = Color(0xFF212121),
    surfaceVariant = Color(0xFF2E2E2E), onSurface = Color.White,
    onBackground = Color.White, onSurfaceVariant = Color(0xFFBFC0C7),
    outline = Color(0xFF595A66), error = Color(0xFFFF6363),
)

private val ArtisanTypography = Typography(
    headlineLarge = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true), fontSize = 40.sp, lineHeight = 48.sp, fontWeight = FontWeight.Bold),
    headlineMedium = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true), fontSize = 34.sp, lineHeight = 42.sp, fontWeight = FontWeight.SemiBold),
    headlineSmall = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true), fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.Medium),
    titleLarge = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true), fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Medium),
    titleMedium = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true), fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.Medium),
    titleSmall = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true), fontSize = 22.sp, lineHeight = 30.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true), fontSize = 24.sp, lineHeight = 34.sp),
    bodyMedium = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true), fontSize = 22.sp, lineHeight = 30.sp),
    bodySmall = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true), fontSize = 18.sp, lineHeight = 26.sp),
    labelLarge = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true), fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true), fontSize = 20.sp, lineHeight = 26.sp),
    labelSmall = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true), fontSize = 18.sp, lineHeight = 24.sp),
)

private val ArtisanShapes = Shapes(
    small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp), extraLarge = RoundedCornerShape(20.dp),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArtisanTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = ArtisanColorScheme, typography = ArtisanTypography, shapes = ArtisanShapes) {
        CompositionLocalProvider(LocalIndication provides NoRipple, LocalRippleConfiguration provides null, content = content)
    }
}

@Composable
fun Dashboard(
    state: DashboardState, connect: () -> Unit, disconnect: () -> Unit,
    simulated: Boolean = false, profiles: List<Int> = emptyList(), selectedProfile: Int = 0,
    selectProfile: (Int) -> Unit = {}, connectionAvailable: Boolean = true,
) {
    var confirmConnection by remember { mutableStateOf(false) }
    val connected = state.connection == ConnectionState.CONNECTED
    val busy = connected || state.connection == ConnectionState.CONNECTING
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 24.dp)) {
            // Controls remain visible while inspecting a long module list.
            Row(Modifier.fillMaxWidth().padding(vertical = 20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(if (simulated) R.string.simulator_banner else R.string.dashboard_subtitle),
                        color = MaterialTheme.colorScheme.primary)
                    if (!LocalManagedConnection.current) Text(stringResource(when (state.connection) {
                        ConnectionState.DISCONNECTED -> R.string.disconnected
                        ConnectionState.CONNECTING -> R.string.connecting
                        ConnectionState.CONNECTED -> R.string.connected
                        ConnectionState.ERROR -> R.string.connection_error
                    }), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!LocalManagedConnection.current) Button(onClick = {
                    if (busy) disconnect() else if (simulated) connect() else confirmConnection = true
                }, enabled = busy || connectionAvailable, modifier = Modifier.heightIn(min = 56.dp)) {
                    Text(stringResource(if (busy) R.string.disconnect else R.string.connect))
                }
            }
            if (!busy && !connectionAvailable) Text(stringResource(R.string.controller_in_use))
            LazyColumn(Modifier.weight(1f).testTag("readings"), contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                state.faults?.takeIf { it.faults.isNotEmpty() || it.restrictions.isNotEmpty() }?.let { faults ->
                    item(key = "faults") { ControllerFaults(faults) }
                }
                if (simulated) item(key = "simulation") {
                    SimulationSelector(profiles, selectedProfile, !busy, selectProfile)
                }
                state.error?.let { message -> item(key = "error") {
                    Panel(stringResource(R.string.connection_error)) {
                        Text(message, color = MaterialTheme.colorScheme.error)
                        Text(stringResource(R.string.error_help))
                    }
                } }
                val snapshot = state.snapshot
                if (snapshot == null) {
                    item(key = "empty") { Panel(stringResource(R.string.awaiting_connection)) {
                        Text(stringResource(if (state.connection == ConnectionState.CONNECTING) R.string.connecting_help else R.string.disconnected_help))
                    } }
                } else {
                    item(key = "controller") { ControllerPanel(snapshot.product, state.controllerState) }
                    item(key = "coordinates") { CoordinatesPanel(snapshot.coordinates) }
                    item(key = "temperatures") { TemperaturesPanel(snapshot.fdm, snapshot.beds) }
                    if (snapshot.cnc.isNotEmpty()) item(key = "cnc") { CncPanel(snapshot.cnc) }
                    if (snapshot.enclosures.isNotEmpty()) item(key = "enclosures") { EnclosuresPanel(snapshot.enclosures) }
                    if (snapshot.purifiers.isNotEmpty()) item(key = "purifiers") { PurifiersPanel(snapshot.purifiers) }
                    if (snapshot.laserLocks.isNotEmpty()) item(key = "laser") { LaserLocksPanel(snapshot.laserLocks) }
                    item(key = "modules") { ModulesPanel(snapshot.modules) }
                    item(key = "diagnostics") {
                        Panel(stringResource(R.string.connection_diagnostics)) {
                            Text(stringResource(R.string.query_count, state.diagnostics.completedQueries))
                            state.diagnostics.lastQueryDurationMs?.let { Text(stringResource(R.string.query_time, it)) }
                            state.diagnostics.lastRefreshDurationMs?.let { Text(stringResource(R.string.refresh_time, it)) }
                        }
                    }
                }
                item(key = "footer") { Text(stringResource(R.string.footer), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
    if (confirmConnection) AlertDialog(
        onDismissRequest = { confirmConnection = false },
        title = { Text(stringResource(R.string.connect_title)) },
        text = { Text(stringResource(R.string.connect_help)) },
        confirmButton = { TextButton(onClick = { confirmConnection = false; connect() }, enabled = connectionAvailable) { Text(stringResource(R.string.connect)) } },
        dismissButton = { TextButton(onClick = { confirmConnection = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun SimulationSelector(profiles: List<Int>, selected: Int, enabled: Boolean, select: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Panel(stringResource(R.string.simulation_scenario)) {
        Text(stringResource(R.string.simulator_help))
        Box {
            OutlinedButton(onClick = { expanded = true }, enabled = enabled) { Text(stringResource(profiles[selected])) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                profiles.forEachIndexed { index, title ->
                    DropdownMenuItem(text = { Text(stringResource(title)) }, onClick = { expanded = false; select(index) })
                }
            }
        }
    }
}
