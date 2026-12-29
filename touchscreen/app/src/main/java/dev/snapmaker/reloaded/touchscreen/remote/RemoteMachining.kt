package dev.snapmaker.reloaded.touchscreen.remote

import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.MachiningReview
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockFullscreenDialog
import dev.snapmaker.reloaded.touchscreen.jobs.MachiningPreparation
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeoutOrNull

internal class MachiningPrompt(val review: MachiningReview) {
    val answer = MutableStateFlow<Boolean?>(null)
    fun respond(allow: Boolean) { answer.compareAndSet(null, allow) }
}

/** Only the pending socket request can consume this answer. Never retain approval across retries. */
internal class RemoteMachining(private val print: PrintOwner) {
    private val pending = MutableStateFlow<MachiningPrompt?>(null)
    val prompt = pending.asStateFlow()

    suspend fun approve(review: MachiningReview): Boolean {
        val request = MachiningPrompt(review)
        if (!pending.compareAndSet(null, request)) return false
        try {
            return withTimeoutOrNull(120_000) {
                combine(print.state, request.answer) { job, answer ->
                    if (!job.connected || job.emergencyStopReported || job.phase != review.phase ||
                        job.identity != review.identity) false else answer
                }.filterNotNull().first()
            } == true
        } finally { pending.compareAndSet(request, null) }
    }

    fun stop(request: MachiningPrompt) {
        if (pending.value === request && request.review.phase == JobPhase.PAUSED) {
            request.respond(false)
            print.stop()
        }
    }
}

@Composable
internal fun RemoteMachiningDialog(owner: RemoteMachining, request: MachiningPrompt) {
    val review = request.review
    val cancel = { request.respond(false) }
    key(request) {
        StockFullscreenDialog(cancel) {
            Surface {
                MachiningPreparation(review, review.identity.fileName, false, cancel, null,
                    { request.respond(true) }, if (review.phase == JobPhase.PAUSED) ({ owner.stop(request) }) else null, position = null) {
                    Text(stringResource(R.string.remote_machining_review))
                }
            }
        }
    }
}
