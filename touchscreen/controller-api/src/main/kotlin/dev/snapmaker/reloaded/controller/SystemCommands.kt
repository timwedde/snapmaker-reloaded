package dev.snapmaker.reloaded.controller

import dev.snapmaker.reloaded.protocol.payload
import dev.snapmaker.reloaded.protocol.readPayload

/** Global controller commands, with no transport or automatic retry. */
object SystemCommands {
    /** Clears the selected peer's subscriptions on the request's channel (native 01:07). */
    fun unsubscribePeer(peer: Int): ControllerCommand<Unit> {
        require(peer in 0..255)
        return command(1, 7, byteArrayOf(peer.toByte()))
    }

    /** The empty 01:04 request announces imminent reset. Receipt is not reboot completion.
     * Native reset proceeds even if the announcement's receipt exchange fails.
     */
    fun restart(): ControllerCommand<Unit> = ControllerCommand(1, 3, byteArrayOf(),
        ControllerCompletion(1, 4) { bytes -> readPayload(bytes) { ControllerReply(0, Unit) } })

    /** Both values ENTER replacement mode (01:3D). True retains enclosure initialization and leaves
     * addon power unchanged; false also removes addon power. Neither restores power or exits.
     */
    fun enterReplacement(keepEnclosure: Boolean): ControllerCommand<Unit> =
        command(1, 0x3d, payload { u8(if (keepEnclosure) 1 else 0) })
}
