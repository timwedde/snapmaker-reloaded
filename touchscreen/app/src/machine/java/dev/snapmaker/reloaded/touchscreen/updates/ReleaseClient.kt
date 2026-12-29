package dev.snapmaker.reloaded.touchscreen.updates

import android.content.Context
import com.google.crypto.tink.subtle.Ed25519Verify
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal enum class UpdateComponent { TOUCHSCREEN, CONTROLLER }

internal data class ReleaseAsset(val name: String, val size: Long, val sha256: String)

internal data class ReleaseInfo(val tag: String, val notes: String, val versionName: String, val versionCode: Long,
    val controllerVersion: String, val apk: ReleaseAsset, val bundle: ReleaseAsset, val image: ReleaseAsset,
    val localComponents: Set<UpdateComponent>? = null) {
    fun asset(component: UpdateComponent) = when (component) {
        UpdateComponent.TOUCHSCREEN -> apk
        UpdateComponent.CONTROLLER -> bundle
    }
}

internal class ReleaseUnavailableException : IOException("No public release available")
internal class ReleaseVerificationException(cause: Throwable? = null) : SecurityException("Invalid release", cause)

private const val REPOSITORY = "timwedde/snapmaker-reloaded"
private const val LATEST = "https://api.github.com/repos/$REPOSITORY/releases/latest"
private const val DOWNLOADS = "https://github.com/$REPOSITORY/releases/download"
private const val MANIFEST_LIMIT = 64 * 1024
private const val NOTES_LIMIT = 8192
private val TAG = Regex("v[0-9]+[.][0-9]+[.][0-9]+")
private val HASH = Regex("[0-9a-f]{64}")
private val GITHUB_HOSTS = setOf("api.github.com", "github.com", "release-assets.githubusercontent.com",
    "objects.githubusercontent.com", "github-releases.githubusercontent.com")

/** Blocking IO. Only the signed manifest supplies version, path and digest information. */
internal class ReleaseClient(
    private val directory: File,
    private val publicKey: () -> ByteArray,
    private val open: (String) -> InputStream,
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "updates"), {
        val pem = context.assets.open("release-ed25519.pub").bufferedReader().use { it.readText() }
        Base64.getDecoder().decode(pem.lineSequence().filterNot { it.startsWith("-----") }.joinToString(""))
    }, ::githubStream)

    private val cache = File(directory, "release.json")
    private val verifier by lazy {
        // RFC 8410 SubjectPublicKeyInfo. Android 10 lacks a platform Ed25519 provider.
        val key = publicKey()
        require(key.size == 44 && key.copyOfRange(0, 12).toHexString() == "302a300506032b6570032100")
        Ed25519Verify(key.copyOfRange(12, 44))
    }

    fun latest(): ReleaseInfo {
        val latest = checked { JSONObject(fetch(LATEST, 512 * 1024).decodeToString()) }
        val tag = checked {
            require(latest.get("draft") == false && latest.get("prerelease") == false)
            latest.getString("tag_name").also { require(TAG.matches(it)) }
        }
        // GitHub prose is for display only. Never follow links or accept asset URLs from it.
        val notes = if (latest.isNull("body")) "" else latest.optString("body").take(NOTES_LIMIT)
        val manifest = fetch("$DOWNLOADS/$tag/manifest.json", MANIFEST_LIMIT)
        val signature = fetch("$DOWNLOADS/$tag/manifest.json.sig", 64)
        val release = parse(manifest, signature, notes)
        if (release.tag != tag) throw ReleaseVerificationException()
        remember(manifest, signature, release)
        return release
    }

    /** Import only named, signed siblings. Never flash or install directly from removable storage. */
    fun importLocal(directory: File, expectedBundleSha256: String? = null, requireController: Boolean = false,
        progress: (Long, Long) -> Unit = { _, _ -> }): ReleaseInfo {
        val root = directory.toPath()
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw ReleaseVerificationException()
        fun source(name: String): InputStream {
            val path = root.resolve(name)
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw ReleaseVerificationException()
            return Files.newInputStream(path, NOFOLLOW_LINKS)
        }
        val manifest = source("manifest.json").use { it.bounded(MANIFEST_LIMIT) }
        val signature = source("manifest.json.sig").use { it.bounded(64) }
        val release = parse(manifest, signature, "")
        val present = UpdateComponent.entries.filterTo(mutableSetOf()) {
            Files.exists(root.resolve(release.asset(it).name), NOFOLLOW_LINKS)
        }
        if (present.isEmpty() || (requireController && UpdateComponent.CONTROLLER !in present) || (expectedBundleSha256 != null &&
            (UpdateComponent.CONTROLLER !in present || release.bundle.sha256 != expectedBundleSha256)))
            throw ReleaseVerificationException()

        val local = release.copy(localComponents = present)
        val total = present.sumOf { release.asset(it).size }
        var done = 0L
        // Content-addressed files keep the previous release intact until the last move of release.json.
        val created = mutableListOf<File>()
        try {
            for (component in present) {
                val asset = release.asset(component)
                val target = payload(asset)
                if (!target.exists()) created.add(target)
                publish(target) { output ->
                    source(asset.name).use { input ->
                        if (!asset.matches(input, output) { count, _ -> progress(done + count, total) })
                            throw ReleaseVerificationException()
                    }
                }
                done += asset.size
            }
            remember(manifest, signature, local)
            return local
        } catch (e: Exception) {
            created.forEach { it.delete() }
            throw e
        }
    }

    private fun remember(manifest: ByteArray, signature: ByteArray, release: ReleaseInfo) {
        val encoder = Base64.getEncoder()
        val record = JSONObject().put("manifest", encoder.encodeToString(manifest))
            .put("signature", encoder.encodeToString(signature)).put("notes", release.notes)
        release.localComponents?.let { parts -> record.put("local", JSONArray(parts.map { it.name })) }
        publish(cache) { it.write(record.toString().encodeToByteArray()) }
        val keep = listOf(payload(release.apk), payload(release.bundle))
        directory.listFiles()?.filter { it.extension in setOf("apk", "bin") && it !in keep }?.forEach { it.delete() }
    }

    fun cached(): ReleaseInfo? {
        if (!cache.exists()) return null
        return checked {
            val record = JSONObject(cache.inputStream().use { it.bounded(256 * 1024) }.decodeToString())
            val decoder = Base64.getDecoder()
            val local = record.optJSONArray("local")?.let { values ->
                (0 until values.length()).mapTo(mutableSetOf()) { UpdateComponent.valueOf(values.getString(it)) }
            }
            parse(decoder.decode(record.getString("manifest")), decoder.decode(record.getString("signature")),
                record.getString("notes").take(NOTES_LIMIT)).copy(localComponents = local)
        }
    }

    private fun parse(bytes: ByteArray, signature: ByteArray, notes: String): ReleaseInfo = checked {
        require(bytes.size <= MANIFEST_LIMIT && signature.size == 64)
        verifier.verify(signature, bytes)
        val manifest = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
        require(manifest.get("schema") == 1 && manifest.get("repository") == REPOSITORY && manifest.get("target") == "A400")
        require(manifest.getString("commit").matches(Regex("[0-9a-f]{40}")))
        val tag = manifest.getString("tag")
        require(TAG.matches(tag))
        val screen = manifest.getJSONObject("touchscreen")
        require(screen.get("applicationId") == "dev.snapmaker.reloaded" && screen.get("version") == tag.drop(1))
        val code = screen.get("versionCode")
        require(code is Int && code > 0)
        val apk = screen.getJSONObject("apk").asset(128 * 1024 * 1024)
        require(apk.name == "Snapmaker-Reloaded-$tag.apk")
        val controller = manifest.getJSONObject("controller")
        val version = controller.getString("version")
        val image = controller.getJSONObject("image").asset(1024 * 1024)
        val bundle = controller.getJSONObject("bundle").asset(1024 * 1024)
        require(bundle.size == image.size + 48) // One controller entry and its outer SM3 table.
        val match = requireNotNull(Regex("SM3_(V[0-9]+[.][0-9]+[.][0-9]+)_[0-9]{8}[.]bin").matchEntire(bundle.name))
        require(match.groupValues[1] == version && image.name == "A400_MC_" + bundle.name.removePrefix("SM3_"))
        ReleaseInfo(tag, notes, tag.drop(1), code.toLong(), version, apk, bundle, image)
    }

    private fun JSONObject.asset(limit: Int): ReleaseAsset {
        val size = get("size")
        require(size is Int && size in 1..limit)
        val hash = getString("sha256")
        require(HASH.matches(hash))
        return ReleaseAsset(getString("name"), size.toLong(), hash)
    }

    fun download(release: ReleaseInfo, component: UpdateComponent, progress: (Long, Long) -> Unit = { _, _ -> }): File {
        if (release.localComponents != null) throw ReleaseVerificationException()
        val asset = release.asset(component)
        val target = staged(release, component)
        publish(target) { output ->
            open("$DOWNLOADS/${release.tag}/${asset.name}").use { input ->
                if (!asset.matches(input, output, progress)) throw ReleaseVerificationException()
            }
        }
        return target
    }

    /** Recheck both the signed metadata and the entire local file before each use, including recovery. */
    fun verifiedFile(release: ReleaseInfo, component: UpdateComponent): File? {
        val target = staged(release, component)
        val asset = release.asset(component)
        return target.takeIf { it.isFile && it.length() == asset.size && it.inputStream().use { input -> asset.matches(input) } }
    }

    private fun staged(release: ReleaseInfo, component: UpdateComponent): File {
        if (cached() != release || release.localComponents?.contains(component) == false)
            throw ReleaseVerificationException()
        return payload(release.asset(component))
    }

    private fun payload(asset: ReleaseAsset) = File(directory, "${asset.sha256}.${asset.name.substringAfterLast('.')}")

    private fun ReleaseAsset.matches(input: InputStream, output: OutputStream? = null,
        progress: ((Long, Long) -> Unit)? = null): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var received = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            received += count
            if (received > size) return false
            digest.update(buffer, 0, count)
            output?.write(buffer, 0, count)
            progress?.invoke(received, size)
        }
        return received == size && digest.digest().toHexString() == sha256
    }

    fun clear() { directory.deleteRecursively() }

    private fun publish(target: File, write: (OutputStream) -> Unit) {
        directory.mkdirs()
        val partial = File(directory, target.name + ".part")
        try {
            partial.outputStream().use { write(it); it.fd.sync() }
            Files.move(partial.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { partial.delete() }
    }

    private fun fetch(url: String, limit: Int) = open(url).use { it.bounded(limit) }

    private fun InputStream.bounded(limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) return output.toByteArray()
            if (output.size() + count > limit) throw ReleaseVerificationException()
            output.write(buffer, 0, count)
        }
    }

    private inline fun <T> checked(block: () -> T): T = try {
        block()
    } catch (e: GeneralSecurityException) {
        throw ReleaseVerificationException(e)
    } catch (e: JSONException) {
        throw ReleaseVerificationException(e)
    } catch (e: IllegalArgumentException) {
        throw ReleaseVerificationException(e)
    }
}

private fun githubStream(url: String): InputStream {
    var uri = URI(url)
    repeat(5) {
        if (uri.scheme != "https" || uri.userInfo != null || uri.port !in listOf(-1, 443) || uri.host !in GITHUB_HOSTS)
            throw ReleaseVerificationException()
        val connection = (uri.toURL().openConnection() as HttpsURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 30_000
            useCaches = false
            setRequestProperty("User-Agent", "Snapmaker-Reloaded")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            when (val status = connection.responseCode) {
                200 -> return object : FilterInputStream(connection.inputStream) {
                    override fun close() { try { super.close() } finally { connection.disconnect() } }
                }
                301, 302, 303, 307, 308 -> {
                    val location = connection.getHeaderField("Location") ?: throw IOException("Missing redirect")
                    uri = uri.resolve(location)
                    connection.disconnect()
                }
                404 -> if (url == LATEST) throw ReleaseUnavailableException() else throw IOException("Missing release file")
                else -> throw IOException("GitHub HTTP $status")
            }
        } catch (e: Exception) {
            connection.disconnect()
            throw e
        }
    }
    throw IOException("Too many redirects")
}
