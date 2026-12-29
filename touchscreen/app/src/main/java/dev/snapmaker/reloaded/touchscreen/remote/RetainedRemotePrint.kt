package dev.snapmaker.reloaded.touchscreen.remote

import dev.snapmaker.reloaded.remote.*
import dev.snapmaker.reloaded.job.isMachiningQuery
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.touchscreen.jobs.StoredJob
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import dev.snapmaker.reloaded.touchscreen.jobs.PrintAdmissionBusy
import dev.snapmaker.reloaded.touchscreen.machining.machiningHeads
import kotlinx.coroutines.*

/** Local, Orca and Luban jobs use the same validated artifacts, journal and controller session. */
class RetainedRemotePrint(private val print: PrintOwner, private val files: RemotePrintFiles,
    private val headId: () -> Int) : RemotePrintActions, RemoteControllerActions {
    internal val machining = RemoteMachining(print)
    private var attachedHead: Int? = null

    @Synchronized override fun checkAccess() {
        val head = headId()
        check(remoteWorkType(head) != null && !print.state.value.emergencyStopReported)
        check(attachedHead == null || attachedHead == head) { "Toolhead changed during Luban connection" }
        attachedHead = head
    }

    @Synchronized internal fun attachedToMachining(head: Int): Boolean =
        attachedHead == head && head in machiningHeads

    @Synchronized override fun allows(frame: SacpFrame): Boolean {
        checkAccess()
        return remoteWorkType(checkNotNull(attachedHead)) == WorkType.FDM || frame.isMachiningQuery() ||
            (frame.receiverId == 1 && frame.senderId == 0 && frame.attribute == 1 && frame.commandSet == 0xac &&
                frame.commandId in setOf(0x15, 0x17) && frame.payload.contentEquals(byteArrayOf(0))) ||
            (frame.receiverId == 1 && frame.senderId == 0 && frame.attribute == 0 && frame.commandSet == 0xac &&
                frame.commandId in setOf(4, 6) && frame.payload.isEmpty())
    }

    fun checkOrcaAccess(start: Boolean) {
        check(!print.state.value.emergencyStopReported)
        if (start) check(remoteWorkType(headId()) == WorkType.FDM)
    }
    fun requireAvailable() {
        check(!print.busy.value && (!print.state.value.connected || print.canSelectRemoteFile))
    }
    suspend fun startImported(job: StoredJob, guard: () -> Unit) {
        print.connectAndAwait()
        check(print.startFileAndAwait(job.directory, job.identity, guard) == 0)
    }
    override suspend fun start(request: RemotePrintStart, beforeSend: () -> Unit): Int {
        if (print.busy.value) return 13
        val type = remoteWorkType(request.headType) ?: return 200
        if (type != remoteWorkType(headId())) return 200
        if (type == WorkType.FDM && !print.canSelectRemoteFile) return 13
        val caller = currentCoroutineContext()
        val artifact = runInterruptible(Dispatchers.IO) {
            files.resolve(request) { caller.ensureActive(); beforeSend() }
        } ?: return 200
        if (type != WorkType.FDM) return requestMachining(artifact, beforeSend)
        return try { print.startFileAndAwait(artifact) { beforeSend(); checkAccess() } }
        catch (_: PrintAdmissionBusy) { 13 }
    }
    override suspend fun resume(beforeSend: () -> Unit): Int {
        val type = print.state.value.identity?.workType ?: return 13
        if (type != remoteWorkType(headId())) return 200
        return if (type == WorkType.FDM) print.resumeAndAwait { beforeSend(); checkAccess() }
            else requestMachining(null, beforeSend)
    }

    private suspend fun requestMachining(artifact: JobArtifact?, beforeSend: () -> Unit): Int = try {
        print.remoteMachining(artifact, { beforeSend(); checkAccess() }, machining::approve)
    } catch (_: PrintAdmissionBusy) { 13 }
    catch (failure: CancellationException) { throw failure }
    catch (_: Exception) { 202 }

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
    override fun disconnected() {
        synchronized(this) { attachedHead = null }
        print.remoteDisconnected("Luban disconnected before print action completion")
    }

}
