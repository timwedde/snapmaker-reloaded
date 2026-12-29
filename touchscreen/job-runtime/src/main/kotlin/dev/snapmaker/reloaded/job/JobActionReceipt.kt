package dev.snapmaker.reloaded.job

import kotlinx.coroutines.CompletableDeferred

/** One action's native rejection or matched completion, independent of later UI state.
 * Waiting does not own the print: cancelling an awaiter neither cancels the action nor consumes its result.
 * Supersession, interruption and connection loss fail the receipt rather than inventing a native result.
 */
class JobActionReceipt internal constructor(val action: JobAction) {
    private val result = CompletableDeferred<Int>()
    suspend fun awaitResult(): Int = result.await()
    internal fun confirm(value: Int) { result.complete(value) }
    internal fun fail(cause: Throwable) { result.completeExceptionally(cause) }
}
