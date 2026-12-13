package pl.rycerz.wpisnik.photos

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.data.PHOTO_SIZES

internal class ImportedPhoto(val bytes: ByteArray, val extension: String) {
    val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
}

internal object PhotoImport {
    const val MAX_INPUT = 32 shl 20
    const val MAX_PHOTO = 8 shl 20
    private val decoder = Mutex()

    /** Open once while the caller has the grant. Only the processed result can leave this operation. */
    suspend fun read(longEdge: Int = 2048, open: () -> InputStream?): ImportedPhoto? =
        withContext(Dispatchers.IO) {
            if (longEdge !in PHOTO_SIZES) return@withContext null
            decoder.withLock {
                try {
                    val source = open()?.use { it.readBounded() } ?: return@withLock null
                    val context = currentCoroutineContext()
                    context.ensureActive()
                    val photo = animation(source) { context.ensureActive() } ?: still(source, longEdge)
                    context.ensureActive()
                    photo.takeIf { it.bytes.size in 1..MAX_PHOTO }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Providers may revoke access or fail partway through a read. Never expose their messages.
                    null
                }
            }
        }

    // Ignore available() and provider size hints. Avoid a growing contiguous buffer for large originals.
    private suspend fun InputStream.readBounded(): ByteArray {
        val chunks = mutableListOf<ByteArray>()
        var size = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val block = ByteArray(minOf(65536, MAX_INPUT - size + 1))
            var used = 0
            while (used < block.size) {
                val count = read(block, used, block.size - used)
                if (count < 0) break
                require(count in 1..(block.size - used))
                used += count
            }
            size += used
            require(size <= MAX_INPUT)
            chunks.add(block)
            if (used < block.size) break
        }
        val bytes = ByteArray(size)
        var at = 0
        for (chunk in chunks) {
            val count = minOf(chunk.size, size - at)
            chunk.copyInto(bytes, at, 0, count)
            at += count
        }
        return bytes
    }

    private fun still(bytes: ByteArray, edge: Int): ImportedPhoto {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(bytes)) { decoder, info, _ ->
            require(!info.isAnimated)
            val (width, height) = info.size.let { it.width to it.height }
            require(width in 1..65535 && height in 1..65535 && width.toLong() * height <= 100_000_000)
            val longest = maxOf(width, height)
            if (longest > edge) {
                fun scaled(n: Int) = (n.toDouble() * edge / longest).roundToInt().coerceAtLeast(1)
                decoder.setTargetSize(scaled(width), scaled(height))
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
        try {
            require(maxOf(bitmap.width, bitmap.height) <= edge)
            val out = ByteArrayOutputStream()
            require(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, out))
            return ImportedPhoto(out.toByteArray().withoutStillMetadata(), "webp")
        } finally {
            bitmap.recycle()
        }
    }
}
