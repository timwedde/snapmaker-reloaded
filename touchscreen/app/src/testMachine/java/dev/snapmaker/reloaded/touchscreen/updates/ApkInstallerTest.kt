package dev.snapmaker.reloaded.touchscreen.updates

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ApkInstallerTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val pm get() = app.packageManager.packageInstaller

    private fun interruptedSession(committed: Boolean): Int {
        val id = pm.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
        })
        // Robolectric leaves these OS-managed fields unset for API 29.
        val session = checkNotNull(pm.getSessionInfo(id))
        ReflectionHelpers.setField(session, "installerPackageName", app.packageName)
        ReflectionHelpers.setField(session, "isCommitted", committed)
        app.getSharedPreferences("apk-install", Context.MODE_PRIVATE).edit {
            putInt("session", id)
            putLong("code", app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode + 1)
            putString("version", "1.2.3")
            putLong("started", System.currentTimeMillis())
        }
        return id
    }

    @Test fun interruptedStagingIsAbandonedButACommittedReplacementKeepsTheMachineLocked() {
        val interrupted = interruptedSession(false)
        assertEquals(ApkInstallStatus.FAILED, ApkInstaller(app).status())
        assertNull(pm.getSessionInfo(interrupted))
        val committed = interruptedSession(true)
        ApkInstaller(app).clearResult()
        assertEquals(ApkInstallStatus.INSTALLING, ApkInstaller(app).status())
        pm.abandonSession(committed)
        assertEquals(ApkInstallStatus.FAILED, ApkInstaller(app).status())
        ApkInstaller(app).clearResult()
        assertEquals(ApkInstallStatus.NONE, ApkInstaller(app).status())
    }

    @Test fun staleFailureOrSuccessWithoutActualReplacementCannotAdvanceTheUpdate() {
        val id = interruptedSession(true)
        val installer = ApkInstaller(app)
        fun report(session: Int, status: Int) = installer.result(Intent()
            .putExtra(PackageInstaller.EXTRA_SESSION_ID, session)
            .putExtra(PackageInstaller.EXTRA_STATUS, status))
        report(id + 1, PackageInstaller.STATUS_FAILURE)
        report(id, PackageInstaller.STATUS_SUCCESS)
        assertEquals(ApkInstallStatus.INSTALLING, installer.status())
        ApkInstallReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertNull(shadowOf(app).nextStartedActivity)
        report(id, PackageInstaller.STATUS_PENDING_USER_ACTION)
        assertNull(pm.getSessionInfo(id))
        assertEquals(ApkInstallStatus.FAILED, installer.status())
    }
}
