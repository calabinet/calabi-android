package net.calabi.app.macremote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MacProtocolTest {
    @Test
    fun encodeAndReadFrameRoundTrip() {
        val payload = """{"version":1,"name":"phone"}""".toByteArray(Charsets.UTF_8)
        val wire = MacProtocol.encodeFrame(MacProtocol.TYPE_HELLO, payload)
        val decoded = MacProtocol.readFrame(DataInputStream(ByteArrayInputStream(wire)))
        assertEquals(MacProtocol.TYPE_HELLO, decoded.type)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun parseVideoExtractsHeaderAndAnnexB() {
        val annexB = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x4d, 0x00, 0x28,
            0, 0, 0, 1, 0x68, 0xee.toByte(), 0x3c, 0x80.toByte(),
            0, 0, 0, 1, 0x65, 0x88.toByte(),
        )
        val buf = ByteBuffer.allocate(17 + annexB.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(42)
        buf.putInt(7)
        buf.putLong(123_456L)
        buf.put(1.toByte())
        buf.put(annexB)
        val pkt = MacProtocol.parseVideo(buf.array())
        assertNotNull(pkt)
        assertEquals(42L, pkt!!.displayId)
        assertEquals(7L, pkt.seq)
        assertEquals(123_456L, pkt.ptsUs)
        assertTrue(pkt.isKey)
        assertArrayEquals(annexB, pkt.annexB)

        val spsPps = MacVideoDecoder.extractSpsPps(pkt.annexB)
        assertNotNull(spsPps)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x67, 0x4d, 0x00, 0x28), spsPps!!.first)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x68, 0xee.toByte(), 0x3c, 0x80.toByte()), spsPps.second)
    }

    @Test
    fun inputPayloadsMatchWireLayout() {
        val move = MacProtocol.movePayload(10L, 0.5f, 1.0f)
        assertEquals(9, move.size)
        assertEquals(1, move[0].toInt())
        val mv = ByteBuffer.wrap(move, 1, 8).order(ByteOrder.BIG_ENDIAN)
        assertEquals(10, mv.int)
        assertEquals(32768, mv.short.toInt() and 0xffff)
        assertEquals(65535, mv.short.toInt() and 0xffff)

        val btn = MacProtocol.buttonPayload(10L, 0f, 0f, button = 1, down = true, clicks = 2)
        assertEquals(12, btn.size)
        assertEquals(2, btn[0].toInt())
        assertEquals(1, btn[9].toInt())
        assertEquals(1, btn[10].toInt())
        assertEquals(2, btn[11].toInt())

        val key = MacProtocol.keyPayload(MacKeyMap.KEY_RETURN, down = true, flags = MacKeyMap.FLAG_COMMAND)
        assertEquals(12, key.size)
        assertEquals(4, key[0].toInt())
        val kv = ByteBuffer.wrap(key, 1, 11).order(ByteOrder.BIG_ENDIAN)
        assertEquals(MacKeyMap.KEY_RETURN, kv.short.toInt() and 0xffff)
        assertEquals(1, kv.get().toInt())
        assertEquals(MacKeyMap.FLAG_COMMAND, kv.long)
    }

    @Test
    fun textPayloadsSplitLargeChineseInputWithinLimit() {
        val text = "你好世界".repeat(500) // 6000 UTF-8 bytes
        val chunks = MacProtocol.textPayloads(text)
        assertTrue(chunks.size >= 2)
        chunks.forEach { chunk ->
            assertEquals(5, chunk[0].toInt())
            assertTrue(chunk.size <= MacProtocol.MAX_INPUT_TEXT_BYTES + 1)
        }
        val joined = chunks.joinToString("") { String(it, 1, it.size - 1, Charsets.UTF_8) }
        assertEquals(text, joined)
    }

    @Test
    fun parseAudioAndHex() {
        val raw = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putLong(123456789L)
            .put(byteArrayOf(0x21, 0x00, 0x49, 0x90.toByte()))
            .array()
        val pkt = MacProtocol.parseAudio(raw)
        assertNotNull(pkt)
        assertEquals(123456789L, pkt!!.ptsUs)
        assertArrayEquals(byteArrayOf(0x21, 0x00, 0x49, 0x90.toByte()), pkt.aac)
        assertEquals(null, MacProtocol.parseAudio(ByteArray(8)))

        val csd = MacProtocol.hexToBytes("1190")
        assertNotNull(csd)
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), csd)
        assertEquals(null, MacProtocol.hexToBytes("119"))
        assertEquals(null, MacProtocol.hexToBytes("zz"))
        assertEquals(null, MacProtocol.hexToBytes(""))
    }

    @Test
    fun clipboardLineBreakNormalization() {
        assertEquals("a\nb\nc\n", MacProtocol.toMacText("a\r\nb\rc\r\n"))
        assertEquals("hello", MacProtocol.toMacText("hello"))
        assertFalse(MacProtocol.toMacText("line1\r\nline2").contains('\r'))
    }

    @Test
    fun fileTransferBinaryFrames() {
        val dataBytes = MacProtocol.fileDataFrame(42L, 0, byteArrayOf(1, 2, 3), 3)
        val dataFrame = MacProtocol.readFrame(DataInputStream(ByteArrayInputStream(dataBytes)))
        assertEquals(MacProtocol.TYPE_FILE_DATA, dataFrame.type)
        assertEquals(8, dataFrame.payload.size)
        assertEquals(42, ByteBuffer.wrap(dataFrame.payload, 0, 4).order(ByteOrder.BIG_ENDIAN).int)
        assertEquals(0, dataFrame.payload[4].toInt())
        assertArrayEquals(byteArrayOf(1, 2, 3), dataFrame.payload.copyOfRange(5, 8))

        val errDataBytes = MacProtocol.fileDataFrame(0x01020304L, 1, byteArrayOf(9, 9), 2)
        val errDataFrame = MacProtocol.readFrame(DataInputStream(ByteArrayInputStream(errDataBytes)))
        assertEquals(MacProtocol.TYPE_FILE_DATA, errDataFrame.type)
        assertEquals(5, errDataFrame.payload.size)
        assertEquals(0x01020304, ByteBuffer.wrap(errDataFrame.payload, 0, 4).order(ByteOrder.BIG_ENDIAN).int)
        assertEquals(1, errDataFrame.payload[4].toInt())

        val oversized = ByteArray(MacProtocol.FILE_CHUNK + 100) { 7 }
        val clamped = MacProtocol.readFrame(DataInputStream(ByteArrayInputStream(MacProtocol.fileDataFrame(1L, 0, oversized, oversized.size))))
        assertEquals(5 + MacProtocol.FILE_CHUNK, clamped.payload.size)
    }

    @Test
    fun parseVideoV2AndRealVideoToolboxHevcCsd0() {
        // Locate shared golden testdata directory relative to apps/client-android/app or repo root.
        val candidates = listOf(
            File("../../client/internal/remote/video/testdata"),
            File("../client/internal/remote/video/testdata"),
            File("apps/client/internal/remote/video/testdata"),
        )
        val testdata = candidates.firstOrNull { it.isDirectory }
        assertNotNull("shared video testdata directory must exist", testdata)

        val rawVtHevc = File(testdata!!, "video_v2_hevc_videotoolbox_key.bin").readBytes()
        val pkt = MacProtocol.parseVideoV2(rawVtHevc)
        assertNotNull("real VideoToolbox HEVC V2 frame must parse", pkt)
        assertEquals(1L, pkt!!.displayId)
        assertEquals(1L, pkt.seq)
        assertEquals(16_667L, pkt.ptsUs)
        assertTrue(pkt.isKey)
        assertEquals(MacProtocol.CODEC_ID_HEVC, pkt.codecId)
        assertEquals(7L, pkt.generation)

        val csd0 = MacVideoDecoder.extractHevcCsd0(pkt.annexB)
        assertNotNull("extractHevcCsd0 must find VPS+SPS+PPS in real VideoToolbox HEVC keyframe", csd0)
        assertTrue("csd-0 must start with 4-byte Annex B start code", csd0!!.size > 20)
        assertEquals(0, csd0[0].toInt())
        assertEquals(0, csd0[1].toInt())
        assertEquals(0, csd0[2].toInt())
        assertEquals(1, csd0[3].toInt())
        assertEquals(32, (csd0[4].toInt() ushr 1) and 0x3f) // VPS first

        // Negative V2 header checks: short, non-zero upper flags, reserved != 0, generation == 0, invalid codecId.
        assertNull(MacProtocol.parseVideoV2(rawVtHevc.copyOf(23)))
        assertNull(MacProtocol.parseVideoV2(rawVtHevc.copyOf().also { it[16] = 0x03 }))
        assertNull(MacProtocol.parseVideoV2(rawVtHevc.copyOf().also { it[17] = 0x00 }))
        assertNull(MacProtocol.parseVideoV2(rawVtHevc.copyOf().also { it[18] = 0x01 }))
        assertNull(MacProtocol.parseVideoV2(rawVtHevc.copyOf().also { it[20] = 0; it[21] = 0; it[22] = 0; it[23] = 0 }))

        // Validate all shared binary V2 golden fixtures (H.264, HEVC, AV1) + codec helpers.
        val h264V2 = MacProtocol.parseVideoV2(File(testdata, "video_v2_h264_gen1_key.bin").readBytes())
        assertNotNull(h264V2)
        assertEquals(MacProtocol.CODEC_ID_H264, h264V2!!.codecId)
        assertEquals(1L, h264V2.generation)
        assertNotNull(MacVideoDecoder.extractSpsPps(h264V2.annexB))

        val hevcV2 = MacProtocol.parseVideoV2(File(testdata, "video_v2_hevc_gen2_key.bin").readBytes())
        assertNotNull(hevcV2)
        assertEquals(MacProtocol.CODEC_ID_HEVC, hevcV2!!.codecId)
        assertEquals(2L, hevcV2.generation)
        assertNotNull(MacVideoDecoder.extractHevcCsd0(hevcV2.annexB))

        val av1V2 = MacProtocol.parseVideoV2(File(testdata, "video_v2_av1_gen3_key.bin").readBytes())
        assertNotNull(av1V2)
        assertEquals(MacProtocol.CODEC_ID_AV1, av1V2!!.codecId)
        assertEquals(3L, av1V2.generation)

        assertEquals(MacProtocol.CODEC_ID_H264, MacProtocol.codecIdForName("h264"))
        assertEquals(MacProtocol.CODEC_ID_HEVC, MacProtocol.codecIdForName("hevc"))
        assertEquals(MacProtocol.CODEC_ID_AV1, MacProtocol.codecIdForName("av1"))
        assertEquals("auto", MacSession.sanitizeVideoPreference("vp9"))
        assertEquals("hevc", MacSession.sanitizeVideoPreference("hevc"))
        assertEquals("av1", MacSession.sanitizeVideoPreference("av1"))
        assertEquals("HEVC", MacSession.formatCodecLabel("hevc"))
        assertEquals("AV1", MacSession.formatCodecLabel("av1"))
        assertEquals("H.264", MacSession.formatCodecLabel("h264"))
    }
}
