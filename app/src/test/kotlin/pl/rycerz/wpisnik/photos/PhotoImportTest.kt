package pl.rycerz.wpisnik.photos

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.os.Looper
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import javax.imageio.ImageIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoImportTest {
    private fun encode(width: Int, height: Int, format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff438268.toInt())
        val out = ByteArrayOutputStream()
        assertTrue(bitmap.compress(format, 95, out))
        bitmap.recycle()
        return out.toByteArray()
    }

    private fun import(bytes: ByteArray, edge: Int = 2048) = runBlocking {
        PhotoImport.read(edge) { bytes.inputStream() }
    }

    private fun assertStill(photo: ImportedPhoto, width: Int, height: Int) {
        assertEquals("webp", photo.extension)
        val data = photo.bytes
        assertEquals("RIFF", data.decodeToString(0, 4))
        assertEquals("WEBP", data.decodeToString(8, 12))
        assertTrue(data.toString(Charsets.ISO_8859_1).contains("VP8 "))
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size)
        assertEquals(width, bitmap.width)
        assertEquals(height, bitmap.height)
        assertEquals(ColorSpace.get(ColorSpace.Named.SRGB), bitmap.colorSpace)
        bitmap.recycle()
        assertEquals(MessageDigest.getInstance("SHA-256").digest(data).toHexString(), photo.sha256)
    }

    @Test fun oneReadOffMainPreservesSmallImagesAndClosesTheStream() {
        var opened = 0
        var closed = false
        val source = encode(120, 80, Bitmap.CompressFormat.PNG)
        val photo = runBlocking {
            PhotoImport.read(1280) {
                assertNotSame(Looper.getMainLooper().thread, Thread.currentThread())
                opened++
                object : ByteArrayInputStream(source) {
                    override fun close() { closed = true }
                }
            }
        }
        assertEquals(1, opened)
        assertTrue(closed)
        assertStill(requireNotNull(photo), 120, 80)
    }

    @Test fun exifOrientationAppliesBeforeMetadataIsDropped() {
        val original = encode(3000, 1500, Bitmap.CompressFormat.JPEG)
        val tiff = "45786966000049492a0008000000010012010300010000000600000000000000".hexToByteArray()
        val app1 = "ffe10022".hexToByteArray() + tiff
        val comment = "fffe000b".hexToByteArray() + "GPS-PLACE".toByteArray()
        val bytes = original.copyOf(2) + app1 + comment + original.copyOfRange(2, original.size)
        for (edge in listOf(1280, 1600, 2048)) {
            val result = requireNotNull(import(bytes, edge))
            assertStill(result, edge / 2, edge)
            val text = result.bytes.toString(Charsets.ISO_8859_1)
            assertFalse(text.contains("GPS-PLACE"))
            assertFalse(text.contains("Exif"))
            assertFalse(text.contains("EXIF"))
        }
    }

    // One scan line at a time, so constructing a 50 MP test image costs very little memory.
    private fun png(width: Int, height: Int, animated: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        val sink = DataOutputStream(out)
        fun chunk(name: String, data: ByteArray) {
            val type = name.toByteArray()
            sink.writeInt(data.size)
            sink.write(type)
            sink.write(data)
            sink.writeInt(CRC32().apply { update(type); update(data) }.value.toInt())
        }
        sink.write("89504e470d0a1a0a".hexToByteArray())
        val header = ByteArrayOutputStream()
        DataOutputStream(header).apply {
            writeInt(width)
            writeInt(height)
            write(byteArrayOf(8, 0, 0, 0, 0))
        }
        chunk("IHDR", header.toByteArray())
        if (animated) chunk("acTL", "0000000200000000".hexToByteArray())
        val pixels = ByteArrayOutputStream()
        DeflaterOutputStream(pixels).use { stream ->
            val row = ByteArray(width + 1)
            repeat(height) { stream.write(row) }
        }
        chunk("IDAT", pixels.toByteArray())
        chunk("IEND", byteArrayOf())
        return out.toByteArray()
    }

    @Test fun largeImagesAndVeryThinPanoramasAreDownsampled() {
        assertStill(requireNotNull(import(png(10000, 5000))), 2048, 1024)
        assertStill(requireNotNull(import(png(30000, 2))), 2048, 1)
        assertNull(import(png(12000, 12000)))
    }

    @Test fun noPartialDecodeOrSilentAnimationFlattening() {
        assertNull(import(byteArrayOf()))
        assertNull(import("image/jpeg".toByteArray()))
        val jpeg = encode(100, 100, Bitmap.CompressFormat.JPEG)
        assertNull(import(jpeg.copyOf(jpeg.size / 2)))
        assertNull(import(png(20, 10, animated = true)))
        assertNull(import(jpeg, 0))
    }

    @Test fun providerAndSizeFailuresAreRecoverableButCancellationPropagates() {
        runBlocking {
            assertNull(PhotoImport.read { null })
            assertNull(PhotoImport.read { throw SecurityException() })
            assertNull(PhotoImport.read { throw IOException() })
            val source = object : InputStream() {
                var count = 0
                override fun read(): Int = error("Use the bounded bulk read")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    count += len
                    check(count <= PhotoImport.MAX_INPUT + 1)
                    return len
                }
            }
            assertNull(PhotoImport.read { source })
            assertEquals(PhotoImport.MAX_INPUT + 1, source.count)
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { PhotoImport.read { throw CancellationException() } }
        }
    }

    private val palette = "47494638396101000100800000000000ffffff".hexToByteArray()
    private val loop = "21ff0b4e45545343415045322e300301000000".hexToByteArray()
    private val first = "21f90400050000002c0000000001000100000202440100".hexToByteArray()
    private val second = "21f904000c0000002c00000000010001000002024c0100".hexToByteArray()
    private val end = byteArrayOf(0x3b)

    @Test fun gifKeepsBothFramesTheirDelaysAndLoopButNoCommentOrApplicationData() {
        val clean = palette + loop + first + second + end
        val comment = "21fe03".hexToByteArray() + "GPS".toByteArray() + byteArrayOf(0)
        val xmp = "21ff0b".hexToByteArray() + "XMP DataXMP".toByteArray() + comment.drop(2).toByteArray()
        val dirty = palette + loop + comment + first + xmp + second + end + "trailing".toByteArray()
        for (source in listOf(clean, dirty)) {
            val photo = requireNotNull(import(source))
            assertEquals("gif", photo.extension)
            assertArrayEquals(clean, photo.bytes)
            assertEquals(MessageDigest.getInstance("SHA-256").digest(clean).toHexString(), photo.sha256)
        }
        assertStill(requireNotNull(import(palette + first + end)), 1, 1)
        assertNull(import(clean.dropLast(2).toByteArray()))
        assertNull(import(palette + loop + first + second.copyOf(15) + end))
        val damaged = second.copyOf().apply { fill(0, size - 3) }
        assertNull(import(palette + loop + first + damaged + end))
    }

    @Test fun animationLimitsApplyBeforeRetainingTheSequence() {
        val max = ByteArrayOutputStream().apply {
            write(palette)
            repeat(1000) { write(first) }
            write(end)
        }.toByteArray()
        assertArrayEquals(max, requireNotNull(import(max)).bytes)
        assertNull(import(palette + second + max.copyOfRange(palette.size, max.size)))
        assertNull(import((palette + first + second + end).copyOf(PhotoImport.MAX_PHOTO + 1)))
        val noTable = palette.copyOf(13).apply { this[10] = 0 }
        assertNull(import(noTable + first + second + end))
        val huge = palette.copyOf().apply { "00100010".hexToByteArray().copyInto(this, 6) }
        assertNull(import(huge + first + second + end))
        val badLoop = loop.copyOf().apply { this[15] = 2 }
        assertNull(import(palette + badLoop + first + second + end))
    }

    @Test fun gifWithDictionaryGrowthAndMultipleSubBlocksRetainsItsFrames() {
        val pixels = BufferedImage(200, 125, BufferedImage.TYPE_BYTE_INDEXED)
        val random = java.util.Random(48)
        repeat(pixels.width) { x ->
            repeat(pixels.height) { y -> pixels.raster.setSample(x, y, 0, random.nextInt(256)) }
        }
        val single = ByteArrayOutputStream().apply {
            assertTrue(ImageIO.write(pixels, "gif", this))
        }.toByteArray()
        assertTrue(single.size > 20000)
        val source = single.copyOf(single.size - 1) + second + end
        assertArrayEquals(source, requireNotNull(import(source)).bytes)
    }

    @Test fun animatedWebPStripsOuterAndNestedMetadataAndRecomputesChunkSizes() {
        fun little(value: Int) = ByteArray(4) { (value ushr (8 * it)).toByte() }
        fun chunk(name: String, bytes: ByteArray) = name.toByteArray() + little(bytes.size) +
            bytes + ByteArray(bytes.size % 2)
        // ANMF embeds an image chunk, not another WebP file or the encoder's colour profile.
        val encoded = encode(8, 8, Bitmap.CompressFormat.WEBP_LOSSY)
        val buffer = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN)
        var start = 12
        while (encoded.decodeToString(start, start + 4) != "VP8 ") {
            val size = buffer.getInt(start + 4)
            start += 8 + size + size % 2
        }
        val count = buffer.getInt(start + 4)
        val frame = encoded.copyOfRange(start, start + 8 + count + count % 2)
        fun animation(dirty: Boolean): ByteArray {
            val extra = if (dirty) chunk("EXIF", "GPS".toByteArray()) else byteArrayOf()
            val header = chunk("VP8X", byteArrayOf(if (dirty) 10 else 2) + "000000070000070000".hexToByteArray())
            val control = chunk("ANIM", ByteArray(6))
            fun image(delay: Int) = chunk("ANMF", "000000000000070000070000".hexToByteArray() +
                little(delay) + frame + extra)
            return chunk("RIFF", "WEBP".toByteArray() + header + control + image(35) + image(70) + extra)
        }
        val clean = animation(false)
        for (source in listOf(clean, animation(true) + "tail".toByteArray())) {
            val photo = requireNotNull(import(source))
            assertEquals("webp", photo.extension)
            assertArrayEquals(clean, photo.bytes)
        }
        assertNull(import(clean.dropLast(1).toByteArray()))
        val wide = clean.copyOf().apply { "ffff00".hexToByteArray().copyInto(this, 24) }
        assertNull(import(wide))
        val damaged = clean.copyOf()
        damaged.fill(0, damaged.size - frame.size + 8)
        assertNull(import(damaged))
    }
}
