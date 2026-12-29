package dev.snapmaker.reloaded.touchscreen.jobs

import android.content.Context
import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.job.XyCalibrationSession
import dev.snapmaker.reloaded.job.XyCalibrationState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** Service-owned XY workflow. Generated artifacts outlive every batch request. */
class XyCalibrationOwner private constructor(
    scope: CoroutineScope,
    private val controllerFactory: () -> ControllerLease,
    foreground: (Boolean) -> Unit,
    private val ioDispatcher: CoroutineDispatcher,
    private val xy: XyActionsDelegate,
) : StateSessionOwner<XyCalibrationSession, XyCalibrationState>(
    scope = scope,
    foreground = foreground,
    initialState = XyCalibrationState(),
    stateOf = { it.state },
    isBusy = { it.busy },
    withBusy = { s, b -> s.copy(busy = b) },
    withError = { s, b, e -> s.copy(busy = b, error = e) },
    defaultActionError = "XY calibration action failed",
    cleanupLabel = "XY cleanup failed",
), XyCalibrationActions by xy {
    constructor(
        context: Context,
        scope: CoroutineScope,
        controllerFactory: () -> ControllerLease,
        foreground: (Boolean) -> Unit,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(scope, controllerFactory, foreground, ioDispatcher, XyActionsDelegate(context, ioDispatcher))

    init {
        xy.run = { runAction(it) }
        xy.xySession = { core() }
    }

    fun connect() = attachOwnedLease(
        alreadyOpenMessage = "Close XY calibration before connecting again",
        createLease = controllerFactory,
        beforeAcquire = { xy.artifacts.open() },
        createSession = { XyCalibrationSession(scope, it.controller, ioDispatcher, beforeJobAction = xy.artifacts::beforeAction) },
        attachSession = { it.attach() },
    )

    internal fun perform(block: suspend (XyCalibrationSession) -> Unit) = runAction { block(core()) }

    override suspend fun detachOrClose(active: XyCalibrationSession) = active.detach()

    override suspend fun closeSession(active: XyCalibrationSession?) {
        val lastJob = active?.state?.value?.job
        var failure: Exception? = null
        try { super.closeSession(active) }
        catch (error: Exception) { failure = error }
        finally {
            try { xy.artifacts.close(lastJob) }
            catch (error: Exception) { if (failure == null) failure = error }
        }
        failure?.let { throw it }
    }

    private fun core() = checkNotNull(currentSession) { "Connect XY calibration first" }
}
