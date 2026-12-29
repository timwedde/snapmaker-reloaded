package dev.snapmaker.reloaded.touchscreen.updates

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.edit
import dev.snapmaker.reloaded.touchscreen.MainActivity
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

internal enum class ApkInstallStatus { NONE, INSTALLING, INSTALLED, FAILED }

private const val PACKAGE = "dev.snapmaker.reloaded"
private const val PLATFORM = "c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8"
private const val RESULT = "$PACKAGE.APK_INSTALL_RESULT"

private fun PackageInfo.isPlatformBuild(): Boolean {
    val certificate = signingInfo?.apkContentsSigners?.singleOrNull() ?: return false
    return packageName == PACKAGE &&
        MessageDigest.getInstance("SHA-256").digest(certificate.toByteArray()).toHexString() == PLATFORM
}

/** The Ed25519-verified manifest authorizes the bytes. The platform certificate alone is public. */
internal class ApkInstaller(context: Context) {
    private val app = context.applicationContext
    private val pm = app.packageManager
    private val installer get() = pm.packageInstaller
    private val pending = app.getSharedPreferences("apk-install", Context.MODE_PRIVATE)

    private fun installed() = pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)

    /** The process can die before the result callback. Reconcile with Android, never replay a commit. */
    fun status(): ApkInstallStatus {
        if (staging.isLocked) return ApkInstallStatus.INSTALLING
        val id = pending.getInt("session", -1)
        if (id < 0) return ApkInstallStatus.NONE
        val current = installed()
        if (current.longVersionCode == pending.getLong("code", -1) &&
            current.versionName == pending.getString("version", null) && current.isPlatformBuild()
        ) return ApkInstallStatus.INSTALLED
        if (pending.getBoolean("failed", false)) return ApkInstallStatus.FAILED
        val session = installer.getSessionInfo(id) ?: return ApkInstallStatus.FAILED
        if (session.installerPackageName != app.packageName || session.appPackageName != app.packageName)
            return ApkInstallStatus.FAILED
        if (session.isCommitted && System.currentTimeMillis() - pending.getLong("started", 0) in 0L..300_000L)
            return ApkInstallStatus.INSTALLING
        // Discard a staging session left by a crash. Android can refuse to abandon a
        // commit already handed to PackageManager; keep the machine locked in that case.
        runCatching { installer.abandonSession(id) }
        return if (installer.getSessionInfo(id) == null) ApkInstallStatus.FAILED else ApkInstallStatus.INSTALLING
    }

    fun clearResult() {
        if (status() != ApkInstallStatus.INSTALLING) pending.edit { clear() }
    }

    @SuppressLint("UseKtx") // Persist the handoff synchronously and check that it reached disk.
    suspend fun install(apk: File, version: String, versionCode: Long, sha256: String, beforeCommit: suspend () -> Unit) {
        check(status() != ApkInstallStatus.INSTALLING && staging.tryLock()) { "An installation is in progress" }
        var id = -1
        var committed = false
        try {
            withContext(Dispatchers.IO) {
                val current = installed()
                check(current.isPlatformBuild() &&
                    app.checkSelfPermission("android.permission.INSTALL_SELF_UPDATES") == PackageManager.PERMISSION_GRANTED
                ) { "Self-update requires a platform-signed machine build" }
                // Android 10 collects archive certificates only when GET_SIGNATURES is set.
                // Keep using SigningInfo for the actual signer check.
                @Suppress("DEPRECATION")
                val flags = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
                val candidate = requireNotNull(pm.getPackageArchiveInfo(apk.absolutePath, flags))
                require(candidate.isPlatformBuild() && candidate.versionName == version &&
                    candidate.longVersionCode == versionCode && versionCode > current.longVersionCode
                ) { "Unexpected APK identity, signature or version" }
                val size = apk.length()
                id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(PACKAGE)
                    setSize(size)
                })
                check(pending.edit().clear().putInt("session", id).putLong("code", versionCode)
                    .putString("version", version).putLong("started", System.currentTimeMillis()).commit())
                installer.openSession(id).use { session ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    session.openWrite("base.apk", 0, size).use { output ->
                        DigestInputStream(apk.inputStream(), digest).use { input ->
                            require(input.copyTo(output) == size && digest.digest().toHexString() == sha256) {
                                "APK changed while preparing installation"
                            }
                        }
                        session.fsync(output)
                    }
                }
            }
            // PackageInstaller supplies the status extras, so the callback must be mutable and explicit.
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val callback = PendingIntent.getBroadcast(app, id,
                Intent(app, ApkInstallReceiver::class.java).setAction(RESULT), flags or PendingIntent.FLAG_ONE_SHOT)
            installer.openSession(id).use { session ->
                beforeCommit()
                currentCoroutineContext().ensureActive()
                session.commit(callback.intentSender)
                committed = true
            }
        } finally {
            if (!committed && id >= 0) runCatching { installer.abandonSession(id) }
            staging.unlock()
        }
    }

    internal fun result(intent: Intent) {
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (id < 0 || pending.getInt("session", -1) != id) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_SUCCESS) return
        android.util.Log.e("ReloadedUpdate", "Installer status $status: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
        // A platform-granted install needs no second user confirmation. Never launch
        // an arbitrary supplied intent or leave a pending confirmation unattended.
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) runCatching { installer.abandonSession(id) }
        pending.edit { putBoolean("failed", true) }
    }

    private companion object {
        val staging = Mutex()
    }
}

class ApkInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val installer = ApkInstaller(context)
        when (intent.action) {
            RESULT -> installer.result(intent)
            Intent.ACTION_MY_PACKAGE_REPLACED -> if (installer.status() == ApkInstallStatus.INSTALLED) {
                context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}
