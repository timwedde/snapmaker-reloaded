package dev.snapmaker.reloaded.touchscreen.jobs

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import dev.snapmaker.reloaded.jobs.EncodedThumbnail
import dev.snapmaker.reloaded.touchscreen.R
import java.io.FileInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

private data class ThumbnailKey(val path: String, val modified: Long, val offset: Long, val length: Long, val target: Int)
private class CachedThumbnail(val bitmap: ImageBitmap, val bytes: Int)

private val thumbnailCache = object : LruCache<ThumbnailKey, CachedThumbnail>(8 * 1024) {
    override fun sizeOf(key: ThumbnailKey, value: CachedThumbnail) = maxOf(1, value.bytes / 1024)
}

@Composable
internal fun JobThumbnail(job: StoredJob, size: Dp = 160.dp, placeholder: @Composable () -> Unit = {}) {
    val path = remember(job.directory) { job.directory.resolve("original.gcode") }
    GcodeThumbnail(path, job.metadata.thumbnail, size, job.modified, placeholder)
}

@Composable
internal fun GcodeThumbnail(path: Path, thumbnail: EncodedThumbnail?, size: Dp, modified: Long = 0L, placeholder: @Composable () -> Unit = {}) {
    val reference = thumbnail ?: run { placeholder(); return }
    val target = with(LocalDensity.current) { size.roundToPx() }
    val cached = remember(path, reference, target, modified) {
        if (modified != 0L) thumbnailCache.get(ThumbnailKey(path.toString(), modified, reference.offset, reference.length, target))?.bitmap else null
    }
    if (cached != null) {
        Image(cached, stringResource(R.string.file_thumbnail), Modifier.size(size))
        return
    }
    val bitmap by produceState<ImageBitmap?>(null, path, reference, target, modified) {
        value = null
        value = runInterruptible(Dispatchers.IO) {
            try { decodeThumbnail(path, reference, target, modified) }
            catch (_: Exception) { null }
        }
    }
    val decoded = bitmap
    if (decoded == null) placeholder()
    else Image(decoded, stringResource(R.string.file_thumbnail), Modifier.size(size))
}

private fun thumbnailStream(path: Path, reference: EncodedThumbnail): InputStream {
    val file = FileInputStream(path.toFile())
    try {
        file.channel.position(reference.offset)
        val bounded = object : InputStream() {
            var remaining = reference.length
            override fun read(): Int {
                if (remaining <= 0) return -1
                val byte = file.read()
                if (byte != -1) remaining--
                return byte
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (remaining <= 0) return -1
                val count = file.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
                if (count > 0) remaining -= count
                return count
            }
            override fun close() = file.close()
        }
        return Base64.getDecoder().wrap(bounded).buffered()
    } catch (failure: Throwable) { file.close(); throw failure }
}

private fun decodeThumbnail(path: Path, reference: EncodedThumbnail, target: Int, knownModified: Long): ImageBitmap? {
    val stamp = if (knownModified != 0L) knownModified else runCatching { Files.getLastModifiedTime(path).toMillis() }.getOrDefault(0L)
    val cacheKey = ThumbnailKey(path.toString(), stamp, reference.offset, reference.length, target)
    thumbnailCache.get(cacheKey)?.let { return it.bitmap }
    val pngBytes = thumbnailStream(path, reference).use { it.readBytes() }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > target && sample <= Int.MAX_VALUE / 2) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    val decoded = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, options) ?: return null
    val image = decoded.asImageBitmap()
    thumbnailCache.put(cacheKey, CachedThumbnail(image, decoded.allocationByteCount))
    return image
}
