package net.calabi.app.macremote

import android.graphics.Bitmap
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Direct TCP 17403 client bound to this phone's mesh overlay IP (never protected, never falls back
 * to LAN/public). Decouples network reads from video decoding via a bounded queue so control frames
 * and heartbeats are never stalled.
 */
internal class MacClient(
    private val localOverlay: String,
    private val remoteOverlay: String,
    private val port: Int,
    private val clientName: String,
    private val audioWanted: Boolean = false,
    private val filesWanted: Boolean = false,
    // Windows: the size this phone is going to ask for, so the computer can start with it.
    private val displaySize: VirtualRequest? = null,
    private val listener: Listener,
) {
    interface Listener {
        fun onReady(info: MacProtocol.ReadyInfo)
        fun onDisplays(displays: List<MacProtocol.Display>, virtualOk: Boolean)
        fun onDisplayNotice(notice: DisplayNotice?) {}
        /** Nothing has come for a while, or something has again. */
        fun onStalled(stalled: Boolean) {}
        /** Something in the session did not work; it goes on. */
        fun onError(code: String) {}
        fun onVideoConfig(config: MacProtocol.VideoConfigInfo)
        fun onVideo(packet: MacProtocol.VideoPacket)
        fun onAudio(packet: MacProtocol.AudioPacket)
        fun onAudioState(state: MacProtocol.AudioStateInfo)
        fun onMacClipboard(text: String)
        fun onFileRead(req: MacProtocol.FileReadRequest)
        fun onFileState(state: MacProtocol.FileStateInfo)
        fun onStats(locked: Boolean, editing: Boolean, tapSeq: Long, desktop: String? = null, loginDone: Boolean = true, lidClosed: Boolean = false, exposed: String? = null)
        fun onUserState(desktop: String?, locked: Boolean, userReady: Boolean) {}
        fun onFocus(editing: Boolean, tapSeq: Long) {}
        fun onUnlockResult(ok: Boolean, reason: String)
        fun onLoginWindowReady(width: Int, height: Int)
        fun onLoginWindowDuringHandover()
        fun onLoginPicture(bitmap: Bitmap, remoteWidth: Int, remoteHeight: Int, lit: Boolean)
        fun onLoginHandover()
        fun onBusy()
        fun onReject(code: String, reason: String)
        fun onEnded(reason: String)
        fun onFailed(code: String, reason: String)
    }

    private val closed = AtomicBoolean(false)
    private val writeLock = Any()
    @Volatile private var socket: Socket? = null
    @Volatile private var output: OutputStream? = null
    @Volatile private var rfbClient: MacRfbClient? = null
    private val videoQueue = ArrayBlockingQueue<MacProtocol.VideoPacket>(24)
    private val needKey = AtomicBoolean(true)
    private val lastKeyReqAt = AtomicLong(0L)
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "calabi-mac-tx").apply { isDaemon = true } }
    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "calabi-mac-ping").apply { isDaemon = true } }
    private var readerThread: Thread? = null
    private var videoThread: Thread? = null

    fun start(account: String, passwordChars: CharArray, verify: Boolean = true) {
        val pwCopy = passwordChars.copyOf()
        readerThread = Thread({
            try {
                runLoop(account, pwCopy, verify)
            } finally {
                pwCopy.fill('\u0000')
            }
        }, "calabi-mac-rx").apply {
            isDaemon = true
            start()
        }
    }

    private fun runLoop(account: String, passwordChars: CharArray, verify: Boolean) {
        val sock = Socket()
        try {
            sock.tcpNoDelay = true
            sock.keepAlive = true
            // Bind strictly to the active WireGuard overlay IP so traffic cannot leak outside the mesh.
            sock.bind(InetSocketAddress(InetAddress.getByName(localOverlay), 0))
            sock.connect(InetSocketAddress(InetAddress.getByName(remoteOverlay), port), 10_000)
            if (closed.get()) {
                runCatching { sock.close() }
                return
            }
            socket = sock
            output = sock.getOutputStream()

            val rfbPassword = passwordChars.copyOf()
            val helloJson = JSONObject()
                .put("version", if (port == MacProtocol.WINDOWS_PORT) MacProtocol.WINDOWS_PROTOCOL_VERSION else MacProtocol.PROTOCOL_VERSION)
                .put("name", clientName.take(64).ifBlank { "Calabi Android" })
                .put("video_protocol", JSONArray().put(MacProtocol.VIDEO_PROTOCOL_V1).put(MacProtocol.VIDEO_PROTOCOL_V2))
            if (verify) helloJson.put("verify", true)
            if (port == MacProtocol.WINDOWS_PORT) helloJson.put("focus", true)
            if (port == MacProtocol.WINDOWS_PORT) displaySize?.let { (w, h, scale, hz) ->
                helloJson.put("display", JSONObject().put("w", w).put("h", h).put("hz", hz).put("scale", scale))
            }
            if (audioWanted) helloJson.put("audio", true)
            if (filesWanted) helloJson.put("files", true)
            val helloBytes = MacProtocol.encodeJsonFrame(MacProtocol.TYPE_HELLO, helloJson)
            if (verify) {
                val verifyJson = JSONObject()
                    .put("account", account)
                    .put("password", String(passwordChars))
                val verifyBytes = MacProtocol.encodeJsonFrame(MacProtocol.TYPE_VERIFY, verifyJson)
                try {
                    writeRaw(helloBytes)
                    writeRaw(verifyBytes)
                } finally {
                    verifyBytes.fill(0)
                    passwordChars.fill('\u0000')
                }
            } else {
                passwordChars.fill('\u0000')
                writeRaw(helloBytes)
            }

            sock.soTimeout = 60_000
            val live = LiveStream(sock.getInputStream()) { sessionAlive() }
            val input = DataInputStream(BufferedInputStream(live, 65536))
            val first = MacProtocol.readFrame(input)
            sock.soTimeout = LiveStream.QUIET_MS

            when (first.type) {
                MacProtocol.TYPE_BUSY -> {
                    rfbPassword.fill('\u0000')
                    listener.onBusy()
                    close()
                    return
                }
                MacProtocol.TYPE_REJECT -> {
                    rfbPassword.fill('\u0000')
                    val obj = MacProtocol.jsonOrNull(first.payload)
                    listener.onReject(obj?.optString("code").orEmpty().ifBlank { "rejected" }, obj?.optString("reason").orEmpty())
                    close()
                    return
                }
                MacProtocol.TYPE_READY -> {
                    val ready = MacProtocol.parseReady(first.payload)
                    if (ready.mode == "login") {
                        if (!verify) {
                            rfbPassword.fill('\u0000')
                            listener.onLoginWindowDuringHandover()
                            close()
                            return
                        }
                        // Switch this same TCP connection into RFB login-window mode.
                        sock.soTimeout = 0
                        val rfb = MacRfbClient(
                            input = input,
                            output = sock.getOutputStream(),
                            listener = object : MacRfbClient.Listener {
                                override fun onLoginScreenReady(width: Int, height: Int) {
                                    listener.onLoginWindowReady(width, height)
                                }

                                override fun onPicture(bitmap: Bitmap, remoteWidth: Int, remoteHeight: Int, lit: Boolean) {
                                    listener.onLoginPicture(bitmap, remoteWidth, remoteHeight, lit)
                                }

                                override fun onAuthFailed(reason: String) {
                                    listener.onReject("login_failed", reason)
                                }

                                override fun onClosed(error: String?) {
                                    if (!closed.get()) listener.onLoginHandover()
                                }
                            },
                        )
                        rfbClient = rfb
                        rfb.run(account, rfbPassword)
                        close()
                        return
                    }
                    rfbPassword.fill('\u0000')
                    startVideoPump()
                    live.watching = true
                    startHeartbeat(live)
                    listener.onReady(ready)
                }
                else -> {
                    rfbPassword.fill('\u0000')
                    listener.onFailed("protocol", "unexpected frame ${first.type}")
                    close()
                    return
                }
            }

            while (!closed.get()) {
                val frame = MacProtocol.readFrame(input)
                when (frame.type) {
                    MacProtocol.TYPE_VIDEO -> {
                        val packet = MacProtocol.parseVideo(frame.payload) ?: continue
                        enqueueVideo(packet)
                    }
                    MacProtocol.TYPE_VIDEO_CONFIG -> {
                        val cfg = MacProtocol.parseVideoConfig(frame.payload) ?: continue
                        // Proactively evict stale queued video frames and reset keyframe gate.
                        videoQueue.clear()
                        needKey.set(false)
                        listener.onVideoConfig(cfg)
                    }
                    MacProtocol.TYPE_VIDEO_V2 -> {
                        val packet = MacProtocol.parseVideoV2(frame.payload) ?: continue
                        enqueueVideo(packet)
                    }
                    MacProtocol.TYPE_AUDIO -> {
                        val packet = MacProtocol.parseAudio(frame.payload) ?: continue
                        listener.onAudio(packet)
                    }
                    MacProtocol.TYPE_AUDIO_STATE -> {
                        val st = MacProtocol.parseAudioState(frame.payload) ?: continue
                        listener.onAudioState(st)
                    }
                    MacProtocol.TYPE_CAPTURE_CLIPBOARD -> {
                        if (frame.payload.isNotEmpty() && frame.payload.size <= MacProtocol.CLIPBOARD_LIMIT) {
                            val text = String(frame.payload, Charsets.UTF_8)
                            if (text.isNotEmpty()) listener.onMacClipboard(text)
                        }
                    }
                    MacProtocol.TYPE_FILE_READ -> {
                        val req = MacProtocol.parseFileRead(frame.payload) ?: continue
                        listener.onFileRead(req)
                    }
                    MacProtocol.TYPE_FILE_STATE -> {
                        val st = MacProtocol.parseFileState(frame.payload) ?: continue
                        listener.onFileState(st)
                    }
                    MacProtocol.TYPE_DISPLAYS -> {
                        val obj = MacProtocol.jsonOrNull(frame.payload) ?: continue
                        if (!obj.optBoolean("status_only", false)) {
                            listener.onDisplays(MacProtocol.parseDisplays(obj.optJSONArray("displays")), obj.optBoolean("virtual", false))
                        }
                        listener.onDisplayNotice(DisplayNotice(
                            obj.optInt("requested_hz", 0), obj.optInt("refresh_hz", 0),
                            obj.optInt("requested_scale", 0), obj.optInt("actual_scale", 0),
                            own = !obj.optBoolean("virtual", true),
                        ).takeIf { it.warnHz || it.warnScale })
                    }
                    MacProtocol.TYPE_STATS -> {
                        val obj = MacProtocol.jsonOrNull(frame.payload) ?: continue
                        listener.onStats(
                            locked = obj.optBoolean("locked", false),
                            editing = obj.optBoolean("editing", false),
                            tapSeq = obj.optLong("tap_seq", 0L),
                            desktop = if (obj.has("desktop")) obj.optString("desktop") else null,
                            loginDone = obj.optBoolean("login_done", true), // an older Mac does not say
                            lidClosed = obj.optBoolean("lid_closed", false),
                            exposed = if (obj.has("privacy_exposed")) obj.optString("privacy_exposed") else null,
                        )
                    }
                    MacProtocol.TYPE_FOCUS -> {
                        val obj = MacProtocol.jsonOrNull(frame.payload) ?: continue
                        listener.onFocus(obj.optBoolean("editing", false), obj.optLong("tap_seq", 0L))
                    }
                    MacProtocol.TYPE_USER_STATE -> {
                        val obj = MacProtocol.jsonOrNull(frame.payload) ?: continue
                        listener.onUserState(
                            desktop = if (obj.has("desktop")) obj.optString("desktop") else null,
                            locked = obj.optBoolean("locked", false),
                            userReady = obj.optBoolean("user_ready", false),
                        )
                    }
                    MacProtocol.TYPE_UNLOCK_RESULT -> {
                        val obj = MacProtocol.jsonOrNull(frame.payload)
                        listener.onUnlockResult(obj?.optBoolean("ok") == true, obj?.optString("reason").orEmpty())
                    }
                    MacProtocol.TYPE_PING -> sendFrame(MacProtocol.TYPE_PONG)
                    MacProtocol.TYPE_PONG -> Unit
                    MacProtocol.TYPE_ERROR -> listener.onError(MacProtocol.jsonOrNull(frame.payload)?.optString("code").orEmpty())
                    MacProtocol.TYPE_END -> {
                        val reason = MacProtocol.jsonOrNull(frame.payload)?.optString("reason").orEmpty()
                        listener.onEnded(reason)
                        close()
                        return
                    }
                    else -> Unit
                }
            }
        } catch (e: Exception) {
            if (!closed.get()) {
                val code = when (e) {
                    is ConnectException -> if (e.message?.contains("refused", ignoreCase = true) == true) "refused" else "offline"
                    is SocketTimeoutException -> "timeout"
                    else -> "closed"
                }
                listener.onFailed(code, e.message.orEmpty())
            }
            close()
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun enqueueVideo(packet: MacProtocol.VideoPacket) {
        if (needKey.get() && !packet.isKey) {
            requestKeyframeThrottled()
            return
        }
        if (videoQueue.offer(packet)) {
            if (packet.isKey) needKey.set(false)
            return
        }
        // Queue full: drop stale queued video frames so decoder catches up on the next key frame.
        videoQueue.clear()
        if (packet.isKey && videoQueue.offer(packet)) {
            needKey.set(false)
        } else {
            needKey.set(true)
            requestKeyframeThrottled()
        }
    }

    private fun startVideoPump() {
        videoThread = Thread({
            while (!closed.get()) {
                val packet = try {
                    videoQueue.poll(250, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
                if (!closed.get()) {
                    listener.onVideo(packet)
                }
            }
        }, "calabi-mac-dec").apply {
            isDaemon = true
            start()
        }
    }

    /** Asks on a second connection: a host that still has the session answers "busy" at once. */
    private fun sessionAlive(): Boolean = !closed.get() && runCatching {
        Socket().use { probe ->
            probe.bind(InetSocketAddress(InetAddress.getByName(localOverlay), 0))
            probe.connect(InetSocketAddress(InetAddress.getByName(remoteOverlay), port), LiveStream.PROBE_MS)
            probe.soTimeout = LiveStream.PROBE_MS
            MacProtocol.readFrame(DataInputStream(probe.getInputStream())).type == MacProtocol.TYPE_BUSY
        }
    }.getOrDefault(false)

    private fun startHeartbeat(live: LiveStream) {
        scheduler.scheduleWithFixedDelay({
            if (!closed.get()) sendFrame(MacProtocol.TYPE_PING)
        }, 2, 2, TimeUnit.SECONDS)
        var stalled = false
        scheduler.scheduleWithFixedDelay({
            val now = live.quietMs() >= LiveStream.STALLED_MS
            if (!closed.get() && now != stalled) {
                stalled = now
                listener.onStalled(now)
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    fun requestKeyframeThrottled() {
        val now = SystemClock.elapsedRealtime()
        val prev = lastKeyReqAt.get()
        if (now - prev >= 500L && lastKeyReqAt.compareAndSet(prev, now)) {
            sendFrame(MacProtocol.TYPE_KEYFRAME)
        }
    }

    fun sendFrame(type: Int, payload: ByteArray = ByteArray(0)) {
        if (closed.get()) return
        val encoded = MacProtocol.encodeFrame(type, payload)
        runCatching {
            writer.execute {
                if (closed.get()) return@execute
                try {
                    writeRaw(encoded)
                } catch (_: Exception) {
                    // Reader will observe the broken socket and notify failure.
                }
            }
        }
    }

    fun sendClipboard(text: String): Boolean {
        if (closed.get()) return false
        val mac = MacProtocol.toMacText(text)
        if (mac.isEmpty()) return false
        val bytes = mac.toByteArray(Charsets.UTF_8)
        if (bytes.size > MacProtocol.CLIPBOARD_LIMIT) return false
        sendFrame(MacProtocol.TYPE_CLIPBOARD, bytes)
        return true
    }

    fun sendUnlock(passwordChars: CharArray) {
        if (closed.get()) return
        val bytes = String(passwordChars).toByteArray(Charsets.UTF_8)
        val encoded = MacProtocol.encodeFrame(MacProtocol.TYPE_UNLOCK, bytes)
        bytes.fill(0)
        runCatching {
            writer.execute {
                try {
                    if (!closed.get()) writeRaw(encoded)
                } catch (_: Exception) {
                } finally {
                    encoded.fill(0)
                }
            }
        }
    }

    fun sendRfbPointer(buttons: Int, nx: Float, ny: Float) {
        val rfb = rfbClient ?: return
        if (closed.get()) return
        val x = (nx.coerceIn(0f, 1f) * (rfb.remoteWidth - 1).coerceAtLeast(0)).toInt()
        val y = (ny.coerceIn(0f, 1f) * (rfb.remoteHeight - 1).coerceAtLeast(0)).toInt()
        runCatching { writer.execute { if (!closed.get()) rfb.sendPointer(buttons, x, y) } }
    }

    fun sendRfbKey(keySym: Int, down: Boolean) {
        val rfb = rfbClient ?: return
        if (closed.get()) return
        runCatching { writer.execute { if (!closed.get()) rfb.sendKey(keySym, down) } }
    }

    fun sendRfbTap(keySym: Int) {
        val rfb = rfbClient ?: return
        if (closed.get()) return
        runCatching { writer.execute { if (!closed.get()) rfb.tapKey(keySym) } }
    }

    fun sendRfbText(text: String, pressReturn: Boolean = false) {
        val rfb = rfbClient ?: return
        if (closed.get()) return
        runCatching {
            writer.execute {
                if (!closed.get()) {
                    if (rfb.typeAscii(text) && pressReturn) {
                        rfb.tapKey(MacRfbClient.KEY_RETURN)
                    }
                }
            }
        }
    }

    fun sendRawEncoded(encoded: ByteArray) {
        if (closed.get()) return
        runCatching {
            writer.execute {
                if (closed.get()) return@execute
                try {
                    writeRaw(encoded)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun sendVideoCapabilities(caps: JSONObject) {
        sendRawEncoded(MacProtocol.videoCapabilitiesFrame(caps))
    }

    fun sendVideoReady(generation: Long, codec: String, acceleration: String, firstFrameMs: Long) {
        sendRawEncoded(MacProtocol.videoReadyFrame(generation, codec, acceleration, firstFrameMs))
    }

    fun sendVideoFallback(generation: Long, failedCodec: String, reason: String, retryable: Boolean) {
        sendRawEncoded(MacProtocol.videoFallbackFrame(generation, failedCodec, reason, retryable))
    }

    fun sendVideoFeedback(
        generation: Long,
        intervalMs: Int,
        receivedFrames: Int,
        decodedFrames: Int,
        renderedFrames: Int,
        decodeP95Us: Int,
        queueDepth: Int,
        droppedFrames: Int,
    ) {
        sendRawEncoded(
            MacProtocol.videoFeedbackFrame(
                generation = generation,
                intervalMs = intervalMs,
                receivedFrames = receivedFrames,
                decodedFrames = decodedFrames,
                renderedFrames = renderedFrames,
                decodeP95Us = decodeP95Us,
                queueDepth = queueDepth,
                droppedFrames = droppedFrames,
            ),
        )
    }

    private fun writeRaw(bytes: ByteArray) {
        synchronized(writeLock) {
            val out = output ?: return
            out.write(bytes)
            out.flush()
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        rfbClient?.close()
        rfbClient = null
        // Close TCP directly without sending TypeBye (controllerLimit(TypeBye) == -1 on Mac daemon;
        // matches desktop relay.go so the Mac finishes with clean "controller disconnected" + blackout).
        videoQueue.clear()
        runCatching { socket?.close() }
        socket = null
        output = null
        scheduler.shutdownNow()
        writer.shutdownNow()
        videoThread?.interrupt()
        readerThread?.interrupt()
    }
}
