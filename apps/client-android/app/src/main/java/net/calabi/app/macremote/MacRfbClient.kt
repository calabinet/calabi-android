package net.calabi.app.macremote

import android.graphics.Bitmap
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.math.min

/**
 * Pure-Kotlin RFB (VNC) client for macOS Screen Sharing login window mode.
 * Mirrors apps/client/internal/macremote/rfb/{client,zrle}.go: Apple account auth (type 30),
 * ZRLE / CopyRect / Raw decoding, pointer & X11 key input.
 */
internal class MacRfbClient(
    private val input: DataInputStream,
    private val output: OutputStream,
    private val listener: Listener,
) {
    interface Listener {
        fun onLoginScreenReady(width: Int, height: Int)
        fun onPicture(bitmap: Bitmap, remoteWidth: Int, remoteHeight: Int, lit: Boolean)
        fun onAuthFailed(reason: String)
        fun onClosed(error: String?)
    }

    private val closed = AtomicBoolean(false)
    private val writeLock = Any()
    private val fbLock = Any()
    private var fb: ZrleFramebuffer? = null
    @Volatile var remoteWidth = 0
        private set
    @Volatile var remoteHeight = 0
        private set
    private var lastEmitAt = 0L
    private var lastFingerprint = 0L
    private var emittedAny = false

    fun run(account: String, passwordChars: CharArray) {
        try {
            handshakeAndAuth(account, passwordChars)
            listener.onLoginScreenReady(remoteWidth, remoteHeight)
            readLoop()
            if (!closed.get()) listener.onClosed(null)
        } catch (e: AuthFailedException) {
            if (!closed.get()) listener.onAuthFailed(e.message.orEmpty())
        } catch (e: Exception) {
            if (!closed.get()) {
                val msg = if (e is EOFException) null else e.message
                listener.onClosed(msg)
            }
        } finally {
            passwordChars.fill('\u0000')
            close()
        }
    }

    private fun handshakeAndAuth(account: String, passwordChars: CharArray) {
        val banner = ByteArray(12)
        input.readFully(banner)
        if (String(banner, 0, 4, Charsets.US_ASCII) != "RFB ") {
            throw IOException("not an RFB server")
        }
        writeRaw(banner)

        val typeCount = input.readUnsignedByte()
        if (typeCount == 0) {
            throw IOException("server refused: ${readReason()}")
        }
        val types = ByteArray(typeCount)
        input.readFully(types)
        if (types.none { (it.toInt() and 0xff) == SEC_APPLE }) {
            throw IOException("server offers no Apple account login")
        }
        writeRaw(byteArrayOf(SEC_APPLE.toByte()))

        authApple(account, passwordChars)

        val result = input.readInt()
        if (result != 0) {
            throw AuthFailedException(readReason())
        }

        // ClientInit: shared = 1
        writeRaw(byteArrayOf(1))

        val w = input.readUnsignedShort()
        val h = input.readUnsignedShort()
        val pf = ByteArray(16)
        input.readFully(pf)
        val nameLen = input.readInt()
        if (nameLen < 0 || nameLen > 4096) throw IOException("invalid RFB server name length")
        if (nameLen > 0) {
            val nameBytes = ByteArray(nameLen)
            input.readFully(nameBytes)
        }
        if (w <= 0 || h <= 0 || w > 16384 || h > 16384) {
            throw IOException("invalid RFB screen size ${w}x${h}")
        }
        remoteWidth = w
        remoteHeight = h
        synchronized(fbLock) {
            fb = ZrleFramebuffer(w, h)
        }

        // SetPixelFormat: 32 bpp little-endian, RGB888 (shifts 16/8/0 -> BGRx in memory).
        writeRaw(
            byteArrayOf(
                0, 0, 0, 0,
                32, 24, 0, 1,
                0, 255.toByte(), 0, 255.toByte(), 0, 255.toByte(),
                16, 8, 0, 0, 0, 0,
            ),
        )

        // SetEncodings: ZRLE, CopyRect, Raw, DesktopSize, Cursor
        val encodings = intArrayOf(ENC_ZRLE, ENC_COPY_RECT, ENC_RAW, ENC_DESKTOP, ENC_CURSOR)
        val encMsg = ByteBuffer.allocate(4 + encodings.size * 4).order(ByteOrder.BIG_ENDIAN)
        encMsg.put(2.toByte())
        encMsg.put(0.toByte())
        encMsg.putShort(encodings.size.toShort())
        encodings.forEach { encMsg.putInt(it) }
        writeRaw(encMsg.array())

        requestUpdate(incremental = false)
    }

    private fun authApple(account: String, passwordChars: CharArray) {
        val gen = input.readUnsignedShort()
        val keyLen = input.readUnsignedShort()
        if (keyLen <= 0 || keyLen > 512) {
            throw IOException("unexpected DH key length $keyLen")
        }
        val primeBytes = ByteArray(keyLen)
        val serverPubBytes = ByteArray(keyLen)
        input.readFully(primeBytes)
        input.readFully(serverPubBytes)

        val p = BigInteger(1, primeBytes)
        val g = BigInteger.valueOf(gen.toLong())
        val serverPub = BigInteger(1, serverPubBytes)
        val random = SecureRandom()
        val privBytes = ByteArray(keyLen)
        random.nextBytes(privBytes)
        val x = BigInteger(1, privBytes)
        val pub = g.modPow(x, p)
        val shared = serverPub.modPow(x, p)

        val sharedPadded = toFixedBytes(shared, keyLen)
        val aesKey = MessageDigest.getInstance("MD5").digest(sharedPadded)
        sharedPadded.fill(0)
        privBytes.fill(0)

        val cred = ByteArray(128)
        random.nextBytes(cred)
        val userField = zeroTerminated(account.toByteArray(Charsets.UTF_8))
        val passBytes = String(passwordChars).toByteArray(Charsets.UTF_8)
        val passField = zeroTerminated(passBytes)
        passBytes.fill(0)
        passwordChars.fill('\u0000')
        System.arraycopy(userField, 0, cred, 0, userField.size)
        System.arraycopy(passField, 0, cred, 64, passField.size)
        passField.fill(0)

        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"))
        val encrypted = cipher.doFinal(cred)
        cred.fill(0)
        aesKey.fill(0)

        val pubPadded = toFixedBytes(pub, keyLen)
        val out = ByteArray(encrypted.size + pubPadded.size)
        System.arraycopy(encrypted, 0, out, 0, encrypted.size)
        System.arraycopy(pubPadded, 0, out, encrypted.size, pubPadded.size)
        writeRaw(out)
    }

    private fun readLoop() {
        while (!closed.get()) {
            val msgType = input.readUnsignedByte()
            when (msgType) {
                0 -> { // FramebufferUpdate
                    input.readUnsignedByte() // padding
                    val rectCount = input.readUnsignedShort()
                    for (i in 0 until rectCount) {
                        val x = input.readUnsignedShort()
                        val y = input.readUnsignedShort()
                        val w = input.readUnsignedShort()
                        val h = input.readUnsignedShort()
                        val enc = input.readInt()
                        when (enc) {
                            ENC_RAW -> {
                                val size = w * h * 4
                                val data = readBounded(size)
                                synchronized(fbLock) { fb?.raw(x, y, w, h, data) }
                            }
                            ENC_COPY_RECT -> {
                                val data = readBounded(4)
                                val sx = ((data[0].toInt() and 0xff) shl 8) or (data[1].toInt() and 0xff)
                                val sy = ((data[2].toInt() and 0xff) shl 8) or (data[3].toInt() and 0xff)
                                synchronized(fbLock) { fb?.copyRect(x, y, w, h, sx, sy) }
                            }
                            ENC_ZRLE -> {
                                val len = input.readInt()
                                val data = readBounded(len)
                                synchronized(fbLock) { fb?.zrle(x, y, w, h, data) }
                            }
                            ENC_DESKTOP -> {
                                if (w > 0 && h > 0 && w <= 16384 && h <= 16384) {
                                    remoteWidth = w
                                    remoteHeight = h
                                    synchronized(fbLock) { fb = ZrleFramebuffer(w, h) }
                                }
                            }
                            ENC_CURSOR -> {
                                val size = w * h * 4 + ((w + 7) / 8) * h
                                readBounded(size)
                            }
                            else -> throw IOException("unhandled RFB encoding $enc")
                        }
                    }
                    maybeEmitPicture()
                    requestUpdate(incremental = true)
                }
                2 -> Unit // Bell
                3 -> { // ServerCutText
                    val hdr = ByteArray(7)
                    input.readFully(hdr)
                    val len = ByteBuffer.wrap(hdr, 3, 4).order(ByteOrder.BIG_ENDIAN).int
                    if (len > 0) readBounded(len)
                }
                else -> throw IOException("unhandled RFB server message $msgType")
            }
        }
    }

    private fun maybeEmitPicture() {
        val now = SystemClock.elapsedRealtime()
        if (emittedAny && now - lastEmitAt < 200L) return
        val result = synchronized(fbLock) {
            val f = fb ?: return
            val fp = f.fingerprint()
            if (emittedAny && fp == lastFingerprint) return
            lastFingerprint = fp
            lastEmitAt = now
            emittedAny = true
            Triple(f.toScaledBitmap(MAX_PICTURE_EDGE), f.lit() > 0.02, f.width to f.height)
        }
        listener.onPicture(result.first, result.third.first, result.third.second, result.second)
    }

    private fun readBounded(size: Int): ByteArray {
        if (size < 0 || size > MAX_RECT_BYTES) throw IOException("unreasonable RFB payload size $size")
        val data = ByteArray(size)
        if (size > 0) input.readFully(data)
        return data
    }

    private fun readReason(): String {
        val len = runCatching { input.readInt() }.getOrDefault(0)
        if (len <= 0 || len > 1024) return ""
        val buf = ByteArray(len)
        runCatching { input.readFully(buf) }
        return String(buf, Charsets.UTF_8)
    }

    private fun requestUpdate(incremental: Boolean) {
        val buf = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
        buf.put(3.toByte())
        buf.put(if (incremental) 1.toByte() else 0.toByte())
        buf.putShort(0)
        buf.putShort(0)
        buf.putShort(remoteWidth.toShort())
        buf.putShort(remoteHeight.toShort())
        writeRaw(buf.array())
    }

    fun sendPointer(buttons: Int, x: Int, y: Int) {
        if (closed.get()) return
        val buf = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
        buf.put(5.toByte())
        buf.put((buttons and 0xff).toByte())
        buf.putShort(x.coerceIn(0, (remoteWidth - 1).coerceAtLeast(0)).toShort())
        buf.putShort(y.coerceIn(0, (remoteHeight - 1).coerceAtLeast(0)).toShort())
        runCatching { writeRaw(buf.array()) }
    }

    fun sendKey(keySym: Int, down: Boolean) {
        if (closed.get()) return
        val buf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        buf.put(4.toByte())
        buf.put(if (down) 1.toByte() else 0.toByte())
        buf.putShort(0)
        buf.putInt(keySym)
        runCatching { writeRaw(buf.array()) }
    }

    fun tapKey(keySym: Int) {
        sendKey(keySym, true)
        sendKey(keySym, false)
    }

    fun typeAscii(text: String): Boolean {
        if (!isTypableAscii(text)) return false
        for (ch in text) {
            val shift = needsShift(ch)
            if (shift) sendKey(KEY_SHIFT_L, true)
            tapKey(ch.code)
            if (shift) sendKey(KEY_SHIFT_L, false)
        }
        return true
    }

    private fun writeRaw(bytes: ByteArray) {
        synchronized(writeLock) {
            if (closed.get()) return
            output.write(bytes)
            output.flush()
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(fbLock) {
            fb?.close()
            fb = null
        }
    }

    private class AuthFailedException(message: String) : IOException(message)

    /** Decodes RFB ZRLE / Raw / CopyRect into an ARGB_8888 IntArray framebuffer. */
    internal class ZrleFramebuffer(val width: Int, val height: Int) {
        val pixels = IntArray(width * height)
        private val inflater = Inflater()

        fun zrle(x: Int, y: Int, w: Int, h: Int, compressed: ByteArray) {
            val inflated = inflateChunk(compressed)
            var pos = 0
            fun one(): Int {
                if (pos >= inflated.size) throw IOException("ZRLE stream truncated")
                return inflated[pos++].toInt() and 0xff
            }
            fun cpixel(): Int {
                if (pos + 3 > inflated.size) throw IOException("ZRLE cpixel truncated")
                val b = inflated[pos++].toInt() and 0xff
                val g = inflated[pos++].toInt() and 0xff
                val r = inflated[pos++].toInt() and 0xff
                return (0xff shl 24) or (r shl 16) or (g shl 8) or b
            }
            fun runLen(): Int {
                var n = 1
                while (true) {
                    val c = one()
                    n += c
                    if (c != 255) return n
                }
            }
            fun put(px: Int, py: Int, argb: Int) {
                if (px in 0 until width && py in 0 until height) {
                    pixels[py * width + px] = argb
                }
            }

            var ty = 0
            while (ty < h) {
                val th = min(64, h - ty)
                var tx = 0
                while (tx < w) {
                    val tw = min(64, w - tx)
                    val sub = one()
                    when {
                        sub == 0 -> {
                            for (i in 0 until tw * th) {
                                put(x + tx + (i % tw), y + ty + (i / tw), cpixel())
                            }
                        }
                        sub == 1 -> {
                            val c = cpixel()
                            for (i in 0 until tw * th) {
                                put(x + tx + (i % tw), y + ty + (i / tw), c)
                            }
                        }
                        sub in 2..16 -> {
                            val pal = IntArray(sub) { cpixel() }
                            val bits = when {
                                sub == 2 -> 1
                                sub <= 4 -> 2
                                else -> 4
                            }
                            val mask = (1 shl bits) - 1
                            val rowBytes = (tw * bits + 7) / 8
                            for (row in 0 until th) {
                                if (pos + rowBytes > inflated.size) throw IOException("ZRLE packed palette truncated")
                                val rowStart = pos
                                pos += rowBytes
                                for (col in 0 until tw) {
                                    val shift = 8 - bits * ((col % (8 / bits)) + 1)
                                    val idx = ((inflated[rowStart + (col * bits) / 8].toInt() and 0xff) ushr shift) and mask
                                    if (idx >= pal.size) throw IOException("palette index $idx out of range")
                                    put(x + tx + col, y + ty + row, pal[idx])
                                }
                            }
                        }
                        sub == 128 -> {
                            var i = 0
                            while (i < tw * th) {
                                val c = cpixel()
                                var n = runLen()
                                while (n > 0 && i < tw * th) {
                                    put(x + tx + (i % tw), y + ty + (i / tw), c)
                                    i++
                                    n--
                                }
                            }
                        }
                        sub >= 130 -> {
                            val pal = IntArray(sub - 128) { cpixel() }
                            var i = 0
                            while (i < tw * th) {
                                val idx = one()
                                var n = if ((idx and 0x80) != 0) runLen() else 1
                                val c = idx and 0x7f
                                if (c >= pal.size) throw IOException("palette RLE index $c out of range")
                                val argb = pal[c]
                                while (n > 0 && i < tw * th) {
                                    put(x + tx + (i % tw), y + ty + (i / tw), argb)
                                    i++
                                    n--
                                }
                            }
                        }
                        else -> throw IOException("invalid ZRLE subencoding $sub")
                    }
                    tx += 64
                }
                ty += 64
            }
        }

        private fun inflateChunk(compressed: ByteArray): ByteArray {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream(maxOf(4096, compressed.size * 2))
            val tmp = ByteArray(16384)
            while (!inflater.needsInput() && !inflater.finished()) {
                val n = inflater.inflate(tmp)
                if (n > 0) out.write(tmp, 0, n)
                else break
            }
            return out.toByteArray()
        }

        fun raw(x: Int, y: Int, w: Int, h: Int, data: ByteArray) {
            for (row in 0 until h) {
                val py = y + row
                if (py !in 0 until height) continue
                for (col in 0 until w) {
                    val px = x + col
                    if (px !in 0 until width) continue
                    val o = (row * w + col) * 4
                    val b = data[o].toInt() and 0xff
                    val g = data[o + 1].toInt() and 0xff
                    val r = data[o + 2].toInt() and 0xff
                    pixels[py * width + px] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        fun copyRect(x: Int, y: Int, w: Int, h: Int, sx: Int, sy: Int) {
            val step = if (sy < y) -1 else 1
            var row = if (sy < y) h - 1 else 0
            for (i in 0 until h) {
                val srcY = sy + row
                val dstY = y + row
                if (srcY in 0 until height && dstY in 0 until height && sx >= 0 && x >= 0) {
                    val copyW = min(w, min(width - sx, width - x))
                    if (copyW > 0) {
                        System.arraycopy(pixels, srcY * width + sx, pixels, dstY * width + x, copyW)
                    }
                }
                row += step
            }
        }

        fun lit(): Double {
            var total = 0
            var on = 0
            var y = 0
            while (y < height) {
                var x = 0
                while (x < width) {
                    val p = pixels[y * width + x]
                    val r = (p ushr 16) and 0xff
                    val g = (p ushr 8) and 0xff
                    val b = p and 0xff
                    total++
                    if (r > 12 || g > 12 || b > 12) on++
                    x += 8
                }
                y += 8
            }
            return if (total > 0) on.toDouble() / total.toDouble() else 0.0
        }

        fun fingerprint(): Long {
            var h = 2166136261L
            var y = 0
            while (y < height) {
                var x = 0
                while (x < width) {
                    val p = pixels[y * width + x]
                    h = ((h xor ((p ushr 16) and 0xff).toLong()) * 16777619L) and 0xffffffffL
                    h = ((h xor ((p ushr 8) and 0xff).toLong()) * 16777619L) and 0xffffffffL
                    h = ((h xor (p and 0xff).toLong()) * 16777619L) and 0xffffffffL
                    x += 7
                }
                y += 7
            }
            return h
        }

        fun toScaledBitmap(maxEdge: Int): Bitmap {
            val longSide = maxOf(width, height)
            if (longSide <= maxEdge) {
                return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            }
            val factor = (longSide + maxEdge - 1) / maxEdge
            val ow = (width + factor - 1) / factor
            val oh = (height + factor - 1) / factor
            val scaled = IntArray(ow * oh)
            for (dy in 0 until oh) {
                val sy = min(height - 1, dy * factor)
                for (dx in 0 until ow) {
                    val sx = min(width - 1, dx * factor)
                    scaled[dy * ow + dx] = pixels[sy * width + sx]
                }
            }
            return Bitmap.createBitmap(scaled, ow, oh, Bitmap.Config.ARGB_8888)
        }

        fun close() {
            inflater.end()
        }
    }

    companion object {
        private const val ENC_RAW = 0
        private const val ENC_COPY_RECT = 1
        private const val ENC_ZRLE = 16
        private const val ENC_CURSOR = -239
        private const val ENC_DESKTOP = -223
        private const val SEC_APPLE = 30
        private const val MAX_RECT_BYTES = 64 shl 20
        private const val MAX_PICTURE_EDGE = 1920

        const val KEY_BACKSPACE = 0xff08
        const val KEY_TAB = 0xff09
        const val KEY_RETURN = 0xff0d
        const val KEY_ESCAPE = 0xff1b
        const val KEY_DELETE = 0xffff
        const val KEY_LEFT = 0xff51
        const val KEY_UP = 0xff52
        const val KEY_RIGHT = 0xff53
        const val KEY_DOWN = 0xff54
        const val KEY_SHIFT_L = 0xffe1
        const val KEY_CONTROL_L = 0xffe3

        internal fun isTypableAscii(s: String): Boolean =
            s.isNotEmpty() && s.all { it.code in 0x20..0x7e }

        internal fun needsShift(ch: Char): Boolean =
            ch in 'A'..'Z' || ch in "~!@#$%^&*()_+{}|:\"<>?"

        internal fun zeroTerminated(bytes: ByteArray): ByteArray {
            val len = min(bytes.size, 63)
            val out = ByteArray(len + 1)
            System.arraycopy(bytes, 0, out, 0, len)
            out[len] = 0
            return out
        }

        internal fun toFixedBytes(value: BigInteger, size: Int): ByteArray {
            val raw = value.toByteArray()
            val out = ByteArray(size)
            val srcStart = if (raw.size > size) raw.size - size else 0
            val copyLen = min(raw.size, size)
            System.arraycopy(raw, srcStart, out, size - copyLen, copyLen)
            return out
        }

        fun macKeyCodeToX11(macCode: Int): Int? = when (macCode) {
            MacKeyMap.KEY_RETURN -> KEY_RETURN
            MacKeyMap.KEY_TAB -> KEY_TAB
            MacKeyMap.KEY_SPACE -> 0x20
            MacKeyMap.KEY_BACKSPACE -> KEY_BACKSPACE
            MacKeyMap.KEY_ESCAPE -> KEY_ESCAPE
            MacKeyMap.KEY_FORWARD_DELETE -> KEY_DELETE
            MacKeyMap.KEY_LEFT -> KEY_LEFT
            MacKeyMap.KEY_RIGHT -> KEY_RIGHT
            MacKeyMap.KEY_UP -> KEY_UP
            MacKeyMap.KEY_DOWN -> KEY_DOWN
            MacKeyMap.KEY_SHIFT_LEFT, MacKeyMap.KEY_SHIFT_RIGHT -> KEY_SHIFT_L
            else -> null
        }
    }
}
