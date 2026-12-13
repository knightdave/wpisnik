package pl.rycerz.wpisnik.photos

import android.graphics.ImageDecoder
import java.io.ByteArrayOutputStream

/** A null result allows still decoding. Throw on invalid or unsupported sequences to prevent flattening. */
internal fun animation(data: ByteArray, checkActive: () -> Unit): ImportedPhoto? {
    val budget = FrameBudget(checkActive)
    when {
        data.at(0, "GIF89a") || data.at(0, "GIF87a") -> return data.gif(budget)
        data.at(0, "RIFF") && data.at(8, "WEBP") -> return data.webP(budget)
        data.at(1, "PNG") -> {
            // Some platform versions decode just the fallback image of an animated PNG.
            var p = 8
            while (p <= data.size - 12) {
                require(!data.at(p + 4, "acTL"))
                if (data.at(p + 4, "IDAT")) break
                val size = data.bigEndian(p)
                require(size in 0..data.size - p - 12)
                p += 12 + size
            }
        }
        data.at(4, "ftyp") -> {
            val end = data.bigEndian(0)
            require(end in 16..data.size && end % 4 == 0)
            for (p in 8 until end step 4) {
                if (p == 12) continue
                require(!data.at(p, "avis") && !data.at(p, "msf1") &&
                    !data.at(p, "hevc") && !data.at(p, "hevx"))
            }
        }
    }
    return null
}

private fun ByteArray.at(p: Int, s: String): Boolean =
    p <= size - s.length && s.indices.all { this[p + it].toInt() == s[it].code }

private fun ByteArray.u(p: Int) = this[p].toInt() and 255
private fun ByteArray.short(p: Int) = u(p) or (u(p + 1) shl 8)
private fun ByteArray.triple(p: Int) = short(p) or (u(p + 2) shl 16)
private fun ByteArray.little(p: Int) = triple(p) or (u(p + 3) shl 24)
private fun ByteArray.bigEndian(p: Int) = Integer.reverseBytes(little(p))

private const val MAX_CANVAS = 16_000_000L

// Small compressed files can still require billions of pixels of decoding. Count the
// actual rectangles so that small updates on a large canvas do not pay for the canvas.
private class FrameBudget(val checkActive: () -> Unit) {
    var count = 0
        private set
    private var remaining = 512_000_000L

    fun take(width: Int, height: Int) {
        checkActive()
        count++
        remaining -= width.toLong() * height
        require(count <= 1000 && remaining >= 0)
    }
}

// Decoding an animation as a single bitmap validates only its first frame. Ask the platform
// to decode each standalone frame, without retaining its pixels or changing the encoded image.
private fun ByteArrayOutputStream.validateFrame(width: Int, height: Int) {
    val source = ImageDecoder.createSource(toByteArray())
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        require(info.size.width == width && info.size.height == height)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetSize(1, 1)
    }.recycle()
}

private fun ByteArray.gif(budget: FrameBudget): ImportedPhoto? {
    val width = short(6)
    val height = short(8)
    fun table(flags: Int) = if (flags and 128 == 0) 0 else 6 shl (flags and 7)
    val globalTable = table(u(10))
    var p = 13 + globalTable
    // Large single-frame GIFs can still be downsampled. Only build a copy for a possible animation.
    val out = if (size <= PhotoImport.MAX_PHOTO) ByteArrayOutputStream(size) else null
    out?.write(this, 0, p)
    fun subBlocks() {
        while (true) {
            val length = u(p++)
            if (length == 0) return
            p += length
        }
    }

    while (true) {
        val start = p
        when (u(p++)) {
            0x3b -> {
                require(budget.count > 0)
                if (budget.count == 1) return null
                requireNotNull(out)
                out.write(0x3b)
                return ImportedPhoto(out.toByteArray(), "gif")
            }
            0x21 -> when (u(p++)) {
                0xf9 -> {
                    require(u(p) == 4 && u(p + 5) == 0)
                    p += 6
                }
                0xff -> {
                    val loop = u(p) == 11 && (at(p + 1, "NETSCAPE2.0") || at(p + 1, "ANIMEXTS1.0"))
                    subBlocks()
                    if (!loop) continue
                    // A loop block has exactly one three-byte field. Reject extra data hidden behind it.
                    require(p - start == 19 && u(start + 14) == 3 && u(start + 15) == 1)
                }
                0xfe -> {
                    subBlocks()
                    continue
                }
                else -> error("Unsupported GIF extension")
            }
            0x2c -> {
                val w = short(p + 4)
                val h = short(p + 6)
                budget.take(w, h)
                if (budget.count > 1) require(out != null && width.toLong() * height <= MAX_CANVAS)
                require(w in 1..width - short(p) && h in 1..height - short(p + 2))
                val localTable = table(u(p + 8))
                require(globalTable != 0 || localTable != 0)
                p = gifImageEnd(p + 9 + localTable, w.toLong() * h)
            }
            else -> error("Invalid GIF block")
        }
        require(p <= size)
        out?.write(this, start, p - start)
    }
}

// A bitmap decoder may fill a damaged GIF frame with zeroes and report success. Walk its
// LZW codes to check the pixel count and the terminator. Only dictionary lengths are needed.
private fun ByteArray.gifImageEnd(start: Int, pixels: Long): Int {
    var p = start
    val minimum = u(p++)
    require(minimum in 2..8)
    val clear = 1 shl minimum
    val stop = clear + 1
    val lengths = IntArray(4096) { 1 }
    var next = stop + 1
    var width = minimum + 1
    var previous = 0
    var remaining = pixels
    var bits = 0
    var buffered = 0
    var block = 0
    while (true) {
        while (buffered < width) {
            if (block == 0) {
                block = u(p++)
                require(block > 0)
            }
            bits = bits or (u(p++) shl buffered)
            buffered += 8
            block--
        }
        val code = bits and ((1 shl width) - 1)
        bits = bits ushr width
        buffered -= width
        when (code) {
            clear -> {
                next = stop + 1
                width = minimum + 1
                previous = 0
            }
            stop -> {
                require(remaining == 0L && block == 0 && u(p) == 0)
                return p + 1
            }
            else -> {
                require(code < next || code == next && previous > 0)
                val count = if (code == next) previous + 1 else lengths[code]
                remaining -= count
                require(remaining >= 0L)
                if (previous != 0 && next < lengths.size) {
                    lengths[next++] = previous + 1
                    if (next == (1 shl width) && width < 12) width++
                }
                previous = count
            }
        }
    }
}

private inline fun ByteArray.chunks(start: Int, end: Int, visit: (Int, Int) -> Unit) {
    var p = start
    while (p < end) {
        require(end - p >= 8)
        val length = little(p + 4)
        require(length in 0..end - p - 8)
        visit(p, length)
        p += 8 + length + (length and 1)
    }
    require(p == end)
}

private fun ByteArrayOutputStream.chunk(source: ByteArray, p: Int, length: Int) {
    write(source, p, length + 8)
    if (length % 2 == 1) write(0)
}

private fun ByteArrayOutputStream.length(value: Int) {
    for (shift in 0..24 step 8) write(value ushr shift)
}

/** Only for Bitmap.compress output, after conversion to sRGB. Some encoders add a redundant ICC profile.
 * Keep the lossy pixels and any alpha plane unchanged. Only alpha needs the extended header. */
internal fun ByteArray.withoutStillMetadata(): ByteArray {
    require(at(0, "RIFF") && at(8, "WEBP") && little(4) == size - 8)
    var alpha = 0
    var pixels = 0
    chunks(12, size) { offset, length ->
        when {
            at(offset, "ALPH") -> {
                require(at(12, "VP8X") && little(16) == 10 && alpha == 0 && pixels == 0 && length > 0)
                alpha = offset
            }
            at(offset, "VP8 ") -> {
                require(pixels == 0 && length >= 10)
                pixels = offset
            }
        }
    }
    require(pixels != 0)
    fun padded(offset: Int) = little(offset + 4).let { 8 + it + (it and 1) }
    if (pixels == 12 && pixels + padded(pixels) == size) return this
    val header = if (alpha == 0) 12 else 30
    val pixelStart = header + if (alpha == 0) 0 else padded(alpha)
    val result = copyOf(pixelStart + padded(pixels))
    for (i in 0..3) result[4 + i] = ((result.size - 8) ushr (8 * i)).toByte()
    if (alpha != 0) {
        result[20] = 0x10
        copyInto(result, header, alpha, alpha + padded(alpha))
    }
    copyInto(result, pixelStart, pixels, pixels + padded(pixels))
    return result
}

private fun ByteArray.webP(budget: FrameBudget): ImportedPhoto? {
    val length = little(4)
    require(length in 4..size - 8)
    val end = length + 8
    if (!at(12, "VP8X") || u(20) and 2 == 0) {
        chunks(12, end) { p, _ -> require(!at(p, "ANIM") && !at(p, "ANMF")) }
        return null
    }

    require(size <= PhotoImport.MAX_PHOTO && little(16) == 10)
    val width = triple(24) + 1
    val height = triple(27) + 1
    require(width <= 65535 && height <= 65535 && width.toLong() * height <= MAX_CANVAS)
    // Preflight every rectangle before starting expensive platform decodes.
    chunks(30, end) { p, n ->
        if (at(p, "ANMF")) {
            require(n >= 16)
            val w = triple(p + 14) + 1
            val h = triple(p + 17) + 1
            require(2 * triple(p + 8) + w <= width && 2 * triple(p + 11) + h <= height)
            budget.take(w, h)
        }
    }
    require(budget.count > 0)
    val out = ByteArrayOutputStream(length)
    out.write(this, 8, 12)
    out.write(u(20) and 0x12) // Keep only animation and alpha.
    out.write(ByteArray(3))
    out.write(this, 24, 6)
    var started = false
    chunks(30, end) { p, n ->
        when {
            at(p, "ANIM") -> {
                require(!started && n == 6)
                started = true
                out.chunk(this, p, n)
            }
            at(p, "ANMF") -> {
                require(started)
                budget.checkActive()
                val frame = ByteArrayOutputStream()
                var image = false
                var alpha = false
                chunks(p + 24, p + 8 + n) { q, count ->
                    when {
                        at(q, "ALPH") -> {
                            require(!alpha && !image && count > 0)
                            alpha = true
                            frame.chunk(this, q, count)
                        }
                        at(q, "VP8 ") || at(q, "VP8L") -> {
                            require(!image && count >= 5)
                            image = true
                            frame.chunk(this, q, count)
                        }
                    }
                }
                require(image)
                val picture = ByteArrayOutputStream(30 + frame.size())
                picture.write(this, 0, 4)
                picture.length(22 + frame.size())
                picture.write(this, 8, 12)
                picture.length(u(20) and 0x10)
                picture.write(this, p + 14, 6)
                frame.writeTo(picture)
                picture.validateFrame(triple(p + 14) + 1, triple(p + 17) + 1)
                out.write(this, p, 4)
                out.length(frame.size() + 16)
                out.write(this, p + 8, 16)
                frame.writeTo(out)
            }
            // Drop other chunks, including EXIF, XMP and colour profiles.
        }
    }
    val result = ByteArrayOutputStream(out.size() + 8)
    result.write(this, 0, 4)
    result.length(out.size())
    out.writeTo(result)
    return ImportedPhoto(result.toByteArray(), "webp")
}
