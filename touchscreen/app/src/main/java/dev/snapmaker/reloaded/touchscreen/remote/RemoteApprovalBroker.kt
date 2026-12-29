package dev.snapmaker.reloaded.touchscreen.remote

import dev.snapmaker.reloaded.remote.RemoteClientName
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class RemoteApprovalRequest internal constructor(val client: RemoteClientName, val laserPrompt: String? = null)

/** Retained UI boundary. Cancellation retires the exact prompt; stale buttons cannot approve another peer. */
class RemoteApprovalBroker {
    private class Pending(val request: RemoteApprovalRequest, val answer: CompletableDeferred<Boolean>)
    private var pending: Pending? = null
    private val mutableRequest = MutableStateFlow<RemoteApprovalRequest?>(null)
    val request = mutableRequest.asStateFlow()

    suspend fun approve(client: RemoteClientName): Boolean = approve(client, null)

    internal suspend fun approve(client: RemoteClientName, laserPrompt: String?): Boolean {
        val current = synchronized(this) {
            check(pending == null) { "Another remote approval is pending" }
            Pending(RemoteApprovalRequest(client, laserPrompt), CompletableDeferred()).also {
                pending = it; mutableRequest.value = it.request
            }
        }
        try { return current.answer.await() }
        finally { synchronized(this) {
            if (pending === current) { pending = null; mutableRequest.value = null }
        } }
    }
    @Synchronized fun respond(request: RemoteApprovalRequest, allow: Boolean) {
        pending?.takeIf { it.request === request }?.answer?.complete(allow)
    }
}
