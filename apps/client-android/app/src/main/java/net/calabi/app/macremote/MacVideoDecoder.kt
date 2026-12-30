package net.calabi.app.macremote

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Hardware-first H.264 / HEVC Annex B decoder rendering directly to a Surface (zero YUV CPU
 * readback, avoiding Kirin EMUI 10 ImageReader buffer-cap and 0x30d 32-row stride bugs).
 *
 * Supports both legacy V1 (H.264) and Phase 1 V2 (generation-gated H.264 / HEVC with combined
 * VPS+SPS+PPS csd-0, actual-resolution MediaFormat, first-frame timeout, and hot fallback).
 */
internal class MacVideoDecoder(
    private val preferHardware: Boolean = true,
    private val onVideoSize: (width: Int, height: Int) -> Unit,
    private val onFirstFrame: () -> Unit,
    private val onDecoderInfo: (name: String, hardware: Boolean) -> Unit,
    private val onNeedKeyframe: () -> Unit,
    private val onVideoReady: ((generation: Long, codec: String, acceleration: String, firstFrameMs: Long) -> Unit)? = null,
    private val onVideoFallback: ((generation: Long, failedCodec: String, reason: String, retryable: Boolean) -> Unit)? = null,
) {
    private val lock = Any()
    private val timerHandler = Handler(Looper.getMainLooper())
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var instanceId = 0L
    private var currentConfigKey: ByteArray? = null
    private var currentHardware = false
    private var forceSoftware = !preferHardware
    private var consecutiveErrors = 0
    private var firstFrameDelivered = false
    private var firstKeySentAtMs = 0L
    private var needKeyframe = true
    private var closed = false
    private var paused = false

    // Per-interval Phase 1 feedback diagnostics (drained every 1s by MacSession).
    private var fbReceived = 0
    private var fbDecoded = 0
    private var fbRendered = 0
    private var fbDropped = 0
    private var fbWindowStartMs = SystemClock.elapsedRealtime()

    // Active V2 video config (null in legacy V1 mode).
    private var activeConfig: MacProtocol.VideoConfigInfo? = null
    private var fallbackSentForGen = 0L
    private var firstFrameTimeoutTask: Runnable? = null
    private var queuedBeforeFirstFrame = 0
    private var drainTask: Runnable? = null
    private var drainsLeft = 0

    fun setSurface(next: Surface?) {
        synchronized(lock) {
            if (surface === next) return
            cancelFirstFrameTimerLocked()
            releaseCodecLocked()
            surface = next
            currentConfigKey = null
            needKeyframe = true
            firstFrameDelivered = false
            if (next != null && !closed) {
                onNeedKeyframe()
            }
        }
    }

    /** Pauses or resumes decoding. */
    fun setPaused(isPaused: Boolean) {
        synchronized(lock) {
            // Pictures skipped while paused are what the next ones build on: start from a key frame.
            if (paused && !isPaused) needKeyframe = true
            paused = isPaused
            if (isPaused) {
                cancelFirstFrameTimerLocked()
            }
        }
    }

    fun awaitingKeyframe(): Boolean = synchronized(lock) { needKeyframe }

    /** Applies a new TypeVideoConfig (116) from the host, resetting decoder state for this generation. */
    fun applyConfig(cfg: MacProtocol.VideoConfigInfo) {
        synchronized(lock) {
            if (closed) return
            val prev = activeConfig
            if (prev != null && cfg.generation <= prev.generation) return
            cancelFirstFrameTimerLocked()
            releaseCodecLocked()
            activeConfig = cfg
            currentConfigKey = null
            consecutiveErrors = 0
            firstFrameDelivered = false
            firstKeySentAtMs = 0L
            needKeyframe = true
            // Hardware first for every new generation; HEVC/AV1 never fall back to mobile SW decode.
            forceSoftware = !preferHardware && cfg.codecId == MacProtocol.CODEC_ID_H264
            fallbackSentForGen = 0L
            fbWindowStartMs = SystemClock.elapsedRealtime()
            fbReceived = 0
            fbDecoded = 0
            fbRendered = 0
            fbDropped = 0
        }
    }

    /** A new connection counts its generations from the start again. */
    fun reset() {
        synchronized(lock) {
            if (closed) return
            cancelFirstFrameTimerLocked()
            releaseCodecLocked()
            activeConfig = null
            currentConfigKey = null
            consecutiveErrors = 0
            firstFrameDelivered = false
            firstKeySentAtMs = 0L
            needKeyframe = true
            fallbackSentForGen = 0L
        }
    }

    fun activeCodecName(): String = synchronized(lock) { activeConfig?.codec ?: "h264" }

    fun activeGeneration(): Long = synchronized(lock) { activeConfig?.generation ?: 0L }

    fun decode(packet: MacProtocol.VideoPacket) {
        synchronized(lock) {
            if (closed || paused) return
            val targetSurface = surface ?: return
            if (!targetSurface.isValid) return

            val v2Cfg = activeConfig
            if (v2Cfg != null) {
                // Strict generation & codec_id gating: discard stale frames.
                if (packet.generation != v2Cfg.generation || packet.codecId != v2Cfg.codecId) {
                    return
                }
                fbReceived++
            } else if (packet.generation != 0L) {
                return
            }

            val codecId = v2Cfg?.codecId ?: MacProtocol.CODEC_ID_H264
            val mime = mimeForCodecId(codecId)
            if (mime == null) {
                if (v2Cfg != null) emitFallbackLocked(v2Cfg, "codec_unsupported", retryable = true)
                return
            }

            if (packet.isKey) {
                val initData = extractInitData(codecId, packet.annexB)
                if (initData != null) {
                    if (codec == null || currentConfigKey == null || !currentConfigKey!!.contentEquals(initData.key)) {
                        val width = v2Cfg?.width ?: 1920
                        val height = v2Cfg?.height ?: 1080
                        if (!configureLocked(targetSurface, codecId, mime, width, height, initData)) {
                            if (v2Cfg != null) {
                                emitFallbackLocked(v2Cfg, "decoder_init_failed", retryable = true)
                            } else {
                                onNeedKeyframe()
                            }
                            return
                        }
                    }
                    if (v2Cfg != null && !firstFrameDelivered && firstFrameTimeoutTask == null) {
                        armFirstFrameTimerLocked(v2Cfg)
                    }
                }
            }

            val dec = codec
            if (dec == null) {
                needKeyframe = true
                onNeedKeyframe()
                return
            }
            if (needKeyframe && !packet.isKey) {
                fbDropped++
                onNeedKeyframe()
                return
            }

            try {
                val inIdx = dec.dequeueInputBuffer(10_000)
                if (inIdx < 0) {
                    drainOutputsLocked(dec, v2Cfg)
                    val retryIdx = dec.dequeueInputBuffer(5_000)
                    if (retryIdx < 0) {
                        needKeyframe = true
                        onNeedKeyframe()
                        return
                    }
                    queueInputLocked(dec, retryIdx, packet)
                } else {
                    queueInputLocked(dec, inIdx, packet)
                }
                needKeyframe = false
                drainOutputsLocked(dec, v2Cfg)
                drainSoonLocked(dec, v2Cfg)
                consecutiveErrors = 0
            } catch (e: Exception) {
                Log.w(TAG, "decode error (codec=$mime sw=$forceSoftware): ${e.message}")
                consecutiveErrors++
                releaseCodecLocked()
                currentConfigKey = null
                needKeyframe = true
                if (v2Cfg != null && v2Cfg.codecId != MacProtocol.CODEC_ID_H264) {
                    // Prefer hot fallback to H.264 HW over degrading HEVC/AV1 to mobile SW decode.
                    if (!firstFrameDelivered || consecutiveErrors >= 2) {
                        emitFallbackLocked(v2Cfg, "decode_error", retryable = true)
                        return
                    }
                } else if (!forceSoftware && consecutiveErrors >= 2) {
                    forceSoftware = true
                    Log.w(TAG, "switching Mac H.264 decoder to software fallback")
                } else if (v2Cfg != null && forceSoftware && consecutiveErrors >= 3) {
                    emitFallbackLocked(v2Cfg, "decode_error", retryable = false)
                    return
                }
                onNeedKeyframe()
            }
        }
    }

    private fun queueInputLocked(dec: MediaCodec, index: Int, packet: MacProtocol.VideoPacket) {
        val buf = dec.getInputBuffer(index) ?: return
        buf.clear()
        if (buf.capacity() < packet.annexB.size) {
            throw IllegalStateException("input buffer too small: ${buf.capacity()} < ${packet.annexB.size}")
        }
        buf.put(packet.annexB)
        val flags = if (packet.isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        dec.queueInputBuffer(index, 0, packet.annexB.size, packet.ptsUs, flags)
        if (!firstFrameDelivered) queuedBeforeFirstFrame++
    }

    // A hardware decoder finishes a frame after the input call returns. Waiting for the next packet
    // to collect it leaves the last change on a still screen unshown, the first frame included.
    private fun drainSoonLocked(dec: MediaCodec, v2Cfg: MacProtocol.VideoConfigInfo?) {
        drainsLeft = 12
        if (drainTask != null) return
        val myInstance = instanceId
        val task = object : Runnable {
            override fun run() {
                synchronized(lock) {
                    if (closed || paused || myInstance != instanceId || codec !== dec) {
                        if (drainTask === this) drainTask = null
                        return
                    }
                    runCatching { drainOutputsLocked(dec, v2Cfg) }
                    if (--drainsLeft > 0) timerHandler.postDelayed(this, DRAIN_INTERVAL_MS) else drainTask = null
                }
            }
        }
        drainTask = task
        timerHandler.postDelayed(task, DRAIN_INTERVAL_MS)
    }

    private fun drainOutputsLocked(dec: MediaCodec, v2Cfg: MacProtocol.VideoConfigInfo?) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = dec.dequeueOutputBuffer(info, 0)
            when {
                outIdx >= 0 -> {
                    val render = info.size > 0
                    dec.releaseOutputBuffer(outIdx, render)
                    fbDecoded++
                    if (render) fbRendered++
                    if (render && !firstFrameDelivered) {
                        firstFrameDelivered = true
                        cancelFirstFrameTimerLocked()
                        onFirstFrame()
                        if (v2Cfg != null) {
                            val elapsed = if (firstKeySentAtMs > 0L) {
                                (SystemClock.elapsedRealtime() - firstKeySentAtMs).coerceAtLeast(0L)
                            } else {
                                0L
                            }
                            val accel = if (currentHardware) "hardware" else "software"
                            onVideoReady?.invoke(v2Cfg.generation, v2Cfg.codec, accel, elapsed)
                        }
                    }
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = dec.outputFormat
                    val (w, h) = extractFormatSize(fmt)
                    if (w > 0 && h > 0) onVideoSize(w, h)
                }
                else -> return
            }
        }
    }

    private data class InitData(val csd0: ByteArray, val csd1: ByteArray?, val key: ByteArray)

    private fun extractInitData(codecId: Int, annexB: ByteArray): InitData? = when (codecId) {
        MacProtocol.CODEC_ID_H264 -> {
            val spsPps = extractSpsPps(annexB) ?: return null
            InitData(csd0 = spsPps.first, csd1 = spsPps.second, key = spsPps.first + spsPps.second)
        }
        MacProtocol.CODEC_ID_HEVC -> {
            val csd0 = extractHevcCsd0(annexB) ?: return null
            InitData(csd0 = csd0, csd1 = null, key = csd0)
        }
        else -> null
    }

    private fun configureLocked(
        targetSurface: Surface,
        codecId: Int,
        mime: String,
        width: Int,
        height: Int,
        initData: InitData,
    ): Boolean {
        releaseCodecLocked()
        val allowSoftware = (codecId == MacProtocol.CODEC_ID_H264)
        val candidates = selectDecoders(mime, softwareOnly = forceSoftware && allowSoftware, allowSoftware = allowSoftware)
        for ((name, isHardware, supportsLowLatency) in candidates) {
            val tryLowLatency = if (supportsLowLatency) listOf(true, false) else listOf(false)
            for (lowLatency in tryLowLatency) {
                var candidate: MediaCodec? = null
                try {
                    candidate = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(mime)
                    val format = MediaFormat.createVideoFormat(mime, width.coerceAtLeast(64), height.coerceAtLeast(64)).apply {
                        setByteBuffer("csd-0", ByteBuffer.wrap(initData.csd0))
                        if (initData.csd1 != null) {
                            setByteBuffer("csd-1", ByteBuffer.wrap(initData.csd1))
                        }
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                    }
                    candidate.configure(format, targetSurface, null, 0)
                    candidate.start()
                    codec = candidate
                    instanceId++
                    currentConfigKey = initData.key
                    currentHardware = isHardware
                    needKeyframe = true
                    onDecoderInfo(name ?: mime, isHardware)
                    return true
                } catch (e: Exception) {
                    Log.w(TAG, "configure failed for $name ($mime lowLatency=$lowLatency): ${e.message}")
                    runCatching { candidate?.release() }
                }
            }
        }
        return false
    }

    private fun armFirstFrameTimerLocked(cfg: MacProtocol.VideoConfigInfo) {
        cancelFirstFrameTimerLocked()
        firstKeySentAtMs = SystemClock.elapsedRealtime()
        queuedBeforeFirstFrame = 0
        scheduleFirstFrameCheckLocked(cfg)
    }

    private fun scheduleFirstFrameCheckLocked(cfg: MacProtocol.VideoConfigInfo) {
        val myInstance = instanceId
        val myGen = cfg.generation
        val task = Runnable {
            synchronized(lock) {
                if (closed || paused || firstFrameDelivered) return@synchronized
                if (myInstance != instanceId || activeConfig?.generation != myGen) return@synchronized
                codec?.let { runCatching { drainOutputsLocked(it, cfg) } }
                if (firstFrameDelivered) return@synchronized
                // Some decoders hold a frame until more arrive, and a still screen sends few: that
                // says nothing about the codec.
                val waited = SystemClock.elapsedRealtime() - firstKeySentAtMs
                if (queuedBeforeFirstFrame < FRAMES_TO_JUDGE && waited < FIRST_FRAME_GIVE_UP_MS) {
                    onNeedKeyframe()
                    scheduleFirstFrameCheckLocked(cfg)
                    return@synchronized
                }
                emitFallbackLocked(cfg, "first_frame_timeout", retryable = true)
            }
        }
        firstFrameTimeoutTask = task
        timerHandler.postDelayed(task, FIRST_FRAME_TIMEOUT_MS)
    }

    private fun cancelFirstFrameTimerLocked() {
        firstFrameTimeoutTask?.let { timerHandler.removeCallbacks(it) }
        firstFrameTimeoutTask = null
    }

    private fun emitFallbackLocked(cfg: MacProtocol.VideoConfigInfo, reason: String, retryable: Boolean) {
        if (cfg.generation == 0L || fallbackSentForGen == cfg.generation) return
        fallbackSentForGen = cfg.generation
        cancelFirstFrameTimerLocked()
        onVideoFallback?.invoke(cfg.generation, cfg.codec, reason, retryable)
    }

    private fun releaseCodecLocked() {
        instanceId++
        val current = codec ?: return
        codec = null
        runCatching { current.stop() }
        runCatching { current.release() }
    }

    data class FeedbackSnapshot(
        val generation: Long,
        val intervalMs: Int,
        val receivedFrames: Int,
        val decodedFrames: Int,
        val renderedFrames: Int,
        val droppedFrames: Int,
    )

    fun drainFeedbackSnapshot(): FeedbackSnapshot? = synchronized(lock) {
        val cfg = activeConfig ?: return null
        val now = SystemClock.elapsedRealtime()
        val interval = (now - fbWindowStartMs).toInt().coerceAtLeast(1)
        val snap = FeedbackSnapshot(
            generation = cfg.generation,
            intervalMs = interval,
            receivedFrames = fbReceived,
            decodedFrames = fbDecoded,
            renderedFrames = fbRendered,
            droppedFrames = fbDropped,
        )
        fbWindowStartMs = now
        fbReceived = 0
        fbDecoded = 0
        fbRendered = 0
        fbDropped = 0
        snap
    }

    fun close() {
        synchronized(lock) {
            closed = true
            cancelFirstFrameTimerLocked()
            releaseCodecLocked()
            surface = null
            currentConfigKey = null
            activeConfig = null
        }
    }

    private data class Candidate(val name: String?, val hardware: Boolean, val lowLatency: Boolean)

    private fun selectDecoders(mime: String, softwareOnly: Boolean, allowSoftware: Boolean): List<Candidate> {
        val hw = mutableListOf<Candidate>()
        val sw = mutableListOf<Candidate>()
        runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                val lowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                val isHw = isHardwareCodec(info)
                if (isHw) hw.add(Candidate(info.name, true, lowLatency))
                else if (allowSoftware) sw.add(Candidate(info.name, false, false))
            }
        }
        val ordered = mutableListOf<Candidate>()
        if (!softwareOnly) ordered.addAll(hw)
        if (allowSoftware) {
            ordered.addAll(sw)
            ordered.add(Candidate(null, false, false))
        }
        return ordered
    }

    companion object {
        private const val TAG = "CalabiMacDec"
        private const val MIME_AVC = "video/avc"
        private const val MIME_HEVC = "video/hevc"
        private const val MIME_AV1 = "video/av01"
        private const val FIRST_FRAME_TIMEOUT_MS = 1800L
        private const val FIRST_FRAME_GIVE_UP_MS = 9000L
        private const val FRAMES_TO_JUDGE = 4
        private const val DRAIN_INTERVAL_MS = 8L

        private val PROBE_MODES = listOf(
            Triple(3840, 2160, 30),
            Triple(2560, 1440, 60),
            Triple(1920, 1080, 120),
            Triple(1920, 1080, 60),
        )

        private fun mimeForCodecId(codecId: Int): String? = when (codecId) {
            MacProtocol.CODEC_ID_H264 -> MIME_AVC
            MacProtocol.CODEC_ID_HEVC -> MIME_HEVC
            MacProtocol.CODEC_ID_AV1 -> MIME_AV1
            else -> null
        }

        private fun isHardwareCodec(info: MediaCodecInfo): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated && !info.isSoftwareOnly
            } else {
                !isKnownSoftwareName(info.name)
            }

        private fun isKnownSoftwareName(name: String): Boolean {
            val lower = name.lowercase()
            return lower.startsWith("omx.google.") ||
                lower.startsWith("c2.android.") ||
                lower.contains(".sw.")
        }

        /**
         * Builds the Phase 1 TypeVideoCapabilities (20) JSON payload from real MediaCodecList hardware
         * capabilities. Mobile never advertises AV1 software decode.
         */
        fun probeCapabilitiesJson(preference: String = "auto"): JSONObject {
            val decoders = JSONArray()
            probeCodecEntry(MIME_HEVC, "hevc", listOf("main"), allowSoftware = false)?.let { decoders.put(it) }
            probeCodecEntry(MIME_AVC, "h264", listOf("main", "high"), allowSoftware = true)?.let { decoders.put(it) }
            probeCodecEntry(MIME_AV1, "av1", listOf("main"), allowSoftware = false)?.let { decoders.put(it) }
            return JSONObject()
                .put("version", MacProtocol.VIDEO_PROTOCOL_V2)
                .put("frame_versions", JSONArray().put(MacProtocol.VIDEO_PROTOCOL_V1).put(MacProtocol.VIDEO_PROTOCOL_V2))
                .put("preference", preference)
                .put("decoders", decoders)
        }

        private fun probeCodecEntry(
            mime: String,
            codecName: String,
            profiles: List<String>,
            allowSoftware: Boolean,
        ): JSONObject? {
            var bestCaps: MediaCodecInfo.CodecCapabilities? = null
            var bestHw = false
            var bestLowLatency = false
            runCatching {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                for (info in list.codecInfos) {
                    if (info.isEncoder) continue
                    val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                    val hw = isHardwareCodec(info)
                    if (!hw && !allowSoftware) continue
                    val lowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                    if (bestCaps == null || (hw && !bestHw) || (hw == bestHw && lowLatency && !bestLowLatency)) {
                        bestCaps = caps
                        bestHw = hw
                        bestLowLatency = lowLatency
                    }
                }
            }
            val caps = bestCaps ?: return null
            val videoCaps = caps.videoCapabilities ?: return null
            val modes = JSONArray()
            for ((w, h, fps) in PROBE_MODES) {
                val supported = runCatching { videoCaps.areSizeAndRateSupported(w, h, fps.toDouble()) }.getOrDefault(false)
                if (supported) {
                    modes.put(JSONObject().put("width", w).put("height", h).put("fps", fps))
                }
            }
            if (modes.length() == 0) {
                modes.put(JSONObject().put("width", 1920).put("height", 1080).put("fps", 60))
            }
            val profArr = JSONArray().apply { profiles.forEach { put(it) } }
            return JSONObject()
                .put("codec", codecName)
                .put("profiles", profArr)
                .put("bit_depths", JSONArray().put(8))
                .put("chroma", JSONArray().put("420"))
                .put("acceleration", if (bestHw) "hardware" else "software")
                .put("low_latency", bestLowLatency)
                .put("modes", modes)
        }

        private fun extractFormatSize(format: MediaFormat): Pair<Int, Int> {
            val hasCrop = format.containsKey("crop-left") && format.containsKey("crop-right") &&
                format.containsKey("crop-top") && format.containsKey("crop-bottom")
            if (hasCrop) {
                val w = format.getInteger("crop-right") - format.getInteger("crop-left") + 1
                val h = format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
                if (w > 0 && h > 0) return w to h
            }
            val w = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
            val h = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
            return w to h
        }

        /** Extracts Annex B SPS (NAL 7) and PPS (NAL 8) with 4-byte start codes for H.264 MediaCodec csd-0/csd-1. */
        internal fun extractSpsPps(annexB: ByteArray): Pair<ByteArray, ByteArray>? {
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            forEachNal(annexB) { start, end ->
                val nalType = annexB[start].toInt() and 0x1f
                if (nalType == 7 && sps == null) {
                    sps = withStartCode(annexB, start, end)
                } else if (nalType == 8 && pps == null) {
                    pps = withStartCode(annexB, start, end)
                }
            }
            val foundSps = sps ?: return null
            val foundPps = pps ?: return null
            return foundSps to foundPps
        }

        /**
         * Extracts Annex B HEVC VPS (NAL 32), SPS (NAL 33), and PPS (NAL 34) concatenated with
         * 4-byte start codes into a single csd-0 buffer as required by Android MediaCodec video/hevc.
         */
        internal fun extractHevcCsd0(annexB: ByteArray): ByteArray? {
            var vps: ByteArray? = null
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            forEachNal(annexB) { start, end ->
                if (end - start < 2) return@forEachNal
                val nalType = ((annexB[start].toInt() and 0xff) ushr 1) and 0x3f
                when (nalType) {
                    32 -> if (vps == null) vps = withStartCode(annexB, start, end)
                    33 -> if (sps == null) sps = withStartCode(annexB, start, end)
                    34 -> if (pps == null) pps = withStartCode(annexB, start, end)
                }
            }
            val foundVps = vps ?: return null
            val foundSps = sps ?: return null
            val foundPps = pps ?: return null
            val out = ByteArrayOutputStream(foundVps.size + foundSps.size + foundPps.size)
            out.write(foundVps)
            out.write(foundSps)
            out.write(foundPps)
            return out.toByteArray()
        }

        private inline fun forEachNal(annexB: ByteArray, onNal: (start: Int, end: Int) -> Unit) {
            val n = annexB.size
            var i = 0
            var nalStart = -1
            while (i + 3 <= n) {
                val scLen = when {
                    annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() && annexB[i + 2] == 1.toByte() -> 3
                    i + 4 <= n && annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() &&
                        annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte() -> 4
                    else -> 0
                }
                if (scLen > 0) {
                    if (nalStart >= 0 && i > nalStart) onNal(nalStart, i)
                    nalStart = i + scLen
                    i += scLen
                } else {
                    i++
                }
            }
            if (nalStart >= 0 && n > nalStart) onNal(nalStart, n)
        }

        private fun withStartCode(src: ByteArray, start: Int, end: Int): ByteArray {
            val out = ByteArrayOutputStream(4 + (end - start))
            out.write(0); out.write(0); out.write(0); out.write(1)
            out.write(src, start, end - start)
            return out.toByteArray()
        }
    }
}
