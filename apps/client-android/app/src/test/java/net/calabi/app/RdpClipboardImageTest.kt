package net.calabi.app

import net.calabi.app.rdp.RdpClipboardImage
import net.calabi.app.rdp.RdpClipboardText
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RdpClipboardImageTest {
    @Test fun compressedFileSizeIsNotTheBitmapTransferSize() {
        assertEquals(7_776_040, 40 + RdpClipboardImage.stride(1080, 2400) * 2400)
    }

    @Test fun boundedOriginalReadKeepsBytesAndRejectsOverflow() {
        val bytes = ByteArray(32) { it.toByte() }
        assertArrayEquals(bytes, RdpClipboardImage.readBounded(bytes.inputStream(), 32))
        assertNull(RdpClipboardImage.readBounded(bytes.inputStream(), 31))
    }

    @Test fun imagePayloadClearsBothFormats() {
        val payload = RdpClipboardImage.Payload(byteArrayOf(1, 2), byteArrayOf(3, 4))
        payload.clear()
        assertArrayEquals(byteArrayOf(0, 0), payload.dib)
        assertArrayEquals(byteArrayOf(0, 0), payload.png)
    }

    @Test fun opaqueFastPathAndAlphaFlattenKeepPixelColors() {
        val dib = RdpClipboardImage.encode(2, 1) { _, row ->
            row[0] = 0xff123456.toInt(); row[1] = 0x80ff0000.toInt()
        }
        assertArrayEquals(byteArrayOf(0x56, 0x34, 0x12, 127, 127, -1, 0, 0), dib.copyOfRange(40, 48))
    }
    @Test fun dibKeepsColorsRowOrderAndPadding() {
        val image = RdpClipboardImage.encode(1, 2) { y, row ->
            row[0] = if (y == 0) 0xffff0000.toInt() else 0xff0000ff.toInt()
        }
        val header = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(40, header.int)
        assertEquals(1, header.int)
        assertEquals(2, header.int)
        assertEquals(1, header.short.toInt())
        assertEquals(24, header.short.toInt())
        assertEquals(0, header.int)
        assertEquals(8, header.int)
        assertArrayEquals(byteArrayOf(-1, 0, 0, 0, 0, 0, -1, 0), image.copyOfRange(40, 48))
    }

    @Test fun transparentPixelsAreFlattenedOnWhite() {
        val image = RdpClipboardImage.encode(2, 1) { _, row ->
            row[0] = 0x00000000; row[1] = 0x80000000.toInt()
        }
        assertArrayEquals(byteArrayOf(-1, -1, -1, 127, 127, 127, 0, 0), image.copyOfRange(40, 48))
    }

    @Test fun rejectsOversizedImagesBeforeReadingPixels() {
        for ((width, height) in listOf(0 to 1, 1 to -1, 8193 to 1, 8192 to 8192, Int.MAX_VALUE to 1)) {
            assertThrows(IllegalArgumentException::class.java) {
                RdpClipboardImage.encode(width, height) { _, _ -> fail("Must not read pixels") }
            }
        }
        assertEquals(24576, RdpClipboardImage.stride(8192, 1))
    }

    @Test fun textStillNormalizesNewlinesAndPreservesEmoji() {
        assertEquals("中文\r\n😀\r\ntext", RdpClipboardText.windows("中文\n😀\rtext"))
        assertThrows(IllegalArgumentException::class.java) { RdpClipboardText.windows("\u0000") }
    }
}
