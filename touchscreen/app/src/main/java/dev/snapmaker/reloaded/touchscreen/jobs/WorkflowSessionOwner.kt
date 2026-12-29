package dev.snapmaker.reloaded.touchscreen.jobs

import android.content.Context
import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.job.XyCalibrationSession
import dev.snapmaker.reloaded.job.XyHeatingTargets
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Shared serialized action, exclusive foreground lease, and non-cancellable teardown for service owners. */
abstract class BaseSessionOwner<Session : Any>(
    protected val scope: CoroutineScope,
    private val foreground: (Boolean) -> Unit,
    private val defaultActionError: String,
    private val cleanupLabel: String,
) {
    private val mutableHasSession = MutableStateFlow(false)
    val hasSession = mutableHasSession.asStateFlow()
    protected var currentSession: Session? = null
    protected var action: Job? = null
    protected var closing = false
    protected var acquired = false
    private val cleanupLock = Mutex()

    init {
        scope.launch {
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { cleanup() } }
        }
    }

    protected open suspend fun onBeforeAction() {}
    protected open suspend fun onBeforeCleanup() {}
    protected abstract fun onActionStart()
    protected open fun onActionSuccess() {}
    protected abstract fun onActionFailure(message: String)
    protected abstract fun onActionFinally(stillClosing: Boolean)
    protected open fun onCloseStart() = onActionStart()
    protected open fun onCloseFinished() = onActionFinally(false)
    protected open fun shouldInvokeOnClosed(): Boolean = true
    protected abstract suspend fun closeSession(active: Session?)
    protected abstract fun resetState(stillClosing: Boolean, cleanupError: String?)
    protected abstract fun publishForegroundError(message: String)

    protected fun runAction(block: suspend () -> Unit) {
        if (action != null || closing) return
        onActionStart()
        val pending = scope.launch(start = CoroutineStart.LAZY) {
            try {
                onBeforeAction()
                block()
                onActionSuccess()
            } catch (failure: Exception) {
                ensureActive()
                onActionFailure(failure.message ?: defaultActionError)
            } finally {
                action = null
                onActionFinally(closing)
            }
        }
        action = pending
        pending.start()
    }

    protected fun launchOpen(
        alreadyOpenMessage: String,
        beforeAcquire: suspend () -> Unit = {},
        createAndConnect: suspend () -> Session,
    ) = runAction {
        check(currentSession == null && !hasSession.value) { alreadyOpenMessage }
        foreground(true)
        acquired = true
        mutableHasSession.value = true
        try {
            beforeAcquire()
            val core = createAndConnect()
            currentSession = core
        } catch (failure: Exception) {
            // Teardown already owns cancelled-action cleanup; avoid deadlocking on cleanupLock.
            if (currentCoroutineContext().isActive) {
                withContext(NonCancellable) { cleanup(cancelPending = false) }
            }
            throw failure
        }
    }

    fun close() = close {}

    open fun close(onClosed: () -> Unit) {
        if (closing) return
        closing = true
        onCloseStart()
        scope.launch {
            withContext(NonCancellable) { cleanup() }
            closing = false
            onCloseFinished()
            if (shouldInvokeOnClosed()) onClosed()
        }
    }

    protected suspend fun cleanup(cancelPending: Boolean = true) = cleanupLock.withLock {
        onBeforeCleanup()
        if (cancelPending) action?.cancelAndJoin()
        val active = currentSession
        var failure: Exception? = null
        try { closeSession(active) }
        catch (error: Exception) { failure = error }
        finally {
            currentSession = null
            action = null
            mutableHasSession.value = false
            resetState(closing, failure?.let { "$cleanupLabel: ${it.message}" })
            if (acquired) {
                acquired = false
                try { foreground(false) }
                catch (error: Exception) { publishForegroundError("$cleanupLabel: ${error.message}") }
            }
        }
    }
}

/** Specialized workflow owner whose session exposes a single immutable StateFlow with busy/error flags. */
abstract class StateSessionOwner<Session : Any, State>(
    scope: CoroutineScope,
    foreground: (Boolean) -> Unit,
    private val initialState: State,
    private val stateOf: (Session) -> StateFlow<State>,
    private val isBusy: (State) -> Boolean,
    private val withBusy: (State, Boolean) -> State,
    private val withError: (State, Boolean, String?) -> State,
    defaultActionError: String,
    cleanupLabel: String,
) : BaseSessionOwner<Session>(scope, foreground, defaultActionError, cleanupLabel) {
    private val mutableState = MutableStateFlow(initialState)
    val state = mutableState.asStateFlow()
    private var collector: Job? = null
    private var ownedController: ControllerLease? = null

    protected open fun connectSession(
        alreadyOpenMessage: String,
        createSession: () -> Session,
        startSession: suspend (Session) -> Unit,
    ) = launchOpen(alreadyOpenMessage) {
        val core = createSession()
        currentSession = core
        collector = scope.launch {
            stateOf(core).collect { reported ->
                mutableState.value = withBusy(reported, action != null || closing || isBusy(reported))
            }
        }
        startSession(core)
        core
    }

    protected fun attachOwnedLease(
        alreadyOpenMessage: String,
        createLease: () -> ControllerLease,
        beforeAcquire: suspend () -> Unit = {},
        createSession: (ControllerLease) -> Session,
        attachSession: suspend (Session) -> Unit,
    ) = launchOpen(alreadyOpenMessage, beforeAcquire) {
        val lease = createLease()
        ownedController = lease
        val core = createSession(lease)
        currentSession = core
        collector = scope.launch {
            stateOf(core).collect { reported ->
                mutableState.value = withBusy(reported, action != null || closing || isBusy(reported))
            }
        }
        lease.connect()
        attachSession(core)
        core
    }

    override fun onActionStart() = mutableState.update { withError(it, true, null) }

    override fun onActionSuccess() {
        // Publish completed readback before clearing busy even if collector delivery is still queued.
        currentSession?.let { mutableState.value = withBusy(stateOf(it).value, true) }
    }

    override fun onActionFailure(message: String) {
        mutableState.value = withError(currentSession?.let { stateOf(it).value } ?: mutableState.value, true, message)
    }

    override fun onActionFinally(stillClosing: Boolean) = mutableState.update { withBusy(it, stillClosing) }

    override fun onCloseStart() = mutableState.update { withBusy(it, true) }

    override fun onCloseFinished() = mutableState.update { withBusy(it, false) }

    protected open suspend fun detachOrClose(active: Session) {}

    override suspend fun closeSession(active: Session?) {
        var failure: Exception? = null
        try {
            if (active != null) detachOrClose(active)
        } catch (error: Exception) {
            failure = error
        } finally {
            collector?.cancelAndJoin()
            collector = null
            try { ownedController?.close() }
            catch (error: Exception) { if (failure == null) failure = error }
            finally { ownedController = null }
        }
        failure?.let { throw it }
    }

    override fun resetState(stillClosing: Boolean, cleanupError: String?) {
        mutableState.value = withError(initialState, stillClosing, cleanupError)
    }

    override fun publishForegroundError(message: String) {
        mutableState.update { withError(it, closing, message) }
    }
}

/** Shared implementation of all 17 XY calibration actions and artifact lookup for standalone and FDM setup owners. */
internal class XyActionsDelegate(
    context: Context,
    ioDispatcher: CoroutineDispatcher,
) : XyCalibrationActions {
    val artifacts = XyJobArtifacts(context, ioDispatcher)
    var run: ((suspend () -> Unit) -> Unit)? = null
    var xySession: (() -> XyCalibrationSession)? = null

    private fun core() = checkNotNull(xySession).invoke()
    private fun dispatch(block: suspend (XyCalibrationSession) -> Unit) = checkNotNull(run).invoke { block(core()) }

    private fun diameters(core: XyCalibrationSession): Pair<Double, Double> {
        val nozzles = checkNotNull(core.state.value.fdm).extruders
        return nozzles.single { it.index == 0 }.nozzleDiameter to nozzles.single { it.index == 1 }.nozzleDiameter
    }

    override fun prepare(targets: XyHeatingTargets, cleanupConfirmed: Boolean, nozzlesConfirmed: Boolean, bedConfirmed: Boolean) = dispatch { core ->
        require(cleanupConfirmed && nozzlesConfirmed && bedConfirmed) { "Confirm cleanup, nozzle readiness and bed readiness first" }
        core.refresh()
        val (left, right) = diameters(core)
        core.prepare(artifacts.prepareCalibration(left, right), targets)
    }

    override fun startVerification() = dispatch { core ->
        core.refresh()
        val (left, right) = diameters(core)
        core.startVerification(artifacts.prepareVerification(left, right, checkNotNull(core.state.value.targets)))
    }

    override fun startCalibrationPrint() = dispatch { it.startCalibrationPrint() }
    override fun setNozzleTemperature(extruder: Extruder, target: Int) = dispatch { it.setNozzleTemperature(extruder, target) }
    override fun setBedTemperature(target: Int) = dispatch { it.setBedTemperature(target) }
    override fun prepareFilament() = dispatch { it.prepareFilament() }
    override fun loadFilament(extruder: Extruder) = dispatch { it.loadFilament(extruder) }
    override fun pausePrint() = dispatch { it.pausePrint() }
    override fun resumePrint() = dispatch { it.resumePrint() }
    override fun stopPrint() = dispatch { it.stopPrint() }
    override fun reviewCalibrationPrint() = dispatch { it.reviewCalibrationPrint() }
    override fun selectCorrection(x: Int, y: Int) = dispatch { it.selectCorrection(x, y) }
    override fun applyCorrection() = dispatch { it.applyCorrection() }
    override fun exitCalibration() = dispatch { it.exitCalibration() }
    override fun reviewVerification() = dispatch { it.reviewVerification() }
    override fun finish() = dispatch { it.finish() }
    override fun cancel() = dispatch { it.cancel() }
}
