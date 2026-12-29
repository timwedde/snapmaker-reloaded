package dev.snapmaker.reloaded.touchscreen.remote

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun LubanPanel(owner: LubanOwner) {
    LaunchedEffect(owner) { owner.start() }
    val state by owner.server.state.collectAsStateWithLifecycle()
    val busy by owner.busy.collectAsStateWithLifecycle()
    val failure by owner.error.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        state.settings?.let { RemoteSettingsPanel(it, owner::configure, !busy && !state.busy) }
        (failure ?: state.error ?: state.clientError)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
fun LubanDialogs(owner: LubanOwner, showDialogs: Boolean) {
    val state by owner.server.state.collectAsStateWithLifecycle()
    val approval by owner.server.approvals.request.collectAsStateWithLifecycle()
    val prompt by owner.backend.machining.prompt.collectAsStateWithLifecycle()
    val request = prompt
    if (showDialogs && request != null && state.client != null) RemoteMachiningDialog(owner.backend.machining, request)
    else if (showDialogs) RemoteConnectionPanels(state, approval, owner.server.approvals::respond, owner::disconnect)
}
