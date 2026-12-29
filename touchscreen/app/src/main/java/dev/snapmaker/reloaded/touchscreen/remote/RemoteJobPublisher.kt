package dev.snapmaker.reloaded.touchscreen.remote

import android.content.Context
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.remote.VerifiedRemoteFile
import dev.snapmaker.reloaded.touchscreen.ArtisanApplication
import dev.snapmaker.reloaded.touchscreen.jobs.StoredJob
import java.nio.file.Files

/** Publication adapter only; never selects a job, opens serial or starts a listener. */
class RemoteJobPublisher(context: Context) {
    private val application = context.applicationContext as ArtisanApplication
    fun publish(file: VerifiedRemoteFile, checkActive: () -> Unit): StoredJob {
        require(WorkType.fromFileName(file.fileName) == WorkType.FDM) { "Remote uploads support FDM only" }
        return application.jobImporter.import(file.fileName, { Files.newInputStream(file.path) }, checkActive) { artifact ->
            check(artifact.identity.originalBytes == file.length &&
                artifact.identity.originalMd5 == file.md5 && artifact.identity.originalSha256 == file.sha256) {
                "Remote file changed before publication"
            }
        }
    }
}
