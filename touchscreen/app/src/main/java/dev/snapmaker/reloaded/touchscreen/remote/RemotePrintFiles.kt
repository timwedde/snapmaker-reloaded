package dev.snapmaker.reloaded.touchscreen.remote

import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.remote.RemotePrintStart
import dev.snapmaker.reloaded.touchscreen.machining.cncHeads
import dev.snapmaker.reloaded.touchscreen.machining.laserHeads
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal fun remoteWorkType(head: Int): WorkType? = when (head) {
    0, 13 -> WorkType.FDM
    in cncHeads -> WorkType.CNC
    in laserHeads -> WorkType.LASER
    else -> null
}

/** Resolves a stock filename/MD5 against published library artifacts. Run on I/O; never accepts a client path. */
class RemotePrintFiles(private val root: Path) {
    fun resolve(request: RemotePrintStart, checkActive: () -> Unit = {}): JobArtifact? {
        checkActive()
        val type = remoteWorkType(request.headType) ?: return null
        if (WorkType.fromFileName(request.fileName) != type || !Files.exists(root)) return null
        val matches = Files.list(root).use { paths ->
            paths.filter { Files.isDirectory(it, NOFOLLOW_LINKS) && !it.fileName.toString().startsWith(".") }
                .sorted().iterator().asSequence().mapNotNull { directory ->
                    checkActive()
                    val identity = try { JobArtifact.readUnverifiedIdentity(directory, checkActive) }
                    catch (failure: Exception) {
                        if (failure !is IOException && failure !is IllegalArgumentException) throw failure
                        checkActive()
                        null // An unreadable record is not a selectable library entry.
                    }
                    identity?.takeIf { it.fileName == request.fileName && it.originalMd5.equals(request.md5, ignoreCase = true) }
                        ?.let { directory to it.originalSha256 }
                }.toList()
        }
        checkActive()
        check(matches.map { it.second }.distinct().size <= 1) { "Remote filename and MD5 identify different local files" }
        // Identical imports have the same content identity. Resolve deterministically, then revalidate fully.
        val selected = matches.firstOrNull() ?: return null
        return JobArtifact.open(selected.first, checkActive).also { artifact ->
            check(artifact.identity.workType == type && artifact.identity.fileName == request.fileName &&
                artifact.identity.originalMd5.equals(request.md5, ignoreCase = true) &&
                artifact.identity.originalSha256 == selected.second) { "Remote file identity changed during selection" }
        }
    }
}
