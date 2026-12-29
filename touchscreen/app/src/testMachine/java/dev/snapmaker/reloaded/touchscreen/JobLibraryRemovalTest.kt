package dev.snapmaker.reloaded.touchscreen

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.jobs.JobLibraryViewModel
import dev.snapmaker.reloaded.touchscreen.jobs.SourceFiles
import dev.snapmaker.reloaded.touchscreen.jobs.FileTransfer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.nio.file.Files
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancelAndJoin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class JobLibraryRemovalTest {
    private val stores = mutableListOf<androidx.lifecycle.ViewModelStore>()
    private fun library(app: Application) = JobLibraryViewModel(app).also { model ->
        stores.add(androidx.lifecycle.ViewModelStore().apply { put("library", model) })
    }
    @org.junit.After fun clearModels() { stores.forEach { it.clear() } }

    @Test fun removingImportedCopyLeavesOriginalFileUntouched() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val original = Files.createTempFile("original-model", ".gcode")
        try {
            Files.write(original, "G1 X1\n".toByteArray())
            val model = library(app)
            awaitIdle(model)
            model.import(original.parent, original)
            awaitIdle(model)
            val stored = model.state.value.jobs.single()
            val directory = stored.directory
            JobArtifact.open(directory).validateIdentity()
            model.remove(stored)
            awaitIdle(model)
            assertTrue(model.state.value.jobs.isEmpty())
            assertFalse(Files.exists(directory))
            assertEquals("G1 X1\n", Files.readAllBytes(original).toString(Charsets.UTF_8))
            assertNull(model.state.value.error)
        } finally { Files.deleteIfExists(original) }
    }

    @Test fun internalCalibrationArtifactsStayOutsideTheOrdinaryLibrary() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val directory = app.filesDir.toPath().resolve("jobs/.xy-test")
        Files.createDirectories(directory.parent)
        val artifact = JobArtifact.import("G1 X1\n".byteInputStream(), directory, "calibrationXY.gcode")
        val model = library(app)
        awaitIdle(model)
        assertTrue(model.state.value.jobs.isEmpty())
        assertNull(model.state.value.error)
        artifact.validateIdentity()
    }

    @Test fun escapedOrRemovedSourceCannotPublishAPartialJob() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val media = Files.createTempDirectory("import-media")
        val outside = Files.createTempFile("outside", ".gcode")
        try {
            Files.write(outside, "G1 X1\n".toByteArray())
            val escaped = Files.createSymbolicLink(media.resolve("escape.gcode"), outside)
            assertTrue(SourceFiles.list(media, media).isEmpty())
            val alias = Files.createSymbolicLink(media.resolve("alias"), media)
            Files.createDirectory(media.resolve("models"))
            assertEquals(alias.resolve("models"), SourceFiles.list(alias, alias).single().path)
            val model = library(app)
            awaitIdle(model)
            for (source in listOf(escaped, media.resolve("removed.gcode"))) {
                model.import(media, source)
                awaitIdle(model)
                assertNotNull(model.state.value.error)
                assertTrue(model.state.value.jobs.isEmpty())
                Files.list(app.filesDir.toPath().resolve("jobs")).use { assertEquals(0L, it.count()) }
            }
            assertEquals("G1 X1\n", Files.readAllBytes(outside).toString(Charsets.UTF_8))
        } finally {
            Files.deleteIfExists(media.resolve("alias"))
            media.toFile().deleteRecursively()
            Files.deleteIfExists(outside)
        }
    }

    @Test fun changedSourceIsRejectedAndImportedArtifactSurvivesMediaRemoval() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val media = Files.createTempDirectory("import-media")
        try {
            val original = Files.write(media.resolve("part.gcode"), "G1 X1\n".toByteArray())
            val stream = SourceFiles.open(media, original)
            Files.write(original, "G1 X123\n".toByteArray())
            assertThrows(IllegalStateException::class.java) { stream.close() }
            val model = library(app)
            awaitIdle(model)
            model.import(media, original)
            awaitIdle(model)
            assertNull(model.state.value.error)
            val stored = model.state.value.jobs.single()
            Files.delete(original)
            Files.delete(media)
            val artifact = JobArtifact.open(stored.directory)
            artifact.validateIdentity()
            assertEquals("G1 X123\n", Files.readAllBytes(stored.directory.resolve("original.gcode")).toString(Charsets.UTF_8))
        } finally { media.toFile().deleteRecursively() }
    }

    @Test fun renamePreservesArtifactIdentityAndPersistsAcrossLibraryReload() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val source = Files.createTempFile("rename-source", ".gcode")
        try {
            Files.write(source, "G1 X1\n".toByteArray())
            val model = library(app)
            awaitIdle(model)
            model.import(source.parent, source)
            awaitIdle(model)
            val stored = model.state.value.jobs.single()
            model.rename(stored, "renamed.gcode")
            awaitIdle(model)
            assertNull(model.state.value.error)
            assertEquals("renamed.gcode", model.state.value.jobs.single().displayName)
            assertEquals(stored.identity, JobArtifact.open(stored.directory).identity)
            val reloaded = library(app)
            awaitIdle(reloaded)
            assertEquals("renamed.gcode", reloaded.state.value.jobs.single().displayName)
            assertEquals(stored.identity, reloaded.state.value.jobs.single().identity)
        } finally { Files.deleteIfExists(source) }
    }

    @Test fun bulkRemovalRejectsRetainedRecoveryArtifactBeforeDeletingAnything() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val source = Files.createTempFile("retained-source", ".gcode")
        val journal = dev.snapmaker.reloaded.job.JobRunJournal(app.filesDir.toPath().resolve("session"))
        try {
            Files.write(source, "G1 X1\n".toByteArray())
            val model = library(app)
            awaitIdle(model)
            repeat(2) { model.import(source.parent, source); awaitIdle(model) }
            val jobs = model.state.value.jobs
            journal.write(dev.snapmaker.reloaded.job.JobRunRecord(jobs.last().id, jobs.last().identity, dev.snapmaker.reloaded.job.JobPhase.UNKNOWN, null))
            model.removeAll(jobs)
            awaitIdle(model)
            assertNotNull(model.state.value.error)
            assertEquals(2, model.state.value.jobs.size)
            jobs.forEach { JobArtifact.open(it.directory).validateIdentity() }
        } finally { journal.clear(); Files.deleteIfExists(source) }
    }

    @Test fun sourceRenameAndBulkDeleteStayWithinVolumeAndRejectCollisions() {
        val volume = Files.createTempDirectory("usb-mutations")
        try {
            val first = Files.write(volume.resolve("one.gcode"), "G1 X1\n".toByteArray())
            Files.write(volume.resolve("two.gcode"), "G1 X2\n".toByteArray())
            assertThrows(IllegalArgumentException::class.java) { SourceFiles.rename(volume, first, "two.gcode") }
            assertThrows(IllegalArgumentException::class.java) { SourceFiles.rename(volume, first, "../escaped.gcode") }
            SourceFiles.rename(volume, first, "renamed.gcode")
            assertFalse(Files.exists(first))
            val renamed = volume.resolve("renamed.gcode")
            assertEquals("G1 X1\n", Files.readAllBytes(renamed).toString(Charsets.UTF_8))
            SourceFiles.remove(volume, SourceFiles.list(volume, volume), WorkType.FDM)
            assertTrue(SourceFiles.list(volume, volume).isEmpty())
        } finally { volume.toFile().deleteRecursively() }
    }

    @Test fun mixedFolderOperationsStayWithinTheSelectedWorkType() {
        val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
        val source = Files.createTempDirectory("mixed-jobs")
        val target = Files.createTempDirectory("export-jobs")
        try {
            val folder = Files.createDirectory(source.resolve("parts"))
            val cnc = Files.writeString(folder.resolve("mill.CNC"), ";header_type: cnc\nG1 X1\n")
            val laser = Files.writeString(folder.resolve("cut.nc"), ";header_type: laser\nG1 X2\n")
            val print = Files.writeString(folder.resolve("part.gcode"), "G1 X3\n")
            val selection = SourceFiles.list(source, source)
            assertThrows(IllegalArgumentException::class.java) { SourceFiles.rename(source, cnc, "mill.nc") }
            val transfer = FileTransfer(app, {}, {})
            transfer.toLocal(source, source, selection, WorkType.CNC)
            val model = library(app)
            awaitIdle(model)
            val job = model.state.value.jobs.single()
            assertEquals(WorkType.CNC, job.identity.workType)
            transfer.toUsb(target, "", listOf(job))
            assertArrayEquals(Files.readAllBytes(cnc), Files.readAllBytes(target.resolve("parts/mill.CNC")))
            SourceFiles.remove(source, selection, WorkType.LASER)
            assertFalse(Files.exists(laser))
            assertTrue(Files.exists(cnc))
            assertTrue(Files.exists(print))
        } finally { source.toFile().deleteRecursively(); target.toFile().deleteRecursively() }
    }

    @Test fun folderCopyPreservesGcodeHierarchyAndCannotOverwriteOrFollowSymlinks() {
        val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
        val source = Files.createTempDirectory("copy-source")
        val target = Files.createTempDirectory("copy-target")
        try {
            val nested = Files.createDirectories(source.resolve("models/parts"))
            val original = Files.write(nested.resolve("part.gcode"), "; header\r\nG1 X1\n".toByteArray())
            Files.write(source.resolve("models/test.gcode"), "G1 X2\n".toByteArray())
            val extra = Files.write(nested.resolve("keep.txt"), "keep".toByteArray())
            Files.createSymbolicLink(source.resolve("link"), nested)
            Files.createDirectories(source.resolve("LOST.DIR"))
            val selection = SourceFiles.list(source, source)
            assertEquals("models", selection.single().path.fileName.toString())
            val transfer = FileTransfer(app, {}, {})
            transfer.toLocal(source, source, selection, WorkType.FDM)
            val model = library(app)
            awaitIdle(model)
            val jobs = model.state.value.jobs
            assertEquals(setOf("models", "models/parts"), jobs.map { it.folder }.toSet())
            assertNull(model.state.value.pendingPrint)
            Files.createSymbolicLink(target.resolve("models"), source)
            assertThrows(IllegalArgumentException::class.java) { transfer.toUsb(target, "", jobs) }
            Files.delete(target.resolve("models"))
            transfer.toUsb(target, "", jobs)
            val result = target.resolve("models/parts/part.gcode")
            assertArrayEquals(Files.readAllBytes(original), Files.readAllBytes(result))
            assertFalse(Files.exists(target.resolve("models/parts/keep.txt")))
            Files.write(result, "existing file".toByteArray())
            assertThrows(IllegalArgumentException::class.java) { transfer.toUsb(target, "", jobs) }
            assertEquals("existing file", Files.readString(result))
            SourceFiles.remove(source, selection, WorkType.FDM)
            assertTrue(Files.exists(extra))
            assertFalse(Files.exists(original))
        } finally { source.toFile().deleteRecursively(); target.toFile().deleteRecursively() }
    }

    @Test fun emptyFoldersSurviveReloadAndExportAndDeleteOnlyForTheirToolhead() {
        val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
        val source = Files.createTempDirectory("empty-source")
        val target = Files.createTempDirectory("empty-target")
        try {
            Files.createDirectories(source.resolve("parts/empty"))
            val selection = SourceFiles.list(source, source)
            val transfer = FileTransfer(app, {}, {})
            transfer.toLocal(source, source, selection, WorkType.FDM)
            transfer.toLocal(source, source, selection, WorkType.CNC)
            val model = library(app)
            awaitIdle(model)
            val folders = model.state.value.folders.filter { it.type == WorkType.FDM }
            assertEquals(setOf("parts", "parts/empty"), folders.map { it.path }.toSet())
            transfer.toUsb(target, "", emptyList(), folders)
            assertTrue(Files.isDirectory(target.resolve("parts/empty")))
            model.removeSelection(emptyList(), folders)
            awaitIdle(model)
            val reloaded = library(app)
            awaitIdle(reloaded)
            assertEquals(listOf(WorkType.CNC, WorkType.CNC), reloaded.state.value.folders.map { it.type })
        } finally { source.toFile().deleteRecursively(); target.toFile().deleteRecursively() }
    }

    @Test fun localReplacementNeedsConsentAndNeverDiscardsRetainedOrUnvalidatedJobs() {
        val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
        val source = Files.createTempDirectory("replace-source")
        val journal = dev.snapmaker.reloaded.job.JobRunJournal(app.filesDir.toPath().resolve("session"))
        try {
            val old = app.jobImporter.import("part.gcode", { "G1 X1\n".byteInputStream() })
            val file = Files.writeString(source.resolve("part.gcode"), "G1 X2\n")
            fun copy(transfer: FileTransfer) = transfer.toLocal(source, source, SourceFiles.list(source, source), WorkType.FDM)
            assertThrows(IllegalArgumentException::class.java) { copy(FileTransfer(app, {}, {})) }
            val transfer = FileTransfer(app, {}, {}, confirm = { assertEquals(listOf("part.gcode"), it.collisions) })
            journal.write(dev.snapmaker.reloaded.job.JobRunRecord(old.id, old.identity, dev.snapmaker.reloaded.job.JobPhase.UNKNOWN, null))
            assertThrows(IllegalArgumentException::class.java) { copy(transfer) }
            journal.clear()
            Files.writeString(file, ";header_type: cnc\nG1 X2\n")
            assertThrows(IllegalArgumentException::class.java) { copy(transfer) }
            JobArtifact.open(old.directory).validateIdentity()
            Files.writeString(file, "G1 X3\n")
            copy(transfer)
            val model = library(app)
            awaitIdle(model)
            val replacement = model.state.value.jobs.single()
            assertNotEquals(old.id, replacement.id)
            assertFalse(Files.exists(old.directory))
            assertEquals("G1 X3\n", Files.readString(replacement.directory.resolve("original.gcode")))
        } finally { journal.clear(); source.toFile().deleteRecursively() }
    }

    @Test fun usbReplacementRechecksConsentTargetAndKeepsOriginalOnCancellation() {
        val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
        val target = Files.createTempDirectory("replace-target")
        try {
            val job = app.jobImporter.import("part.gcode", { "G1 X1\n".byteInputStream() })
            val file = Files.writeString(target.resolve("part.gcode"), "old")
            fun copy(transfer: FileTransfer) = transfer.toUsb(target, "", listOf(job))
            var cancel = false
            assertThrows(kotlinx.coroutines.CancellationException::class.java) {
                copy(FileTransfer(app, { if (cancel) throw kotlinx.coroutines.CancellationException() }, {},
                    confirm = {}, verifyVolume = { cancel = true }))
            }
            assertEquals("old", Files.readString(file))
            assertThrows(IllegalArgumentException::class.java) {
                copy(FileTransfer(app, {}, {}, confirm = { Files.writeString(file, "changed while waiting") }))
            }
            assertEquals("changed while waiting", Files.readString(file))
            copy(FileTransfer(app, {}, {}, confirm = { assertEquals(listOf("part.gcode"), it.collisions) }))
            assertEquals("G1 X1\n", Files.readString(file))
            Files.list(target).use { assertEquals(1L, it.count()) }
        } finally { target.toFile().deleteRecursively() }
    }

    @Test fun failedExportNeverPublishesCorruptBytesOrLeavesStagingFile() {
        val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
        val job = app.jobImporter.import("test.gcode", { "G1 X1\n".byteInputStream() })
        Files.write(job.directory.resolve("original.gcode"), "G1 X2\n".toByteArray())
        val target = Files.createTempDirectory("copy-target")
        try {
            assertThrows(IllegalStateException::class.java) {
                FileTransfer(app, {}, {}).toUsb(target, "", listOf(job))
            }
            Files.list(target).use { assertEquals(0, it.count()) }
        } finally { target.toFile().deleteRecursively() }
    }

    @Test fun idleControllerConnectionAllowsLocalRenameAndRemoval() {
        val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
        val source = Files.createTempFile("idle-mutations", ".gcode")
        try {
            Files.write(source, "G1 X1\n".toByteArray())
            val model = library(app)
            awaitIdle(model)
            model.import(source.parent, source)
            awaitIdle(model)
            app.controllerAccess.acquire().use {
                val job = model.state.value.jobs.single()
                model.rename(job, "idle-renamed.gcode")
                awaitIdle(model)
                assertNull(model.state.value.error)
                model.remove(model.state.value.jobs.single())
                awaitIdle(model)
                assertNull(model.state.value.error)
                assertTrue(model.state.value.jobs.isEmpty())
            }
        } finally { Files.deleteIfExists(source) }
    }

    @Test fun deletionQueuedDuringPreparationWaitsForReadyRecordThenRejectsSelectedArtifact() {
        val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
        val source = Files.createTempFile("prepare-mutation-race", ".gcode")
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val peer = dev.snapmaker.reloaded.simulator.SimulatedJobController()
        val journal = dev.snapmaker.reloaded.job.JobRunJournal(app.filesDir.toPath().resolve("session"))
        val owner = dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner(scope, journal,
            dev.snapmaker.reloaded.job.RecoveryIntentStore(app.filesDir.toPath().resolve("session")), {
                dev.snapmaker.reloaded.control.ControllerLease.owned(scope, {
                    entered.countDown()
                    check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "Preparation barrier timed out" }
                    peer
                })
            }, app.filesDir.toPath().resolve("jobs"), foreground = {}, artifactMutation = app.artifactMutation)
        try {
            Files.write(source, "G1 X1\n".toByteArray())
            val model = library(app)
            awaitIdle(model)
            model.import(source.parent, source)
            awaitIdle(model)
            val stored = model.state.value.jobs.single()
            kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(5000) { owner.busy.first { !it } } }
            owner.prepare(stored.directory)
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertNull(journal.read()) // Artifact is open, but preparation has not committed READY yet.
            model.remove(stored)
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
            assertTrue(model.state.value.busy)
            assertTrue(Files.exists(stored.directory))
            release.countDown()
            kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(5000) { owner.busy.first { !it } } }
            awaitIdle(model)
            assertNull(owner.error.value)
            assertEquals(dev.snapmaker.reloaded.job.JobPhase.READY, journal.read()!!.phase)
            assertNotNull(model.state.value.error)
            JobArtifact.open(stored.directory).validateIdentity()
        } finally {
            release.countDown()
            owner.close()
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeout(5000) { owner.busy.first { !it } }
                scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
            }
            peer.close()
            journal.clear()
            Files.deleteIfExists(source)
        }
    }

    private fun awaitIdle(model: JobLibraryViewModel) = awaitMainState { !model.state.value.busy }
}
