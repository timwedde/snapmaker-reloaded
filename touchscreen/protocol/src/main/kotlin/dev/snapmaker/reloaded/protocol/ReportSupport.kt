package dev.snapmaker.reloaded.protocol

internal fun SacpFrame.isControllerReport(set: Int, id: Int): Boolean =
    receiverId == 2 && senderId == 1 && attribute == 1 && commandSet == set && commandId == id

/** Subscription reports are independently sequenced, never app-request responses. */
fun isSubscriptionReport(frame: SacpFrame): Boolean =
    frame.receiverId == 2 && frame.senderId == 1 && frame.attribute == 1 && (
        (frame.commandSet == 1 && frame.commandId == 0xa0) ||
            (frame.commandSet == 0xac && frame.commandId == 0xa0) ||
            (frame.commandSet == 0x10 && (frame.commandId == 0xa0 || frame.commandId == 0xa3)) ||
            (frame.commandSet == 0x14 && frame.commandId == 0xa0) ||
            (frame.commandSet == 0x15 && frame.commandId == 0xa0) ||
            (frame.commandSet == 0x12 && frame.commandId == 0xa0) ||
            (frame.commandSet == 0x18 && frame.commandId == 0xa0)
        )

internal fun <T> decodeReportRecords(
    bytes: ByteArray,
    rejectedMessage: (Int) -> String,
    duplicateMessage: String? = null,
    keyOf: ((T) -> Int)? = null,
    decodeOne: PayloadReader.() -> T,
): List<T> = readPayload(bytes) { reader ->
    buildList {
        do {
            val result = reader.u8()
            if (result != 0) throw ProtocolException(rejectedMessage(result))
            val record = reader.decodeOne()
            if (keyOf != null && duplicateMessage != null) {
                val k = keyOf(record)
                if (any { keyOf(it) == k }) throw ProtocolException(duplicateMessage)
            }
            add(record)
        } while (reader.hasRemaining)
    }
}

internal fun moduleKeyPayload(key: Int): ByteArray {
    require(key in 0..255)
    return byteArrayOf(key.toByte())
}
