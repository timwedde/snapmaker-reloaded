package dev.snapmaker.reloaded.touchscreen.jobs

import android.content.Context
import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.job.FdmSetupSession
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One service lease and controller across all setup stages. Navigation sends no commands. */
class FdmSetupOwner private constructor(
    context: Context,
    scope: CoroutineScope,
    private val controllerFactory: () -> ControllerLease,
    foreground: (Boolean) -> Unit,
    private val ioDispatcher: CoroutineDispatcher,
    private val xy: XyActionsDelegate,
) : BaseSessionOwner<FdmSetupSession>(scope, foreground, "Setup action failed", "Setup cleanup failed"),
    XyCalibrationActions by xy {
    constructor(
        context: Context,
        scope: CoroutineScope,
        controllerFactory: () -> ControllerLease,
        foreground: (Boolean) -> Unit,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(context, scope, controllerFactory, foreground, ioDispatcher, XyActionsDelegate(context, ioDispatcher))

    private val mutableSession = MutableStateFlow<FdmSetupSession?>(null)
    val session = mutableSession.asStateFlow()
    private val mutableBusy = MutableStateFlow(false)
    val busy = mutableBusy.asStateFlow()
    private val mutableError = MutableStateFlow<String?>(null)
    val error = mutableError.asStateFlow()
    private val progress = FdmSetupPreferences(context, ioDispatcher)

    init {
        xy.run = { runAction(it) }
        xy.xySession = { core().xy }
    }

    fun connect(startOver: Boolean = false) = launchOpen(
        alreadyOpenMessage = "Close setup before connecting again",
        beforeAcquire = { xy.artifacts.open() },
    ) {
        val core = FdmSetupSession(scope, controllerFactory(), progress, ioDispatcher, beforeJobAction = xy.artifacts::beforeAction)
        mutableSession.value = core
        currentSession = core
        core.connect(startOver)
        core
    }

    fun perform(block: suspend FdmSetupSession.() -> Unit) = runAction { core().block() }
    fun restart() { close { connect(startOver = true) } }

    override fun onActionStart() { mutableBusy.value = true; mutableError.value = null }
    override fun onActionFailure(message: String) { mutableError.value = message }
    override fun onActionFinally(stillClosing: Boolean) { mutableBusy.value = stillClosing }
    override fun onCloseStart() { mutableBusy.value = true }
    override fun onCloseFinished() { mutableBusy.value = false }

    override suspend fun closeSession(active: FdmSetupSession?) {
        val lastJob = active?.xy?.state?.value?.job
        var failure: Exception? = null
        try { active?.close() }
        catch (error: Exception) { failure = error }
        finally {
            try { xy.artifacts.close(lastJob) }
            catch (error: Exception) { if (failure == null) failure = error }
        }
        failure?.let { throw it }
    }

    override fun resetState(stillClosing: Boolean, cleanupError: String?) {
        mutableSession.value = null
        cleanupError?.let { mutableError.value = it }
    }

    override fun publishForegroundError(message: String) {
        if (mutableError.value == null) mutableError.value = message
    }

    private fun core() = checkNotNull(session.value) { "Connect setup first" }
}
