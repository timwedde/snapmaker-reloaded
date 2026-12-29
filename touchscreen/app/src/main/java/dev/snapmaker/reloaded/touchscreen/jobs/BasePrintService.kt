package dev.snapmaker.reloaded.touchscreen.jobs

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.job.JobRunJournal
import dev.snapmaker.reloaded.job.MachiningReview
import dev.snapmaker.reloaded.job.RecoveryIntentStore
import dev.snapmaker.reloaded.machine.EmergencyObserver
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.touchscreen.ArtisanApplication
import dev.snapmaker.reloaded.touchscreen.MachineConnection
import dev.snapmaker.reloaded.touchscreen.MainActivity
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockSound
import dev.snapmaker.reloaded.touchscreen.machining.MachiningMachine
import dev.snapmaker.reloaded.touchscreen.machining.activeHead
import dev.snapmaker.reloaded.touchscreen.remote.LubanOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.file.Path

/** Shared foreground service ownership, workflow owners, notification setup, and safe scope teardown. */
abstract class BasePrintService : Service() {
    protected val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + EmergencyObserver {
            (application as ArtisanApplication).emergency.observe(it)
        }
    )

    lateinit var connection: MachineConnection
        protected set
    lateinit var luban: LubanOwner
        protected set
    lateinit var owner: PrintOwner
        protected set
    lateinit var maintenance: MaintenanceOwner
        protected set
    lateinit var dryer: DryerOwner
        protected set
    lateinit var zCalibration: ZCalibrationOwner
        protected set
    lateinit var autoCalibration: AutoCalibrationOwner
        protected set
    lateinit var manualCalibration: ManualCalibrationOwner
        protected set
    lateinit var xyCalibration: XyCalibrationOwner
        protected set
    lateinit var hotendReplacement: HotendReplacementOwner
        protected set
    lateinit var setup: FdmSetupOwner
        protected set
    lateinit var emergencyStop: EmergencyStopOwner
        protected set

    internal val currentMachine = MutableStateFlow<MachiningMachine?>(null)
    internal val machining = currentMachine.asStateFlow()
    protected var destroying = false
    protected var emergencyHandoff = 0L

    protected fun sessionRoot(): Path = filesDir.toPath().resolve("session")
    protected fun jobsRoot(): Path = filesDir.toPath().resolve("jobs")
    protected fun playCompletionCue() {
        (application as ArtisanApplication).sounds.play(StockSound.PROCEDURE_COMPLETE)
    }

    protected fun guardMachiningInventory(
        admitted: Boolean,
        modules: List<ModuleInfo>?,
        review: MachiningReview,
    ) {
        check(admitted && !destroying)
        check(luban.server.state.value.client == null ||
            review.checkpoint == null && luban.backend.attachedToMachining(review.head.deviceId))
        check((application as ArtisanApplication).emergency.state.value.observation == null)
        val inventory = checkNotNull(modules)
        check(inventory.activeHead() == review.head && review.enclosure in inventory &&
            inventory.filter { it.deviceId == 6 } == listOfNotNull(review.rotary)) { "Machine setup changed" }
    }

    protected fun initWorkflowOwners(
        leaseFactory: (String) -> () -> ControllerLease,
        foregroundFor: (String, Boolean) -> Unit,
        onCooldownError: (String) -> Unit = {},
    ) {
        val app = application as ArtisanApplication
        maintenance = MaintenanceOwner(scope, leaseFactory("maintenance"), { foregroundFor("maintenance", it) }, onCooldownError)
        dryer = DryerOwner(scope, leaseFactory("dryer"), { foregroundFor("dryer", it) })
        zCalibration = ZCalibrationOwner(scope, leaseFactory("zCalibration"), { foregroundFor("zCalibration", it) })
        autoCalibration = AutoCalibrationOwner(scope, leaseFactory("automatic"), { foregroundFor("automatic", it) })
        manualCalibration = ManualCalibrationOwner(scope, leaseFactory("manual"), { foregroundFor("manual", it) })
        xyCalibration = XyCalibrationOwner(this, scope, leaseFactory("xyCalibration"), { foregroundFor("xyCalibration", it) })
        hotendReplacement = HotendReplacementOwner(scope, leaseFactory("hotendReplacement"), { foregroundFor("hotendReplacement", it) })
        setup = FdmSetupOwner(this, scope, leaseFactory("setup"), { foregroundFor("setup", it) })
        emergencyStop = EmergencyStopOwner(
            scope,
            leaseFactory("emergency"),
            { foregroundFor("emergency", it) },
            verified = { app.emergency.verified() },
            observed = { app.emergency.updateExisting(it) },
        )
    }

    protected fun startPrintForegroundNotification(
        serviceClass: Class<*>,
        channelId: String,
        notificationId: Int,
        channelNameRes: Int,
        titleRes: Int,
        detailRes: Int,
        foregroundServiceType: Int,
    ) {
        startForegroundService(Intent(this, serviceClass))
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(channelId, getString(channelNameRes), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(titleRes))
            .setContentText(getString(detailRes))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        startForeground(notificationId, notification, foregroundServiceType)
    }

    protected fun createPrintOwner(
        controllerFactory: () -> ControllerLease,
        foreground: (Boolean) -> Unit,
        guardMachining: (MachiningReview) -> Unit,
    ): PrintOwner = PrintOwner(
        scope = scope,
        journal = JobRunJournal(sessionRoot()),
        recoveryIntent = RecoveryIntentStore(sessionRoot()),
        controllerFactory = controllerFactory,
        artifactRoot = jobsRoot(),
        nowMillis = android.os.SystemClock::elapsedRealtime,
        foreground = foreground,
        completionCue = ::playCompletionCue,
        artifactMutation = (application as ArtisanApplication).artifactMutation,
        guardMachining = guardMachining,
    )

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY
}
