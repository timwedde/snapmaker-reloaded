package dev.snapmaker.reloaded.touchscreen.remote

import dev.snapmaker.reloaded.remote.*
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.touchscreen.jobs.StoredJob
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import dev.snapmaker.reloaded.touchscreen.jobs.PrintAdmissionBusy
import kotlinx.coroutines.*

/** Local, Orca and Luban jobs use the same validated artifacts, journal and controller session. */
class RetainedRemotePrint(private val print: PrintOwner, private val files: RemotePrintFiles,
    private val requireFdm: () -> Unit = {}) : RemotePrintActions, RemoteControllerActions {
    override fun checkAccess() = requireFdm()
    fun checkOrcaAccess(start: Boolean) {
        check(!print.state.value.emergencyStopReported)
        if (start) requireFdm()
    }
    fun requireAvailable() {
        check(!print.busy.value && (!print.state.value.connected || print.canSelectRemoteFile))
    }
    suspend fun startImported(job: StoredJob, guard: () -> Unit) {
        print.connectAndAwait()
        check(print.startFileAndAwait(job.directory, job.identity, guard) == 0)
    }
    override suspend fun start(request: RemotePrintStart, beforeSend: () -> Unit): Int {
        if (print.busy.value || !print.canSelectRemoteFile) return 13
        val caller = currentCoroutineContext()
        val artifact = runInterruptible(Dispatchers.IO) {
            files.resolve(request) { caller.ensureActive(); beforeSend() }
        } ?: return 200
        return try { print.startFileAndAwait(artifact, beforeSend) }
        catch (_: PrintAdmissionBusy) { 13 }
    }
    override suspend fun resume(beforeSend: () -> Unit) = print.resumeAndAwait(beforeSend)
    override suspend fun metadata(): RemotePrintMetadata {
        val file = print.activeFile.value ?: return RemotePrintMetadata("", 0, 0)
        return RemotePrintMetadata(file.fileName, file.totalLines, file.estimatedSeconds)
    }
    override suspend fun prepare(frame: SacpFrame, beforeSend: () -> Unit): RemoteForwardAction? = print.prepareRemoteForward(frame, beforeSend)?.let { action ->
        object : RemoteForwardAction {
            override val duplicate = action.duplicate
            override val cachedReply = action.cachedReply
            override fun beforeSend() = action.dispatchGuard()
            override suspend fun failed(cause: Throwable) = action.failed(cause)
        }
    }
    override fun observe(frame: SacpFrame) = print.observeRemoteFrame(frame)
    override fun disconnected() = print.remoteDisconnected("Luban disconnected before print action completion")

}
