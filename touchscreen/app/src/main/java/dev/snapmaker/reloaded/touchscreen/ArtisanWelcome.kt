package dev.snapmaker.reloaded.touchscreen

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.snapmaker.reloaded.touchscreen.motion.AmbientBackground
import dev.snapmaker.reloaded.touchscreen.settings.*

private val welcomeSilver = Color(0xFFC9C9C9)
private val welcomeGlass = Brush.horizontalGradient(listOf(Color(0x1ACCD5DF), Color(0x1AE9EBF7)))
private val welcomeCorners = RoundedCornerShape(24.dp)

private enum class WelcomePage { HELLO, NAME, WIFI }

@Composable
fun ArtisanWelcome(settings: AndroidSettingsOwner, finish: (startGuide: Boolean) -> Unit) {
    val state by settings.state.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf(WelcomePage.HELLO) }
    BackHandler {
        settings.clearFailure()
        page = when (page) {
            WelcomePage.HELLO, WelcomePage.NAME -> WelcomePage.HELLO
            WelcomePage.WIFI -> WelcomePage.NAME
        }
    }
    Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
        AmbientBackground(welcome = true)
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            when (page) {
                WelcomePage.HELLO -> {
                    Spacer(Modifier.height(192.dp))
                    Text(stringResource(R.string.welcome_hello), Modifier.height(144.dp),
                        fontSize = 120.sp, lineHeight = 144.sp, fontWeight = FontWeight.Black)
                    Text(stringResource(R.string.welcome_subtitle), Modifier.padding(top = 5.dp),
                        color = welcomeSilver, fontSize = 24.sp)
                    Spacer(Modifier.weight(1f))
                    StockPrimaryButton({ page = WelcomePage.NAME }, Modifier.size(236.dp, 92.dp)) {
                        Text(stringResource(R.string.stock_start), fontSize = 28.sp)
                    }
                    Spacer(Modifier.height(120.dp))
                }
                WelcomePage.NAME -> {
                    WelcomeName(state.machineName, settings::setMachineName)
                    Spacer(Modifier.weight(1f))
                    WelcomeNext(!state.failure && validWelcomeName(state.machineName)) { page = WelcomePage.WIFI }
                }
                WelcomePage.WIFI -> WelcomeNetwork { finish(true) }
            }
        }
        if (state.failure) Text(stringResource(R.string.settings_failure),
            Modifier.wrapContentSize(Alignment.BottomCenter).padding(32.dp), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun WelcomeNext(enabled: Boolean, next: () -> Unit) {
    StockPrimaryButton(next, Modifier.size(292.dp, 92.dp), enabled, disabledBackground = Color(0x1AE9EBF7)) {
        Text(stringResource(R.string.stock_next), fontSize = 28.sp)
    }
    Spacer(Modifier.height(120.dp))
}

private fun validWelcomeName(value: String) = value.isNotBlank() && value.length <= 32 && MachineName.valid(value)

@Composable
private fun WelcomeName(name: String, save: (String) -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.welcome_name)
    Spacer(Modifier.height(212.dp))
    Text(title, fontSize = 24.sp, color = welcomeSilver, fontWeight = FontWeight.Black)
    Spacer(Modifier.height(32.dp))
    Surface(onClick = stockClick({ editing = true }), modifier = Modifier.size(416.dp, 84.dp)
        .background(welcomeGlass, welcomeCorners), shape = welcomeCorners, color = Color.Transparent, contentColor = Color.White) {
        Box(Modifier.padding(horizontal = 24.dp), contentAlignment = Alignment.CenterStart) {
            Text(name.ifBlank { title }, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 24.sp)
        }
    }
    if (editing) TextKeyboard(title, name, stringResource(R.string.settings_machine_name_help), ::validWelcomeName,
        onDismiss = { editing = false }, onDone = { save(it); editing = false }, maxLength = 32)
}

@Composable
private fun WelcomeNetwork(owner: WifiSettingsOwner = viewModel(), complete: () -> Unit) {
    val state by owner.state.collectAsStateWithLifecycle()
    var confirmSkip by rememberSaveable { mutableStateOf(false) }
    var joining by rememberSaveable { mutableStateOf<String?>(null) }
    // A pre-existing association still lets the operator choose a different network.
    LaunchedEffect(state.connecting, state.connected, state.failure) {
        if (joining != null && state.connecting == null && state.connected == joining && state.failure == null) complete()
        joining = state.connecting
    }
    Spacer(Modifier.height(48.dp))
    Text(stringResource(R.string.welcome_network), fontSize = 24.sp, color = welcomeSilver)
    Spacer(Modifier.height(32.dp))
    Box(Modifier.size(930.dp, 467.dp).background(welcomeGlass, welcomeCorners).padding(vertical = 35.dp),
        contentAlignment = Alignment.Center) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            WifiSettingsPanel(owner, welcome = true)
            if (state.enabled == true && !state.permissionRequired && state.accessPoints.isEmpty() &&
                state.failure == null && state.connected == null) {
                val icon = if (state.scanning) R.drawable.ic_settings_wifi_searching_72x72 else R.drawable.ic_settings_wifi_no_found_72x72
                Image(painterResource(icon), null, Modifier.align(Alignment.CenterHorizontally).size(72.dp))
                Text(stringResource(if (state.scanning) R.string.welcome_searching else R.string.welcome_empty),
                    Modifier.padding(start = 58.dp, end = 58.dp, top = 5.dp), color = welcomeSilver,
                    fontSize = 28.sp, textAlign = TextAlign.Center)
            }
        }
    }
    Spacer(Modifier.height(56.dp))
    StockPrimaryButton({ if (state.connected == null) confirmSkip = true else complete() },
        Modifier.size(292.dp, 92.dp), enabled = state.connecting == null) {
        Text(stringResource(if (state.connected == null) R.string.welcome_skip else R.string.stock_next), fontSize = 28.sp)
    }
    if (confirmSkip) StockAlertDialog(onDismissRequest = { confirmSkip = false },
        text = { Text(stringResource(R.string.welcome_confirm_skip)) },
        dismissButton = { StockSecondaryButton({ confirmSkip = false }) { Text(stringResource(R.string.cancel)) } },
        confirmButton = { StockPrimaryButton(complete) { Text(stringResource(R.string.welcome_yes), color = Color(0xFFFFAB00)) } })
}
