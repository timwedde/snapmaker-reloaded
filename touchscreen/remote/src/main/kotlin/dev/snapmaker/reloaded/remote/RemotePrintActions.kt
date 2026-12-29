package dev.snapmaker.reloaded.remote

/** Screen-owned Start, Resume and Luban file metadata, supplied by a retained print owner.
 * Return the final native result, never an immediate acceptance ACK. Throw if the outcome is unknown.
 * Recheck beforeSend at actual dispatch after preparation. Once dispatched, the print lifetime must
 * outlive this caller's cancellation/TCP disconnect; durable job/recovery state belongs to that owner.
 */
interface RemotePrintActions {
    suspend fun start(request: RemotePrintStart, beforeSend: () -> Unit): Int
    suspend fun resume(beforeSend: () -> Unit): Int
    /** Snapshot of the retained file owner. Empty filename/counts represent no selected print. */
    suspend fun metadata(): RemotePrintMetadata
}
