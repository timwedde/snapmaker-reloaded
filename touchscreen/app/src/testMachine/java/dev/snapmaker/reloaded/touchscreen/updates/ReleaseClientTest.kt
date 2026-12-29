package dev.snapmaker.reloaded.touchscreen.updates

import java.io.IOException
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ReleaseClientTest {
    @get:Rule val folder = TemporaryFolder()
    private val key = KeyPairGenerator.getInstance("Ed25519", "SunEC").generateKeyPair()
    private val api = "https://api.github.com/repos/timwedde/snapmaker-reloaded/releases/latest"
    private val base = "https://github.com/timwedde/snapmaker-reloaded/releases/download/v1.2.3/"
    private val apk = "Snapmaker-Reloaded-v1.2.3.apk"
    private val bundle = "SM3_V2.3.4_20261228.bin"
    private val files = mutableMapOf(
        api to """{"tag_name":"v1.2.3","draft":false,"prerelease":false,"body":"Notes"}""".toByteArray(),
        base + apk to ByteArray(170_000) { it.toByte() },
        base + bundle to ByteArray(1024) { (it * 3).toByte() },
        base + "A400_MC_V2.3.4_20261228.bin" to ByteArray(976),
    )
    private fun client() = ReleaseClient(folder.root, { key.public.encoded }) {
        files[it]?.inputStream() ?: throw IOException("Offline")
    }

    private fun publish(change: (JSONObject) -> Unit = {}) {
        fun asset(name: String): JSONObject {
            val bytes = files.getValue(base + name)
            return JSONObject().put("name", name).put("size", bytes.size)
                .put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
        }
        val manifest = JSONObject().put("schema", 1).put("repository", "timwedde/snapmaker-reloaded")
            .put("target", "A400").put("tag", "v1.2.3").put("commit", "a".repeat(40))
            .put("touchscreen", JSONObject().put("applicationId", "dev.snapmaker.reloaded")
                .put("version", "1.2.3").put("versionCode", 63).put("apk", asset(apk)))
            .put("controller", JSONObject().put("version", "V2.3.4").put("bundle", asset(bundle))
                .put("image", asset("A400_MC_V2.3.4_20261228.bin")))
        change(manifest)
        val bytes = manifest.toString(2).toByteArray()
        files[base + "manifest.json"] = bytes
        files[base + "manifest.json.sig"] = Signature.getInstance("Ed25519", "SunEC").run {
            initSign(key.private)
            update(bytes)
            sign()
        }
    }

    @Test fun signedBytesAndReleaseIdentityAreCheckedBeforeReplacingOfflineMetadata() {
        publish()
        val release = client().latest()
        files[base + "manifest.json"] = files.getValue(base + "manifest.json") + 32.toByte()
        assertThrows(ReleaseVerificationException::class.java) { client().latest() }
        publish { it.put("target", "Other") }
        assertThrows(ReleaseVerificationException::class.java) { client().latest() }
        publish { it.getJSONObject("touchscreen").getJSONObject("apk").put("name", "../other.apk") }
        assertThrows(ReleaseVerificationException::class.java) { client().latest() }
        publish { it.getJSONObject("controller").put("version", "V2.4.0") }
        assertThrows(ReleaseVerificationException::class.java) { client().latest() }
        assertEquals(release, client().cached())
        val cache = folder.root.resolve("release.json")
        cache.writeText(JSONObject(cache.readText()).put("signature", "AA==").toString())
        assertThrows(ReleaseVerificationException::class.java) { client().cached() }
    }

    @Test fun failedDownloadsPreserveGoodFilesAndOfflineRecoveryRechecksBothPayloads() {
        publish()
        val release = client().latest()
        for (component in UpdateComponent.entries) {
            val url = base + release.asset(component).name
            val original = files.getValue(url)
            val staged = client().download(release, component)
            for (bad in listOf(original.copyOf(original.size - 1), original + 0.toByte(), original.reversedArray())) {
                files[url] = bad
                assertThrows(ReleaseVerificationException::class.java) { client().download(release, component) }
                assertArrayEquals(original, staged.readBytes())
            }
        }
        files.clear()
        val offline = client()
        assertThrows(IOException::class.java) { offline.latest() }
        val cached = requireNotNull(offline.cached())
        for (component in UpdateComponent.entries) {
            val local = requireNotNull(offline.verifiedFile(cached, component))
            local.writeBytes(local.readBytes().reversedArray())
            assertNull(offline.verifiedFile(cached, component))
        }
        offline.clear()
        assertNull(offline.cached())
    }

    @Test fun removableImportCommitsOnlyAfterAllFilesVerifyAndPinsTheRecoveryImage() {
        publish()
        val previous = client().latest()
        val original = client().download(previous, UpdateComponent.TOUCHSCREEN)
        val usb = folder.newFolder("usb")
        files[base + apk] = files.getValue(base + apk).reversedArray()
        publish()
        for (name in listOf("manifest.json", "manifest.json.sig", apk)) {
            usb.resolve(name).writeBytes(files.getValue(base + name))
        }
        val controller = usb.resolve(bundle)
        val expected = previous.bundle.sha256
        assertThrows(ReleaseVerificationException::class.java) { client().importLocal(usb, expected) }
        controller.writeBytes(files.getValue(base + bundle).reversedArray())
        assertThrows(ReleaseVerificationException::class.java) { client().importLocal(usb) }
        assertEquals(previous, client().cached())
        assertEquals(original, client().verifiedFile(previous, UpdateComponent.TOUCHSCREEN))

        val linked = folder.newFile().also { it.writeBytes(files.getValue(base + bundle)) }
        controller.delete()
        Files.createSymbolicLink(controller.toPath(), linked.toPath())
        assertThrows(ReleaseVerificationException::class.java) { client().importLocal(usb) }
        controller.delete()
        val apkOnly = client().importLocal(usb)
        assertEquals(setOf(UpdateComponent.TOUCHSCREEN), apkOnly.localComponents)
        assertThrows(ReleaseVerificationException::class.java) { client().download(apkOnly, UpdateComponent.CONTROLLER) }

        controller.writeBytes(linked.readBytes())
        assertThrows(ReleaseVerificationException::class.java) { client().importLocal(usb, "0".repeat(64)) }
        val recovered = client().importLocal(usb, expected)
        usb.deleteRecursively()
        assertEquals(recovered, client().cached())
        assertEquals(UpdateComponent.entries.toSet(), recovered.localComponents)
        assertArrayEquals(linked.readBytes(), client().verifiedFile(recovered, UpdateComponent.CONTROLLER)?.readBytes())
    }
}
