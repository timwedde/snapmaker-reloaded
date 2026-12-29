package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.protocol.SacpFrame

/** Tracks controller-addressed job controls without changing their native peer identities. */
interface RemoteControllerActions {
    fun checkAccess()
    fun allows(frame: SacpFrame): Boolean
    suspend fun prepare(frame: SacpFrame, beforeSend: () -> Unit): RemoteForwardAction?
    fun observe(frame: SacpFrame)
    fun disconnected()
}

interface RemoteForwardAction {
    val duplicate: Boolean
    val cachedReply: SacpFrame?
    fun beforeSend()
    suspend fun failed(cause: Throwable)
}
