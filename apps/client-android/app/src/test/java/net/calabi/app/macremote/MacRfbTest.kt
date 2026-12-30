package net.calabi.app.macremote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.util.zip.Deflater

class MacRfbTest {
    private fun zlibCompress(raw: ByteArray): ByteArray {
        val def = Deflater()
        def.setInput(raw)
        def.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!def.finished()) {
            val n = def.deflate(buf)
            if (n > 0) out.write(buf, 0, n)
        }
        def.end()
        return out.toByteArray()
    }

    @Test
    fun appleAuthHelpersPadAndZeroTerminate() {
        val z = MacRfbClient.zeroTerminated("alice".toByteArray(Charsets.UTF_8))
        assertEquals(6, z.size)
        assertEquals(0, z.last().toInt())

        val longBytes = ByteArray(80) { 'a'.code.toByte() }
        val truncated = MacRfbClient.zeroTerminated(longBytes)
        assertEquals(64, truncated.size)
        assertEquals(0, truncated[63].toInt())

        val padded = MacRfbClient.toFixedBytes(BigInteger("1234", 16), 4)
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x12, 0x34), padded)

        assertTrue(MacRfbClient.isTypableAscii("Abc123!@#"))
        assertFalse(MacRfbClient.isTypableAscii(""))
        assertFalse(MacRfbClient.isTypableAscii("密码"))
    }

    @Test
    fun zrleSolidAndRawAndCopyRectAndLit() {
        val fb = MacRfbClient.ZrleFramebuffer(16, 16)
        assertEquals(0.0, fb.lit(), 0.0001)

        // Subencoding 1: Solid tile (BGR = 0x10, 0x20, 0x30 -> ARGB = 0xFF302010)
        val solidTile = byteArrayOf(1, 0x10, 0x20, 0x30)
        fb.zrle(0, 0, 16, 16, zlibCompress(solidTile))
        val expected = (0xff shl 24) or (0x30 shl 16) or (0x20 shl 8) or 0x10
        assertEquals(expected, fb.pixels[0])
        assertEquals(expected, fb.pixels[15 * 16 + 15])
        assertTrue(fb.lit() > 0.99)

        // Raw 2x1 rect at (2, 2): pixel 0 = BGR(1,2,3), pixel 1 = BGR(4,5,6)
        fb.raw(2, 2, 2, 1, byteArrayOf(1, 2, 3, 0, 4, 5, 6, 0))
        assertEquals((0xff shl 24) or (3 shl 16) or (2 shl 8) or 1, fb.pixels[2 * 16 + 2])
        assertEquals((0xff shl 24) or (6 shl 16) or (5 shl 8) or 4, fb.pixels[2 * 16 + 3])

        // CopyRect from (2,2) to (4,4)
        fb.copyRect(4, 4, 2, 1, 2, 2)
        assertEquals(fb.pixels[2 * 16 + 2], fb.pixels[4 * 16 + 4])
        assertEquals(fb.pixels[2 * 16 + 3], fb.pixels[4 * 16 + 5])
        fb.close()
    }

    @Test
    fun zrlePackedPaletteAndPlainRleAndPaletteRle() {
        val fb = MacRfbClient.ZrleFramebuffer(4, 1)

        // Subencoding 2 (2-color packed palette, 1-bit): pal[0]=RGB(10,20,30), pal[1]=RGB(40,50,60), bits=1010_0000
        val packed = byteArrayOf(
            2,
            30, 20, 10,
            60, 50, 40,
            0xA0.toByte(),
        )
        fb.zrle(0, 0, 4, 1, zlibCompress(packed))
        val c0 = (0xff shl 24) or (10 shl 16) or (20 shl 8) or 30
        val c1 = (0xff shl 24) or (40 shl 16) or (50 shl 8) or 60
        assertArrayEquals(intArrayOf(c1, c0, c1, c0), fb.pixels)
        fb.close()

        // Subencoding 128 (Plain RLE): 2 pixels of c0, 2 pixels of c1
        val fb2 = MacRfbClient.ZrleFramebuffer(4, 1)
        val plainRle = byteArrayOf(
            128.toByte(),
            30, 20, 10, 1,
            60, 50, 40, 1,
        )
        fb2.zrle(0, 0, 4, 1, zlibCompress(plainRle))
        assertArrayEquals(intArrayOf(c0, c0, c1, c1), fb2.pixels)
        fb2.close()

        // Subencoding 130 (2-color Palette RLE): single pal[1], run of 3 pal[0]
        val fb3 = MacRfbClient.ZrleFramebuffer(4, 1)
        val palRle = byteArrayOf(
            130.toByte(),
            30, 20, 10,
            60, 50, 40,
            1,
            0x80.toByte(), 2,
        )
        fb3.zrle(0, 0, 4, 1, zlibCompress(palRle))
        assertArrayEquals(intArrayOf(c1, c0, c0, c0), fb3.pixels)
        fb3.close()
    }
}
