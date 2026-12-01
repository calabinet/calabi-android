package net.calabi.app.rdp

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.IOException

/** Windows CF_DIB: opaque BGR pixels, bottom-up rows, four-byte row alignment. */
internal object RdpClipboardImage {
    const val MAX_BYTES = 32 * 1024 * 1024
    const val MAX_PNG_BYTES = 8 * 1024 * 1024
    private const val MAX_SIDE = 8192
    data class Payload(val dib: ByteArray, val png: ByteArray?) {
        fun clear() { dib.fill(0); png?.fill(0) }
    }

    fun isPng(data: ByteArray): Boolean = data.size >= 33 &&
        data.take(8) == listOf(137, 80, 78, 71, 13, 10, 26, 10).map { it.toByte() }

    fun readBounded(input: InputStream, limit: Int = MAX_PNG_BYTES): ByteArray? {
        require(limit > 0)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16384)
        while (true) {
            val n = input.read(buffer, 0, minOf(buffer.size, limit - out.size() + 1))
            if (n < 0) return out.toByteArray()
            if (out.size().toLong() + n > limit) return null
            out.write(buffer, 0, n)
        }
    }

    fun stride(width: Int, height: Int): Int {
        require(width in 1..MAX_SIDE && height in 1..MAX_SIDE)
        val stride = (width * 3 + 3) and -4
        require(40L + stride.toLong() * height <= MAX_BYTES)
        return stride
    }

    fun encode(width: Int, height: Int, row: (Int, IntArray) -> Unit): ByteArray {
        val stride = stride(width, height)
        val data = ByteArray(40 + stride * height)
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(40); putInt(width); putInt(height); putShort(1); putShort(24)
            putInt(0); putInt(stride * height)
        }
        val pixels = IntArray(width)
        for (y in 0 until height) {
            row(y, pixels)
            var offset = 40 + (height - 1 - y) * stride
            for (pixel in pixels) {
                val alpha = pixel ushr 24
                if (alpha == 255) {
                    data[offset++] = pixel.toByte()
                    data[offset++] = (pixel ushr 8).toByte()
                    data[offset++] = (pixel ushr 16).toByte()
                    continue
                }
                // BI_RGB has no alpha: flatten transparent pixels onto white.
                for (component in 0..2) {
                    val shift = component * 8
                    val value = (pixel ushr shift) and 255
                    data[offset++] = ((value * alpha + 255 * (255 - alpha) + 127) / 255).toByte()
                }
            }
        }
        return data
    }

    /** Called off the UI thread for a URI captured by a foreground user action. */
    fun read(resolver: ContentResolver, uri: Uri): Payload {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val started = android.os.SystemClock.elapsedRealtime()
        val original = resolver.openInputStream(uri).use { requireNotNull(it); readBounded(it) }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (original != null) BitmapFactory.decodeByteArray(original, 0, original.size, bounds)
        else resolver.openInputStream(uri).use { requireNotNull(it); BitmapFactory.decodeStream(it, null, bounds) }
        stride(bounds.outWidth, bounds.outHeight) // Bound allocation before decoding.
        val options = BitmapFactory.Options().apply { inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888 }
        val bitmap = if (original != null) requireNotNull(BitmapFactory.decodeByteArray(original, 0, original.size, options))
        else resolver.openInputStream(uri).use { requireNotNull(it); requireNotNull(BitmapFactory.decodeStream(it, null, options)) }
        return try {
            val rows = minOf(64, bitmap.height)
            val chunk = IntArray(bitmap.width * rows)
            var firstRow = -rows
            val dib = encode(bitmap.width, bitmap.height) { y, pixels ->
                if (y >= firstRow + rows) {
                    firstRow = y
                    bitmap.getPixels(chunk, 0, bitmap.width, 0, y, bitmap.width, minOf(rows, bitmap.height - y))
                }
                chunk.copyInto(pixels, startIndex = (y - firstRow) * bitmap.width,
                    endIndex = (y - firstRow + 1) * bitmap.width)
            }
            val png = if (original != null && isPng(original) && original.size < dib.size) original
            else {
                val out = object : ByteArrayOutputStream() {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (count.toLong() + len > minOf(MAX_PNG_BYTES, dib.size)) throw IOException("PNG limit")
                        super.write(b, off, len)
                    }
                    override fun write(b: Int) {
                        if (count >= minOf(MAX_PNG_BYTES, dib.size)) throw IOException("PNG limit")
                        super.write(b)
                    }
                }
                try {
                    if (bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
                        out.toByteArray().takeIf { isPng(it) && it.size < dib.size } else null
                } catch (_: IOException) { null }
            }
            android.util.Log.i("CalabiRdp", "image_prepare elapsed_ms=${android.os.SystemClock.elapsedRealtime() - started} dib_bytes=${dib.size} png_bytes=${png?.size ?: 0}")
            Payload(dib, png)
        } finally { bitmap.recycle() }
    }
}
