package net.calabi.app.macremote

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Wire protocol for Mac remote control over TCP 17403 (apps/client/internal/macremote/session/frames.go). */
internal object MacProtocol {
    const val PROTOCOL_VERSION = 1
    const val VIDEO_PROTOCOL_V1 = 1
    const val VIDEO_PROTOCOL_V2 = 2
    const val V1_HEADER_SIZE = 17
    const val V2_HEADER_SIZE = 24
    const val MAX_FRAME_PAYLOAD = 16 shl 20
    const val MAX_INPUT_TEXT_BYTES = 4000 // session controllerLimit(TypeInput) is 4096
    const val CLIPBOARD_LIMIT = 1 shl 20 // session ClipboardLimit (1 MiB)
    const val FILE_CHUNK = 64 shl 10 // session FileChunk (64 KiB)
    const val FILE_MAX_BYTES = 100L shl 20 // Mac FileLimits.total (100 MiB)

    // Binary codec_id values in TypeVideoV2 (117) header offset 17.
    const val CODEC_ID_UNKNOWN = 0
    const val CODEC_ID_H264 = 1
    const val CODEC_ID_HEVC = 2
    const val CODEC_ID_AV1 = 3

    // Controller -> Mac
    const val TYPE_CONFIG = 1
    const val TYPE_SELECT_DISPLAY = 2
    const val TYPE_KEYFRAME = 3
    const val TYPE_INPUT = 5
    const val TYPE_UNLOCK = 6
    const val TYPE_PING = 7
    const val TYPE_BYE = 8
    const val TYPE_VERIFY = 9
    const val TYPE_DISPLAY_MODE = 10
    const val TYPE_VIRTUAL_DISPLAY = 11
    const val TYPE_CLIPBOARD = 12
    const val TYPE_FILE_OFFER = 14
    const val TYPE_FILE_DATA = 15
    const val TYPE_FILE_CANCEL = 16
    const val TYPE_MAC_FILE_READ = 17
    const val TYPE_VIDEO_CAPABILITIES = 20
    const val TYPE_VIDEO_READY = 21
    const val TYPE_VIDEO_FALLBACK = 22
    const val TYPE_VIDEO_FEEDBACK = 23
    const val TYPE_CLIPBOARD_IMAGE = 25
    /** Windows: which desktop is up (winlogon, default) and whether the person can use it yet. */
    const val TYPE_USER_STATE = 119
    /** Windows: whether a tap landed in a text field. Asked for with hello "focus". */
    const val TYPE_FOCUS = 120
    const val TYPE_SYSTEM_ACTION = 19 // Windows: {"action":"sas"|"lock"|"win_key"|"task_manager"}
    /** The outer session version a Windows host speaks; a Mac speaks [PROTOCOL_VERSION]. */
    const val WINDOWS_PROTOCOL_VERSION = 2
    const val MAC_PORT = 17403
    const val WINDOWS_PORT = 17404
    const val TYPE_HELLO = 201

    // Mac -> Controller
    const val TYPE_DISPLAYS = 102
    const val TYPE_VIDEO = 103
    const val TYPE_UNLOCK_RESULT = 104
    const val TYPE_ERROR = 105
    const val TYPE_STATS = 106
    const val TYPE_PONG = 107
    const val TYPE_AUDIO = 109
    const val TYPE_CAPTURE_CLIPBOARD = 110
    const val TYPE_AUDIO_STATE = 111
    const val TYPE_FILE_READ = 112
    const val TYPE_FILE_STATE = 113
    const val TYPE_MAC_FILE_OFFER = 114
    const val TYPE_MAC_FILE_DATA = 115
    const val TYPE_VIDEO_CONFIG = 116
    const val TYPE_VIDEO_V2 = 117
    const val TYPE_READY = 202
    const val TYPE_BUSY = 203
    const val TYPE_REJECT = 204
    const val TYPE_END = 205

    data class Frame(val type: Int, val payload: ByteArray)

    data class Display(
        val id: Long,
        val x: Double,
        val y: Double,
        val w: Int,
        val h: Int,
        val scale: Double,
        val main: Boolean,
        /** A Windows computer's own screen: what it can be set to. Empty where it cannot. */
        val sizes: List<Pair<Int, Int>> = emptyList(),
        val scales: List<Int> = emptyList(),
    )

    data class ReadyInfo(
        val displays: List<Display>,
        val virtualOk: Boolean,
        val mode: String,
        val clipboardOk: Boolean = false,
        val audioOk: Boolean = false,
        val filesOk: Boolean = false,
        /** A Windows computer takes a PNG straight onto its clipboard ([TYPE_CLIPBOARD_IMAGE]). */
        val clipboardImageOk: Boolean = false,
        val videoProtocol: Int = VIDEO_PROTOCOL_V1,
        val videoCodecs: List<String> = emptyList(),
    )

    data class VideoConfigInfo(
        val generation: Long,
        val codec: String,
        val codecId: Int,
        val profile: String,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int,
        val bitDepth: Int,
        val chroma: String,
        val lowLatency: Boolean,
    )

    data class FileReadRequest(
        val offer: String,
        val seq: Long,
        val index: Int,
        val offset: Long,
        val count: Int,
    )

    data class FileStateInfo(
        val offer: String,
        val state: String,
        val done: Long,
        val total: Long,
        val reason: String = "",
        val savedName: String = "",
    )

    data class VideoPacket(
        val displayId: Long,
        val seq: Long,
        val ptsUs: Long,
        val isKey: Boolean,
        val annexB: ByteArray,
        val codecId: Int = CODEC_ID_H264,
        val generation: Long = 0L,
    )

    data class AudioPacket(
        val ptsUs: Long,
        val aac: ByteArray,
    )

    data class AudioStateInfo(
        val state: String,
        val configHex: String,
        val sampleRate: Int,
        val channels: Int,
        val localMuted: Boolean,
    )

    fun encodeFrame(type: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(5 + payload.size)
        out[0] = (type and 0xff).toByte()
        val len = payload.size
        out[1] = ((len ushr 24) and 0xff).toByte()
        out[2] = ((len ushr 16) and 0xff).toByte()
        out[3] = ((len ushr 8) and 0xff).toByte()
        out[4] = (len and 0xff).toByte()
        if (len > 0) System.arraycopy(payload, 0, out, 5, len)
        return out
    }

    fun encodeJsonFrame(type: Int, json: JSONObject): ByteArray =
        encodeFrame(type, json.toString().toByteArray(Charsets.UTF_8))

    @Throws(IOException::class)
    fun readFrame(input: DataInputStream): Frame {
        val hdr = ByteArray(5)
        input.readFully(hdr)
        val type = hdr[0].toInt() and 0xff
        val len = ((hdr[1].toInt() and 0xff) shl 24) or
            ((hdr[2].toInt() and 0xff) shl 16) or
            ((hdr[3].toInt() and 0xff) shl 8) or
            (hdr[4].toInt() and 0xff)
        if (len < 0 || len > MAX_FRAME_PAYLOAD) {
            throw IOException("Mac frame too large: type=$type len=$len")
        }
        val payload = ByteArray(len)
        if (len > 0) input.readFully(payload)
        return Frame(type, payload)
    }

    fun jsonOrNull(payload: ByteArray): JSONObject? =
        runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull()

    fun parseDisplays(array: JSONArray?): List<Display> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                add(
                    Display(
                        id = obj.optLong("id", 0L),
                        x = obj.optDouble("x", 0.0),
                        y = obj.optDouble("y", 0.0),
                        w = obj.optInt("w", 0),
                        h = obj.optInt("h", 0),
                        scale = obj.optDouble("scale", 1.0),
                        main = obj.optBoolean("main", false),
                        sizes = obj.optJSONArray("sizes")?.let { all ->
                            (0 until all.length()).mapNotNull { n ->
                                all.optJSONArray(n)?.let { it.optInt(0) to it.optInt(1) }?.takeIf { it.first > 0 && it.second > 0 }
                            }
                        }.orEmpty(),
                        scales = obj.optJSONArray("scales")?.let { all ->
                            (0 until all.length()).map { n -> all.optInt(n) }.filter { it in 100..500 }
                        }.orEmpty(),
                    ),
                )
            }
        }
    }

    fun parseReady(payload: ByteArray): ReadyInfo {
        val obj = jsonOrNull(payload) ?: return ReadyInfo(emptyList(), false, "")
        val mode = obj.optString("mode", "")
        val codecs = buildList {
            val arr = obj.optJSONArray("video_codecs")
            if (mode != "login" && arr != null) {
                for (i in 0 until arr.length()) {
                    val c = arr.optString(i, "")
                    if (c == "h264" || c == "hevc" || c == "av1") add(c)
                }
            }
        }
        return ReadyInfo(
            displays = parseDisplays(obj.optJSONArray("displays")),
            virtualOk = obj.optBoolean("virtual", false),
            mode = mode,
            clipboardOk = mode != "login" && obj.optBoolean("clipboard", false),
            audioOk = mode != "login" && obj.optBoolean("audio", false),
            filesOk = mode != "login" && obj.optBoolean("files", false),
            clipboardImageOk = obj.optBoolean("clipboard_image", false),
            videoProtocol = if (mode != "login" && obj.optInt("video_protocol", VIDEO_PROTOCOL_V1) == VIDEO_PROTOCOL_V2) {
                VIDEO_PROTOCOL_V2
            } else {
                VIDEO_PROTOCOL_V1
            },
            videoCodecs = codecs,
        )
    }

    /** Parses TypeFileRead (112): {"offer":"<id>","seq":1,"index":0,"offset":0,"count":65536}. */
    fun parseFileRead(payload: ByteArray): FileReadRequest? {
        val obj = jsonOrNull(payload) ?: return null
        val offer = obj.optString("offer", "")
        if (offer.isEmpty()) return null
        val seq = obj.optLong("seq", -1L)
        val index = obj.optInt("index", -1)
        val offset = obj.optLong("offset", -1L)
        val count = obj.optInt("count", -1)
        if (seq < 0 || index < 0 || offset < 0 || count < 0 || count > FILE_CHUNK) return null
        return FileReadRequest(offer = offer, seq = seq, index = index, offset = offset, count = count)
    }

    /** Parses TypeFileState (113): {"offer":"<id>","state":"receiving"|"done"|"failed"|"cancelled",...}. */
    fun parseFileState(payload: ByteArray): FileStateInfo? {
        val obj = jsonOrNull(payload) ?: return null
        val offer = obj.optString("offer", "")
        val state = obj.optString("state", "")
        if (offer.isEmpty() || state.isEmpty()) return null
        return FileStateInfo(
            offer = offer,
            state = state,
            done = obj.optLong("done", 0L).coerceAtLeast(0L),
            total = obj.optLong("total", 0L).coerceAtLeast(0L),
            reason = obj.optString("reason", ""),
            savedName = obj.optString("saved_name", ""),
        )
    }

    /** Encodes TypeFileOffer (14) for one file with optional mode ("clipboard"|"download"|"paste_image"). */
    fun fileOfferFrame(offer: String, name: String, size: Long, mode: String): ByteArray {
        val file = JSONObject().put("name", name).put("size", size.coerceAtLeast(0L))
        val body = JSONObject()
            .put("offer", offer)
            .put("mode", mode)
            .put("files", JSONArray().put(file))
        return encodeJsonFrame(TYPE_FILE_OFFER, body)
    }

    /** Encodes TypeFileData (15): u32 seq (big endian), u8 status (0 ok, 1 error), then bytes. */
    fun fileDataFrame(seq: Long, status: Int, data: ByteArray? = null, length: Int = data?.size ?: 0): ByteArray {
        val n = if (status == 0 && data != null) length.coerceIn(0, minOf(data.size, FILE_CHUNK)) else 0
        val payload = ByteArray(5 + n)
        payload[0] = ((seq ushr 24) and 0xff).toByte()
        payload[1] = ((seq ushr 16) and 0xff).toByte()
        payload[2] = ((seq ushr 8) and 0xff).toByte()
        payload[3] = (seq and 0xff).toByte()
        payload[4] = (status and 0xff).toByte()
        if (n > 0 && data != null) System.arraycopy(data, 0, payload, 5, n)
        return encodeFrame(TYPE_FILE_DATA, payload)
    }

    /** Encodes TypeFileCancel (16): {"offer":"<id>"}. */
    fun fileCancelFrame(offer: String): ByteArray =
        encodeJsonFrame(TYPE_FILE_CANCEL, JSONObject().put("offer", offer))

    /** Parses TypeAudio (109): u64 ptsUs (big endian), then one raw AAC-LC access unit. */
    fun parseAudio(payload: ByteArray): AudioPacket? {
        if (payload.size <= 8) return null
        val buf = ByteBuffer.wrap(payload, 0, 8).order(ByteOrder.BIG_ENDIAN)
        val ptsUs = buf.long
        return AudioPacket(ptsUs = ptsUs, aac = payload.copyOfRange(8, payload.size))
    }

    /** Parses TypeAudioState (111): {"state":"on"|"unsupported"|"failed","config":"1190","sample_rate":48000,"channels":2,"local_muted":true}. */
    fun parseAudioState(payload: ByteArray): AudioStateInfo? {
        val obj = jsonOrNull(payload) ?: return null
        val state = obj.optString("state", "")
        if (state.isEmpty()) return null
        return AudioStateInfo(
            state = state,
            configHex = obj.optString("config", ""),
            sampleRate = obj.optInt("sample_rate", 48000).coerceIn(8000, 96000),
            channels = obj.optInt("channels", 2).coerceIn(1, 2),
            localMuted = obj.optBoolean("local_muted", true),
        )
    }

    fun hexToBytes(hex: String): ByteArray? {
        if (hex.isEmpty() || (hex.length and 1) != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** Normalizes line breaks to LF as macOS keeps clipboard text. */
    fun toMacText(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

    fun codecIdForName(name: String): Int = when (name) {
        "h264" -> CODEC_ID_H264
        "hevc" -> CODEC_ID_HEVC
        "av1" -> CODEC_ID_AV1
        else -> CODEC_ID_UNKNOWN
    }

    /** Parses TypeVideoConfig (116), flat snake_case JSON. */
    fun parseVideoConfig(payload: ByteArray): VideoConfigInfo? {
        val obj = jsonOrNull(payload) ?: return null
        val gen = obj.optLong("generation", 0L)
        val codec = obj.optString("codec", "")
        val codecId = obj.optInt("codec_id", CODEC_ID_UNKNOWN)
        if (gen < 1L || codecId == CODEC_ID_UNKNOWN || codecIdForName(codec) != codecId) return null
        val width = obj.optInt("width", 0)
        val height = obj.optInt("height", 0)
        val fps = obj.optInt("fps", 0)
        val bitrate = obj.optInt("bitrate", 0)
        val bitDepth = obj.optInt("bit_depth", 0)
        val chroma = obj.optString("chroma", "")
        if (width < 64 || height < 64 || fps < 1 || bitrate <= 0 || bitDepth <= 0 || chroma.isEmpty()) return null
        return VideoConfigInfo(
            generation = gen,
            codec = codec,
            codecId = codecId,
            profile = obj.optString("profile", "main"),
            width = width,
            height = height,
            fps = fps,
            bitrate = bitrate,
            bitDepth = bitDepth,
            chroma = chroma,
            lowLatency = obj.optBoolean("low_latency", false),
        )
    }

    /** Parses TypeVideo (103): u32 display, u32 seq, u64 ptsUs, u8 flags (bit 0 = key), Annex B bytes. */
    fun parseVideo(payload: ByteArray): VideoPacket? {
        if (payload.size < 18) return null
        val buf = ByteBuffer.wrap(payload, 0, V1_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        val displayId = buf.int.toLong() and 0xffffffffL
        val seq = buf.int.toLong() and 0xffffffffL
        val ptsUs = buf.long
        val flags = buf.get().toInt() and 0xff
        if ((flags and 0xfe) != 0) return null
        val annexB = payload.copyOfRange(V1_HEADER_SIZE, payload.size)
        return VideoPacket(
            displayId = displayId,
            seq = seq,
            ptsUs = ptsUs,
            isKey = (flags and 1) == 1,
            annexB = annexB,
            codecId = CODEC_ID_H264,
            generation = 0L,
        )
    }

    /**
     * Parses TypeVideoV2 (117), 24-byte big-endian header:
     *   [0..4] display_id, [4..8] sequence, [8..16] pts_us, [16] flags (bit 0 = key, bits 1..7 = 0),
     *   [17] codec_id (1=h264, 2=hevc, 3=av1), [18..20] reserved (0), [20..24] generation (>= 1).
     */
    fun parseVideoV2(payload: ByteArray): VideoPacket? {
        if (payload.size < V2_HEADER_SIZE + 1) return null
        val buf = ByteBuffer.wrap(payload, 0, V2_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        val displayId = buf.int.toLong() and 0xffffffffL
        val seq = buf.int.toLong() and 0xffffffffL
        val ptsUs = buf.long
        val flags = buf.get().toInt() and 0xff
        if ((flags and 0xfe) != 0) return null
        val codecId = buf.get().toInt() and 0xff
        if (codecId !in CODEC_ID_H264..CODEC_ID_AV1) return null
        val reserved = buf.short.toInt() and 0xffff
        if (reserved != 0) return null
        val generation = buf.int.toLong() and 0xffffffffL
        if (generation == 0L) return null
        val data = payload.copyOfRange(V2_HEADER_SIZE, payload.size)
        return VideoPacket(
            displayId = displayId,
            seq = seq,
            ptsUs = ptsUs,
            isKey = (flags and 1) == 1,
            annexB = data,
            codecId = codecId,
            generation = generation,
        )
    }

    fun videoCapabilitiesFrame(caps: JSONObject): ByteArray =
        encodeJsonFrame(TYPE_VIDEO_CAPABILITIES, caps)

    fun videoReadyFrame(generation: Long, codec: String, acceleration: String, firstFrameMs: Long): ByteArray =
        encodeJsonFrame(
            TYPE_VIDEO_READY,
            JSONObject()
                .put("generation", generation)
                .put("codec", codec)
                .put("acceleration", acceleration)
                .put("first_frame_ms", firstFrameMs.coerceAtLeast(0L)),
        )

    fun videoFallbackFrame(generation: Long, failedCodec: String, reason: String, retryable: Boolean): ByteArray =
        encodeJsonFrame(
            TYPE_VIDEO_FALLBACK,
            JSONObject()
                .put("generation", generation)
                .put("failed_codec", failedCodec)
                .put("reason", reason)
                .put("retryable", retryable),
        )

    fun videoFeedbackFrame(
        generation: Long,
        intervalMs: Int,
        receivedFrames: Int,
        decodedFrames: Int,
        renderedFrames: Int,
        decodeP95Us: Int,
        queueDepth: Int,
        droppedFrames: Int,
    ): ByteArray = encodeJsonFrame(
        TYPE_VIDEO_FEEDBACK,
        JSONObject()
            .put("generation", generation)
            .put("interval_ms", intervalMs.coerceAtLeast(1))
            .put("received_frames", receivedFrames.coerceAtLeast(0))
            .put("decoded_frames", decodedFrames.coerceAtLeast(0))
            .put("rendered_frames", renderedFrames.coerceAtLeast(0))
            .put("decode_p95_us", decodeP95Us.coerceAtLeast(0))
            .put("queue_depth", queueDepth.coerceAtLeast(0))
            .put("dropped_frames", droppedFrames.coerceAtLeast(0)),
    )

    private fun norm(v: Float): Int = (v.coerceIn(0f, 1f) * 65535f).roundToInt().coerceIn(0, 65535)

    fun movePayload(displayId: Long, x: Float, y: Float): ByteArray {
        val buf = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
        buf.put(1.toByte())
        buf.putInt(displayId.toInt())
        buf.putShort(norm(x).toShort())
        buf.putShort(norm(y).toShort())
        return buf.array()
    }

    /** button: 0 left, 1 right, 2 middle. */
    fun buttonPayload(displayId: Long, x: Float, y: Float, button: Int, down: Boolean, clicks: Int = 1): ByteArray {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        buf.put(2.toByte())
        buf.putInt(displayId.toInt())
        buf.putShort(norm(x).toShort())
        buf.putShort(norm(y).toShort())
        buf.put(button.coerceIn(0, 2).toByte())
        buf.put(if (down) 1.toByte() else 0.toByte())
        buf.put(clicks.coerceIn(1, 255).toByte())
        return buf.array()
    }

    /** Positive dy scrolls up (content moves down), matching macOS CGEvent scroll wheel. */
    fun scrollPayload(dx: Int, dy: Int, pixels: Boolean): ByteArray {
        val buf = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
        buf.put(3.toByte())
        buf.putInt(dx)
        buf.putInt(dy)
        buf.put(if (pixels) 1.toByte() else 0.toByte())
        return buf.array()
    }

    fun keyPayload(code: Int, down: Boolean, flags: Long): ByteArray {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        buf.put(4.toByte())
        buf.putShort((code and 0xffff).toShort())
        buf.put(if (down) 1.toByte() else 0.toByte())
        buf.putLong(flags)
        return buf.array()
    }

    /** Windows key event: [6][HID usage u16][down u8][modifiers u32]. */
    fun keyHidPayload(usage: Int, down: Boolean): ByteArray {
        val buf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        buf.put(6.toByte())
        buf.putShort((usage and 0xffff).toShort())
        buf.put(if (down) 1.toByte() else 0.toByte())
        buf.putInt(0)
        return buf.array()
    }

    fun textPayloads(text: String): List<ByteArray> {
        if (text.isEmpty()) return emptyList()
        val out = mutableListOf<ByteArray>()
        var start = 0
        while (start < text.length) {
            var end = start
            var bytes = 0
            while (end < text.length) {
                val cp = text.codePointAt(end)
                val charCount = Character.charCount(cp)
                val utf8Len = when {
                    cp <= 0x7f -> 1
                    cp <= 0x7ff -> 2
                    cp <= 0xffff -> 3
                    else -> 4
                }
                if (bytes + utf8Len > MAX_INPUT_TEXT_BYTES && end > start) break
                bytes += utf8Len
                end += charCount
            }
            val chunk = text.substring(start, end).toByteArray(Charsets.UTF_8)
            val payload = ByteArray(1 + chunk.size)
            payload[0] = 5.toByte()
            System.arraycopy(chunk, 0, payload, 1, chunk.size)
            out.add(payload)
            start = end
        }
        return out
    }

    fun virtualDisplayFrame(w: Int, h: Int, scale: Int): ByteArray = encodeJsonFrame(
        TYPE_VIRTUAL_DISPLAY,
        JSONObject()
            .put("w", (w / 2 * 2).coerceIn(320, 4096))
            .put("h", (h / 2 * 2).coerceIn(200, 4096))
            .put("scale", scale.coerceIn(100, 500)),
    )

    fun physicalDisplayFrame(req: PhysicalRequest): ByteArray = encodeJsonFrame(
        TYPE_DISPLAY_MODE,
        JSONObject().put("id", req.id).put("w", req.w).put("h", req.h).put("scale", req.scale),
    )

    fun isEof(e: Throwable): Boolean = e is EOFException
}
