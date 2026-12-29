package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.protocol.ProtocolException

/** Implementations own persistence. Run authorization on the eventual server's I/O executor. */
interface RemoteTrustStore {
    fun contains(token: String): Boolean
    fun remember(token: String)
}

enum class RemoteVerification { REMEMBER_CLIENTS, EVERY_CONNECTION }
data class RemoteClientName(val device: String, val client: String)

/** Opaque request identity prevents a late dialog decision from approving a replacement client. */
class RemoteApproval internal constructor(val name: RemoteClientName,
    internal val connection: Any, internal val token: String)

sealed interface RemoteAdmission {
    /** Stock supplies no occupied-client result code. The server must close the new socket. */
    data object Busy : RemoteAdmission
    data class ApprovalRequired(val approval: RemoteApproval) : RemoteAdmission
    data class Reply(val result: Int) : RemoteAdmission {
        // Stock's hello response contains an empty StringProp, not the client-supplied token.
        fun payload(): ByteArray = RemoteWire.helloReply(result)
    }
}

/** Source-backed hello admission only. No sockets, controller lease or machine authorization.
 * Connection keys are opaque identities; callers must not reuse them for another socket.
 */
class RemoteAuthorization(private val trust: RemoteTrustStore,
    enabled: Boolean = true, verification: RemoteVerification = RemoteVerification.REMEMBER_CLIENTS) {
    private var enabled = enabled
    private var verification = verification
    private var current: RemoteApproval? = null
    private var authorized = false

    @Synchronized fun begin(connection: Any, payload: ByteArray): RemoteAdmission {
        if (current != null) return RemoteAdmission.Busy
        val hello = try { RemoteWire.decodeHello(payload) }
        catch (_: ProtocolException) { return RemoteAdmission.Reply(6) }
        if (!enabled) return RemoteAdmission.Reply(201)
        val candidate = RemoteApproval(RemoteClientName(hello.deviceName, hello.clientName), connection, hello.token)
        current = candidate
        try {
            if (verification == RemoteVerification.REMEMBER_CLIENTS && hello.token.isNotEmpty() && trust.contains(hello.token)) {
                authorized = true
                return RemoteAdmission.Reply(0)
            }
            return RemoteAdmission.ApprovalRequired(candidate)
        } catch (failure: Exception) {
            current = null
            throw failure
        }
    }

    @Synchronized fun decide(approval: RemoteApproval, allow: Boolean): RemoteAdmission.Reply {
        if (current !== approval || authorized) return RemoteAdmission.Reply(200)
        if (!allow) {
            current = null
            return RemoteAdmission.Reply(200)
        }
        try {
            if (verification == RemoteVerification.REMEMBER_CLIENTS && approval.token.isNotEmpty()) trust.remember(approval.token)
            authorized = true
            return RemoteAdmission.Reply(0)
        } catch (failure: Exception) {
            current = null
            throw failure
        }
    }

    @Synchronized fun isAuthorized(connection: Any): Boolean = authorized && current?.connection === connection

    @Synchronized fun clientName(connection: Any): RemoteClientName? =
        current?.takeIf { authorized && it.connection === connection }?.name

    @Synchronized fun disconnected(connection: Any) {
        if (current?.connection === connection) { current = null; authorized = false }
    }

    /** Settings affect admission, never an already authenticated connection. */
    @Synchronized fun configure(enabled: Boolean, verification: RemoteVerification) {
        this.enabled = enabled
        this.verification = verification
    }
}
