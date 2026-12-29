package dev.snapmaker.reloaded.touchscreen.jobs

import android.content.Context
import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.job.XyHeatingTargets
import dev.snapmaker.reloaded.job.XyCalibrationSession
import dev.snapmaker.reloaded.job.XyCalibrationState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** Service-owned XY workflow. Generated artifacts outlive every batch request. */
class XyCalibrationOwner(
    context: Context,
    scope: CoroutineScope,
    private val controllerFactory: () -> ControllerLease,
    foreground: (Boolean) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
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
) {
    private val artifacts = XyJobArtifacts(context, ioDispatcher)

    fun connect() = attachOwnedLease(
        alreadyOpenMessage = "Close XY calibration before connecting again",
        createLease = controllerFactory,
        beforeAcquire = { artifacts.open() },
        createSession = { XyCalibrationSession(scope, it.controller, ioDispatcher, beforeJobAction = artifacts::beforeAction) },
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
            try { artifacts.close(lastJob) }
            catch (error: Exception) { if (failure == null) failure = error }
        }
        failure?.let { throw it }
    }

    private fun core() = checkNotNull(currentSession) { "Connect XY calibration first" }

    private fun diameters(core: XyCalibrationSession): Pair<Double, Double> {
        val nozzles = checkNotNull(core.state.value.fdm).extruders
        return nozzles.single { it.index == 0 }.nozzleDiameter to nozzles.single { it.index == 1 }.nozzleDiameter
    }

    fun prepare(targets: XyHeatingTargets, cleanupConfirmed: Boolean, nozzlesConfirmed: Boolean, bedConfirmed: Boolean) = perform { core ->
        require(cleanupConfirmed && nozzlesConfirmed && bedConfirmed) { "Confirm cleanup, nozzle readiness and bed readiness first" }
        core.refresh()
        val (left, right) = diameters(core)
        core.prepare(artifacts.prepareCalibration(left, right), targets)
    }

    fun startVerification() = perform { core ->
        core.refresh()
        val (left, right) = diameters(core)
        core.startVerification(artifacts.prepareVerification(left, right, checkNotNull(core.state.value.targets)))
    }

    fun startCalibrationPrint() = perform { it.startCalibrationPrint() }
    fun setNozzleTemperature(extruder: Extruder, target: Int) = perform { it.setNozzleTemperature(extruder, target) }
    fun setBedTemperature(target: Int) = perform { it.setBedTemperature(target) }
    fun prepareFilament() = perform { it.prepareFilament() }
    fun loadFilament(extruder: Extruder) = perform { it.loadFilament(extruder) }
    fun pausePrint() = perform { it.pausePrint() }
    fun resumePrint() = perform { it.resumePrint() }
    fun stopPrint() = perform { it.stopPrint() }
    fun reviewCalibrationPrint() = perform { it.reviewCalibrationPrint() }
    fun selectCorrection(x: Int, y: Int) = perform { it.selectCorrection(x, y) }
    fun applyCorrection() = perform { it.applyCorrection() }
    fun exitCalibration() = perform { it.exitCalibration() }
    fun reviewVerification() = perform { it.reviewVerification() }
    fun finish() = perform { it.finish() }
    fun cancel() = perform { it.cancel() }
}
