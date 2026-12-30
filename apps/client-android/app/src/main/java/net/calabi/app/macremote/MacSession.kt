package net.calabi.app.macremote

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.calabi.app.CoreClient
import net.calabi.app.rdp.RdpQuality
import net.calabi.app.rdp.RdpScale
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max

internal enum class MacLoginPhase { WAKING, TYPING, MANUAL }

internal sealed interface MacSessionState {
    data object Connecting : MacSessionState
    data class LoginWindow(val phase: MacLoginPhase) : MacSessionState
    data object Handover : MacSessionState
    data object Active : MacSessionState
    /** The connection dropped and is being brought back. */
    data object Reconnecting : MacSessionState
    data class Failed(val code: String, val reason: String = "") : MacSessionState
    data class Ended(val reason: String = "") : MacSessionState
}

internal data class MacUnlockNotice(val ok: Boolean, val reason: String = "")

internal data class MacImeFocus(
    val editing: Boolean = false,
    val tapSeq: Long = 0L,
    val eventSeq: Long = 0L,
)

internal data class MacStatsSnapshot(
    val width: Int,
    val height: Int,
    val frames: Long,
    val bytes: Long,
    val connectedMs: Long,
    val atMs: Long,
    val capFps: Int = 0,
)

internal enum class MacCodecSwitchResult {
    OK,
    UNSUPPORTED_V1,
    UNSUPPORTED_BOTH,
    UNSUPPORTED_CONTROLLER,
    UNSUPPORTED_HOST,
}

/**
 * Coordinates one authorized Mac remote control session: ticket verification, TCP 17403 client,
 * MediaCodec Surface decoder, adaptive virtual display sizing, auto-unlock, and input dispatch.
 */
internal class MacSession(
    private val prepared: JSONObject,
    private val clientName: String,
    initialQuality: RdpQuality = RdpQuality.ADAPTIVE,
    initialScale: RdpScale = RdpScale.AUTO,
    initialFps: Int = 60,
    initialVideoPreference: String = "auto",
    preferHardware: Boolean = true,
    private val audioWanted: Boolean = false,
    val filesWanted: Boolean = true,
    private val displayDensity: Float = 2f,
    initialViewportWidth: Int = 0,
    initialViewportHeight: Int = 0,
) {
    val ticket: String get() = prepared.getString("token")
    val host: String get() = prepared.getString("host")
    val local: String get() = prepared.getString("local")
    val port: Int get() = prepared.optInt("port", MacProtocol.MAC_PORT)
    /** The computer at the other end runs Windows: its own port, key codes and system actions. */
    val windows: Boolean get() = port == MacProtocol.WINDOWS_PORT
    private val remoteApi: String get() = if (windows) "/v1/remote/win-native" else "/v1/remote/mac"
    /** What copy and paste are pressed with: Ctrl on Windows, Command on a Mac. */
    val shortcutFlag: Long get() = if (windows) MacKeyMap.FLAG_CONTROL else MacKeyMap.FLAG_COMMAND
    /** Keys currently held on a Windows computer, so a shortcut only adds the modifiers it lacks. */
    private val heldKeys = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "calabi-mac-ctl").apply { isDaemon = true } }
    private val closed = AtomicBoolean(false)

    private val mutableState = MutableStateFlow<MacSessionState>(MacSessionState.Connecting)
    val state = mutableState.asStateFlow()

    private val mutableDisplays = MutableStateFlow<List<MacProtocol.Display>>(emptyList())
    val displays = mutableDisplays.asStateFlow()

    private val mutableDisplayId = MutableStateFlow(0L)
    val activeDisplayId = mutableDisplayId.asStateFlow()

    private val mutableVirtualOk = MutableStateFlow(false)
    val virtualOk = mutableVirtualOk.asStateFlow()

    private val mutableClipboardOk = MutableStateFlow(false)
    val clipboardOk = mutableClipboardOk.asStateFlow()

    private val mutableFilesOk = MutableStateFlow(false)
    val filesOk = mutableFilesOk.asStateFlow()
    private val mutableClipImageOk = MutableStateFlow(false)
    val clipImageOk = mutableClipImageOk.asStateFlow()

    private val mutableRemoteClipboard = MutableStateFlow<Pair<Long, String>?>(null)
    val remoteClipboard = mutableRemoteClipboard.asStateFlow()

    private val mutableAudioNotice = MutableStateFlow<String?>(null)
    val audioNotice = mutableAudioNotice.asStateFlow()
    private val mutableDisplayNotice = MutableStateFlow<DisplayNotice?>(null)
    val displayNotice = mutableDisplayNotice.asStateFlow()
    fun clearDisplayNotice() {
        mutableDisplayNotice.value = null
    }

    /** Why the computer's own screen is not fully covered; empty when it is. */
    private val mutableExposed = MutableStateFlow("")
    val exposed = mutableExposed.asStateFlow()

    private val mutableStalled = MutableStateFlow(false)
    val stalled = mutableStalled.asStateFlow()

    private val mutableScreenChoice = MutableStateFlow(ScreenChoice())
    val screenChoice = mutableScreenChoice.asStateFlow()
    private val mutableScreenFailed = MutableStateFlow(false)
    val screenFailed = mutableScreenFailed.asStateFlow()
    fun clearScreenFailed() {
        mutableScreenFailed.value = false
    }
    private var lastPhysical: PhysicalRequest? = null
    private var screenChoiceFor = 0L // the display it was made for
    private var sizeBefore: Pair<Int, Int>? = null // of the choice before the last one

    private val mutableLocked = MutableStateFlow(false)
    val locked = mutableLocked.asStateFlow()

    /** The Mac's lid is shut and no other screen is lit: no picture, and macOS takes no password. */
    private val mutableLidClosed = MutableStateFlow(false)
    val lidClosed = mutableLidClosed.asStateFlow()
    private var lidReports = 0

    private val mutableImeFocus = MutableStateFlow(MacImeFocus())
    val imeFocus = mutableImeFocus.asStateFlow()

    private val mutableCover = MutableStateFlow(false)
    val cover = mutableCover.asStateFlow()

    private val mutableUnlockNotice = MutableStateFlow<MacUnlockNotice?>(null)
    val unlockNotice = mutableUnlockNotice.asStateFlow()

    private val mutableVideoSize = MutableStateFlow(0 to 0)
    val videoSize = mutableVideoSize.asStateFlow()

    private val mutableFirstFrame = MutableStateFlow(false)
    val firstFrame = mutableFirstFrame.asStateFlow()

    private val mutableDecoderInfo = MutableStateFlow("")
    val decoderInfo = mutableDecoderInfo.asStateFlow()

    private val mutableLoginPicture = MutableStateFlow<Bitmap?>(null)
    val loginPicture = mutableLoginPicture.asStateFlow()

    private val mutableLoginLit = MutableStateFlow(false)
    val loginLit = mutableLoginLit.asStateFlow()

    private val mutableDecoderHardware = MutableStateFlow(true)
    val decoderHardware = mutableDecoderHardware.asStateFlow()

    private val mutableQuality = MutableStateFlow(initialQuality)
    val currentQuality = mutableQuality.asStateFlow()

    private val mutableVideoProtocol = MutableStateFlow(MacProtocol.VIDEO_PROTOCOL_V1)
    val videoProtocolFlow = mutableVideoProtocol.asStateFlow()

    private val mutableVideoPreference = MutableStateFlow(sanitizeVideoPreference(initialVideoPreference))
    val videoPreferenceFlow = mutableVideoPreference.asStateFlow()

    private val mutableActiveVideoCodec = MutableStateFlow("h264")
    val activeVideoCodec = mutableActiveVideoCodec.asStateFlow()

    @Volatile private var hostVideoCodecs: List<String>? = null
    @Volatile private var controllerVideoCodecs: List<String>? = null

    private val receivedFrames = AtomicLong(0L)
    private val receivedBytes = AtomicLong(0L)
    @Volatile private var connectedAt = 0L

    @Volatile private var quality: RdpQuality = initialQuality
    @Volatile private var scaleOption: RdpScale = initialScale
    @Volatile private var targetFps: Int = sanitizeFps(initialFps)
    /** The frame limit in the host's last video_config; 0 until one arrives. */
    @Volatile private var streamCapFps: Int = 0
    @Volatile private var viewportWidth: Int = initialViewportWidth
    @Volatile private var viewportHeight: Int = initialViewportHeight

    private data class CaptureConfigRequest(val fps: Int, val bitrate: Int, val maxEdge: Int)
    private var lastVirtual: VirtualRequest? = null
    private var lastSentConfig: CaptureConfigRequest? = null
    private var pendingVirtualTask: Runnable? = null
    private var sentViewport: Pair<Int, Int>? = null // the window size lastVirtual was made for
    private var awaitingVirtualAspect: Pair<Int, Int>? = null
    private val virtualSettleFallback = Runnable {
        awaitingVirtualAspect = null
        if (!closed.get() && lastDecodedSize.first > 0) mutableFirstFrame.value = true
    }
    @Volatile private var lastDecodedSize = 0 to 0

    @Volatile private var client: MacClient? = null
    private val audioPlayer = MacAudioPlayer()
    private val fileSender = MacFileSender { raw -> client?.sendRawEncoded(raw) }
    val transferState = fileSender.state
    private var lastClip: String? = null
    private var clipSeq = 0L
    private var imeFocusSeq = 0L
    @Volatile private var foreground = true
    @Volatile private var videoProtocol = MacProtocol.VIDEO_PROTOCOL_V1
    private var busyRetries = 0
    private var handedOver = false
    private var handoverSince = 0L
    // This sign-in went through the Mac's login window, so what is left is loading the desktop.
    var afterLogin = false
        private set
    private var statsSeen = false
    private var unlockWaited = false
    private var loginDone = true
    private var desktopPicture = false // the first picture of this connection's desktop has been shown
    private var signingIn = false
    private var desktopReady = false
    private var desktopWaitPosted = false
    private var revealDelayMs = 0L
    // Where signing Windows in has got to, shown on the cover: 0 not signing in, 1 signing in,
    // 2 resizing the display, 3 opening the desktop.
    private val mutableSignInStep = MutableStateFlow(0)
    val signInStep = mutableSignInStep.asStateFlow()
    private var virtualAsked = 0 // display changes the computer has not answered yet
    private var revealed = false
    private val revealTask = Runnable {
        if (!closed.get() && mutableState.value is MacSessionState.Active) {
            revealed = true
            updateCoverAndDisplay()
        }
    }
    private var remoteDesktop = "default"
    private var initialDisplayApplied = false
    private var loginLitSeen = false
    private var loginAutoTyped = false
    private var rfbButtons = 0
    private var keptAccount = ""
    private var keptPassword: CharArray? = null
    private val clearPasswordTask = Runnable { clearKeptPassword() }
    private val unlockWaitTask = Runnable {
        if (!closed.get() && mutableState.value is MacSessionState.Active) {
            unlockWaited = true
            updateCoverAndDisplay()
        }
    }
    /** Unlocked, but the desktop never says it is ready: show it anyway. */
    private val desktopWaitTask = Runnable {
        if (!closed.get() && mutableState.value is MacSessionState.Active) {
            unlockWaited = true
            updateCoverAndDisplay()
        }
    }
    private val wakeGiveUpTask = Runnable {
        val st = mutableState.value
        if (!closed.get() && st is MacSessionState.LoginWindow && st.phase != MacLoginPhase.MANUAL) {
            mutableState.value = MacSessionState.LoginWindow(MacLoginPhase.MANUAL)
        }
    }
    private var wakeNudges = 0
    /** The Mac's display may be asleep: a pointer move and a modifier tap until the login window lights up. */
    private val wakeNudgeTask = object : Runnable {
        override fun run() {
            val st = mutableState.value
            if (closed.get() || st !is MacSessionState.LoginWindow || !MacLogin.nudge(st.phase, loginLitSeen, wakeNudges)) return
            client?.sendRfbPointer(0, if (wakeNudges % 2 == 0) 0.5f else 0.51f, 0.5f)
            client?.sendRfbTap(MacLogin.nudgeKey(wakeNudges))
            wakeNudges++
            main.postDelayed(this, MacLogin.WAKE_INTERVAL_MS)
        }
    }
    private val autoTypeGiveUpTask = Runnable {
        val st = mutableState.value
        if (!closed.get() && st is MacSessionState.LoginWindow && st.phase == MacLoginPhase.TYPING) {
            mutableState.value = MacSessionState.LoginWindow(MacLoginPhase.MANUAL)
        }
    }
    private var pendingAutoTypeTask: Runnable? = null
    private var pendingReconnectTask: Runnable? = null
    // Bringing a dropped session back: until when, or 0. In the background it waits for the return.
    private var reconnectUntil = 0L
    private var reconnectOnReturn = false
    /** Windows only, as on the computer: signs in again after a drop. Gone with the session. */
    private var reconnectPassword: CharArray? = null

    private val decoder = MacVideoDecoder(
        preferHardware = preferHardware,
        onVideoSize = { w, h ->
            lastDecodedSize = w to h
            main.post {
                if (closed.get()) return@post
                mutableVideoSize.value = w to h
                if (signingIn) updateCoverAndDisplay()
                val expected = awaitingVirtualAspect
                if (expected != null && matchesRequestedSize(w, h, expected.first, expected.second)) {
                    awaitingVirtualAspect = null
                    main.removeCallbacks(virtualSettleFallback)
                    mutableFirstFrame.value = true
                }
            }
        },
        onFirstFrame = {
            main.post {
                if (closed.get()) return@post
                val expected = awaitingVirtualAspect
                val cur = lastDecodedSize
                if (expected == null || (cur.first > 0 && matchesRequestedSize(cur.first, cur.second, expected.first, expected.second))) {
                    awaitingVirtualAspect = null
                    main.removeCallbacks(virtualSettleFallback)
                    mutableFirstFrame.value = true
                }
            }
        },
        onDecoderInfo = { name, hw ->
            main.post {
                if (!closed.get()) {
                    mutableDecoderHardware.value = hw
                    val label = formatCodecLabel(mutableActiveVideoCodec.value)
                    mutableDecoderInfo.value = if (hw) "$label HW ($name)" else "$label SW ($name)"
                }
            }
        },
        onNeedKeyframe = {
            client?.requestKeyframeThrottled()
        },
        onVideoReady = { generation, codec, acceleration, firstFrameMs ->
            if (videoProtocol == MacProtocol.VIDEO_PROTOCOL_V2) {
                client?.sendVideoReady(generation, codec, acceleration, firstFrameMs)
                main.post {
                    if (closed.get() || desktopPicture || mutableState.value !is MacSessionState.Active) return@post
                    desktopPicture = true
                    if (signingIn) updateCoverAndDisplay()
                }
            }
        },
        onVideoFallback = { generation, failedCodec, reason, retryable ->
            if (videoProtocol == MacProtocol.VIDEO_PROTOCOL_V2) {
                client?.sendVideoFallback(generation, failedCodec, reason, retryable)
            }
        },
    )

    fun start(account: String, password: String) {
        keptAccount = account
        clearKeptPassword()
        keptPassword = password.toCharArray()
        if (windows) reconnectPassword = password.toCharArray()
        connectAttempt(account, password.toCharArray())
        worker.scheduleWithFixedDelay({
            if (closed.get()) return@scheduleWithFixedDelay
            val auth = verifyAuthority()
            if (auth < 0) {
                main.post { if (!closed.get()) close(MacSessionState.Failed("identity_changed")) }
            }
        }, 2, 2, TimeUnit.SECONDS)
        worker.scheduleWithFixedDelay({
            if (closed.get() || !foreground || videoProtocol != MacProtocol.VIDEO_PROTOCOL_V2) return@scheduleWithFixedDelay
            val snap = decoder.drainFeedbackSnapshot() ?: return@scheduleWithFixedDelay
            client?.sendVideoFeedback(
                generation = snap.generation,
                intervalMs = snap.intervalMs,
                receivedFrames = snap.receivedFrames,
                decodedFrames = snap.decodedFrames,
                renderedFrames = snap.renderedFrames,
                decodeP95Us = 0,
                queueDepth = 0,
                droppedFrames = snap.droppedFrames,
            )
        }, 1, 1, TimeUnit.SECONDS)
    }

    private fun connectAttempt(account: String, passwordChars: CharArray, verify: Boolean = true) {
        if (closed.get()) {
            passwordChars.fill('\u0000')
            return
        }
        statsSeen = false
        unlockWaited = false
        initialDisplayApplied = false
        streamCapFps = 0
        heldKeys.clear()
        mutableDisplayNotice.value = null
        val next = MacClient(
            localOverlay = local,
            remoteOverlay = host,
            port = port,
            clientName = clientName,
            audioWanted = audioWanted,
            filesWanted = filesWanted,
            displaySize = if (windows) displayRequest() else null,
            listener = object : MacClient.Listener {
                override fun onReady(info: MacProtocol.ReadyInfo) {
                    main.post {
                        if (closed.get()) return@post
                        busyRetries = 0
                        handedOver = false
                        val resumedMac = reconnectUntil != 0L && !windows
                        reconnectUntil = 0L
                        mutableStalled.value = false
                        mutableExposed.value = ""
                        cancelLoginTimers()
                        mutableLoginPicture.value = null
                        mutableLoginLit.value = false
                        connectedAt = SystemClock.elapsedRealtime()
                        mutableDisplays.value = info.displays
                        mutableVirtualOk.value = info.virtualOk
                        mutableClipboardOk.value = info.clipboardOk
                        mutableFilesOk.value = filesWanted && info.filesOk
                        mutableClipImageOk.value = windows && info.clipboardImageOk
                        if (audioWanted && !info.audioOk) {
                            mutableAudioNotice.value = "oldMac"
                        } else if (!audioWanted) {
                            mutableAudioNotice.value = null
                        }
                        mutableDisplayId.value = info.displays.firstOrNull { it.main }?.id
                            ?: info.displays.firstOrNull()?.id ?: 0L
                        lastPhysical = null
                        if (screenChoiceFor != mutableDisplayId.value) mutableScreenChoice.value = ScreenChoice()
                        mutableLocked.value = false
                        statsSeen = false
                        loginDone = true
                        lidReports = 0
                        mutableLidClosed.value = false
                        desktopPicture = false
                        unlockWaited = resumedMac // nothing is typed into its lock screen
                        initialDisplayApplied = false
                        // A password is typed into the lock screen, which stays covered.
                        signingIn = keptPassword?.isNotEmpty() == true || (!windows && afterLogin)
                        desktopReady = false
                        main.removeCallbacks(desktopWaitTask)
                        desktopWaitPosted = false
                        main.removeCallbacks(revealTask)
                        revealDelayMs = 0L
                        virtualAsked = 0
                        revealed = false
                        remoteDesktop = "default"
                        lastSentConfig = null
                        // Keep transition cover up until first stats confirms unlocked (or 15s wait expires),
                        // matching desktop session.ts `cover`, and defer virtual display creation until unlocked
                        // so display reconfiguration never races with TypeUnlock on the lock screen.
                        mutableCover.value = true
                        videoProtocol = info.videoProtocol
                        mutableVideoProtocol.value = info.videoProtocol
                        hostVideoCodecs = info.videoCodecs.takeIf { it.isNotEmpty() }
                        mutableActiveVideoCodec.value = "h264"
                        mutableState.value = MacSessionState.Active
                        main.removeCallbacks(clearPasswordTask)
                        main.postDelayed(clearPasswordTask, 20_000L)
                        main.removeCallbacks(unlockWaitTask)
                        // Signing Windows in takes longer than unlocking a Mac.
                        main.postDelayed(unlockWaitTask, if (windows) 30_000L else 15_000L)
                        if (videoProtocol == MacProtocol.VIDEO_PROTOCOL_V2) {
                            // V2 handshake: send probed capabilities and wait for TypeVideoConfig + keyframe
                            // instead of prematurely requesting a legacy keyframe.
                            sendVideoCapabilitiesAsync(mutableVideoPreference.value)
                        } else {
                            client?.requestKeyframeThrottled()
                        }
                    }
                }

                override fun onLoginWindowReady(width: Int, height: Int) {
                    main.post {
                        if (closed.get()) return@post
                        // If we just handed over within 8s, the Mac is still settling into the desktop.
                        if (handedOver && SystemClock.elapsedRealtime() - handoverSince < 8_000L) {
                            scheduleHandoverReconnect()
                            return@post
                        }
                        handedOver = false
                        loginLitSeen = false
                        mutableLoginLit.value = false
                        loginAutoTyped = false
                        rfbButtons = 0
                        mutableVideoSize.value = width to height
                        mutableState.value = MacSessionState.LoginWindow(MacLoginPhase.WAKING)
                        main.removeCallbacks(wakeGiveUpTask)
                        main.postDelayed(wakeGiveUpTask, 25_000L)
                        main.removeCallbacks(wakeNudgeTask)
                        wakeNudges = 0
                        main.postDelayed(wakeNudgeTask, MacLogin.WAKE_INTERVAL_MS)
                    }
                }

                override fun onLoginWindowDuringHandover() {
                    main.post {
                        if (closed.get()) return@post
                        if (reconnectUntil != 0L) {
                            close(MacSessionState.Failed("disconnected"))
                            return@post
                        }
                        if (handedOver && SystemClock.elapsedRealtime() - handoverSince < 8_000L) {
                            scheduleHandoverReconnect()
                        } else {
                            handedOver = false
                            close(MacSessionState.Failed("login_handover"))
                        }
                    }
                }

                override fun onLoginPicture(bitmap: Bitmap, remoteWidth: Int, remoteHeight: Int, lit: Boolean) {
                    main.post {
                        if (closed.get()) {
                            bitmap.recycle()
                            return@post
                        }
                        mutableLoginPicture.value = bitmap
                        if (remoteWidth > 0 && remoteHeight > 0 && mutableVideoSize.value != (remoteWidth to remoteHeight)) {
                            mutableVideoSize.value = remoteWidth to remoteHeight
                        }
                        if (lit && !loginLitSeen) {
                            loginLitSeen = true
                            mutableLoginLit.value = true
                            tryAutoTypeLoginPassword()
                        }
                    }
                }

                override fun onLoginHandover() {
                    main.post {
                        if (closed.get()) return@post
                        scheduleHandoverReconnect()
                    }
                }

                override fun onDisplays(displays: List<MacProtocol.Display>, virtualOk: Boolean) {
                    main.post {
                        if (closed.get()) return@post
                        mutableDisplays.value = displays
                        mutableVirtualOk.value = virtualOk
                        if (virtualAsked > 0) {
                            virtualAsked--
                            updateCoverAndDisplay()
                        }
                        if (displays.none { it.id == mutableDisplayId.value }) {
                            showDisplay(displays.firstOrNull { it.main }?.id ?: displays.firstOrNull()?.id ?: 0L)
                        }
                    }
                }

                override fun onStalled(stalled: Boolean) {
                    main.post { if (!closed.get() && mutableState.value is MacSessionState.Active) mutableStalled.value = stalled }
                }

                override fun onError(code: String) {
                    if (code == "display_mode_failed") main.post { if (!closed.get()) onScreenRefused() }
                }

                override fun onDisplayNotice(notice: DisplayNotice?) {
                    main.post {
                        if (!closed.get() && windows) mutableDisplayNotice.value = notice
                    }
                }

                override fun onVideoConfig(config: MacProtocol.VideoConfigInfo) {
                    if (closed.get() || videoProtocol != MacProtocol.VIDEO_PROTOCOL_V2) return
                    val codecChanged = mutableActiveVideoCodec.value != config.codec
                    mutableActiveVideoCodec.value = config.codec
                    streamCapFps = config.fps
                    decoder.applyConfig(config)
                    if (codecChanged) {
                        main.post {
                            if (!closed.get() && initialDisplayApplied) sendCaptureConfigLocked()
                        }
                    }
                }

                override fun onVideo(packet: MacProtocol.VideoPacket) {
                    if (closed.get() || !foreground) return
                    if (videoProtocol == MacProtocol.VIDEO_PROTOCOL_V2 && packet.generation == 0L) return
                    if (videoProtocol != MacProtocol.VIDEO_PROTOCOL_V2 && packet.generation != 0L) return
                    receivedFrames.incrementAndGet()
                    receivedBytes.addAndGet(packet.annexB.size.toLong())
                    if (packet.displayId != 0L && mutableDisplayId.value != packet.displayId) {
                        main.post {
                            if (!closed.get()) showDisplay(packet.displayId)
                        }
                    }
                    decoder.decode(packet)
                }

                override fun onAudio(packet: MacProtocol.AudioPacket) {
                    if (!audioWanted || closed.get() || !foreground) return
                    audioPlayer.push(packet)
                }

                override fun onAudioState(state: MacProtocol.AudioStateInfo) {
                    if (!audioWanted) return
                    main.post {
                        if (closed.get()) return@post
                        if (state.state == "on") {
                            val ok = audioPlayer.configure(state.configHex, state.sampleRate, state.channels)
                            mutableAudioNotice.value = when {
                                !ok -> "noDecoder"
                                !state.localMuted -> "notMuted"
                                else -> null
                            }
                        } else {
                            audioPlayer.stop()
                            mutableAudioNotice.value = if (state.state == "unsupported") "unsupported" else "failed"
                        }
                    }
                }

                override fun onMacClipboard(text: String) {
                    main.post {
                        if (closed.get()) return@post
                        val normalized = MacProtocol.toMacText(text)
                        if (normalized.isEmpty()) return@post
                        lastClip = normalized
                        mutableRemoteClipboard.value = (++clipSeq) to normalized
                    }
                }

                override fun onFileRead(req: MacProtocol.FileReadRequest) {
                    if (!closed.get()) fileSender.onFileRead(req)
                }

                override fun onFileState(state: MacProtocol.FileStateInfo) {
                    if (!closed.get()) fileSender.onFileState(state)
                }

                override fun onUserState(desktop: String?, locked: Boolean, userReady: Boolean) {
                    if (windows) main.post {
                        if (!closed.get()) {
                            desktopReady = userReady
                            onDesktop(desktop, locked)
                        }
                    }
                }

                override fun onFocus(editing: Boolean, tapSeq: Long) {
                    main.post { if (!closed.get()) onImeFocus(editing && !mutableLocked.value, tapSeq) }
                }

                override fun onStats(locked: Boolean, editing: Boolean, tapSeq: Long, desktop: String?, loginDone: Boolean, lidClosed: Boolean, exposed: String?) {
                    main.post {
                        if (closed.get()) return@post
                        statsSeen = true
                        if (windows && exposed != null) mutableExposed.value = exposed
                        this@MacSession.loginDone = loginDone
                        lidReports = MacLogin.lidReports(lidReports, lidClosed && !windows)
                        mutableLidClosed.value = lidReports >= MacLogin.LID_REPORTS
                        if (mutableLidClosed.value) unlockWaited = true
                        if (windows) {
                            onDesktop(desktop, locked)
                        } else {
                            mutableLocked.value = locked
                        }
                        // Windows says where the focus is in its own frame (onFocus), not in the statistics.
                        if (!windows) onImeFocus(editing && !locked, tapSeq)
                        val pw = keptPassword
                        // A Windows lock screen is the winlogon desktop, or the lock screen over the person's own.
                        val asks = if (windows) locked || remoteDesktop == "winlogon" else locked && !lidClosed
                        if (asks && pw != null && mutableState.value is MacSessionState.Active) {
                            keptPassword = null
                            main.removeCallbacks(clearPasswordTask)
                            client?.sendUnlock(pw)
                            pw.fill('\u0000')
                        } else if (windows && remoteDesktop == "default") {
                            // Already at the desktop: the password is not kept for a later lock.
                            keptPassword?.fill('\u0000')
                            keptPassword = null
                        }
                        updateCoverAndDisplay()
                    }
                }

                override fun onUnlockResult(ok: Boolean, reason: String) {
                    main.post {
                        if (closed.get()) return@post
                        mutableUnlockNotice.value = MacUnlockNotice(ok, reason)
                        // "not-locked" means there is no lock screen to show.
                        if (!ok && reason != "not-locked" && mutableCover.value) {
                            unlockWaited = true
                            updateCoverAndDisplay()
                        }
                    }
                }

                override fun onBusy() {
                    main.post {
                        if (closed.get()) return@post
                        if (reconnectUntil != 0L && reconnectLater()) return@post
                        val pw = keptPassword
                        if (busyRetries < 5 && (handedOver || pw != null)) {
                            busyRetries++
                            val retryVerify = !handedOver
                            val retryPw = if (retryVerify && pw != null) pw.copyOf() else CharArray(0)
                            if (handedOver) mutableState.value = MacSessionState.Handover
                            main.postDelayed({
                                if (!closed.get()) connectAttempt(keptAccount, retryPw, verify = retryVerify)
                                else retryPw.fill('\u0000')
                            }, 1_200L)
                        } else {
                            close(MacSessionState.Failed("busy"))
                        }
                    }
                }

                override fun onReject(code: String, reason: String) {
                    main.post {
                        if (closed.get()) return@post
                        if (code == "login_in_progress") {
                            scheduleHandoverReconnect()
                            return@post
                        }
                        // A computer just back up may refuse at first; a wrong password stays wrong.
                        val final = code == "login_failed" || code == "rate_limited"
                        if (windows && !final && reconnectUntil != 0L && reconnectLater()) return@post
                        close(MacSessionState.Failed(code, reason))
                    }
                }

                override fun onEnded(reason: String) {
                    main.post {
                        if (closed.get()) return@post
                        if (RemotePolicy.interrupted(reason, windows) && reconnectLater()) return@post
                        close(MacSessionState.Ended(reason))
                    }
                }

                override fun onFailed(code: String, reason: String) {
                    main.post {
                        if (closed.get()) return@post
                        if (RemotePolicy.retriable(code, reconnectUntil != 0L) && reconnectLater()) return@post
                        close(MacSessionState.Failed(code, reason))
                    }
                }
            },
        )
        client = next
        next.start(account, passwordChars, verify = verify)
        passwordChars.fill('\u0000')
    }

    /** After a drop nobody asked for. False when there is nothing to bring back, or time is up. */
    private fun reconnectLater(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (reconnectUntil == 0L) {
            if (mutableState.value !is MacSessionState.Active) return false
            reconnectUntil = now + RemotePolicy.RECONNECT_GIVE_UP_MS
        } else if (now >= reconnectUntil && foreground) {
            reconnectUntil = 0L
            return false
        }
        client?.close()
        client = null
        cancelLoginTimers()
        pendingVirtualTask?.let { main.removeCallbacks(it) }
        pendingVirtualTask = null
        for (task in listOf(virtualSettleFallback, clearPasswordTask, desktopWaitTask, revealTask, unlockWaitTask, resumePictureTask)) {
            main.removeCallbacks(task)
        }
        awaitingVirtualAspect = null
        lastVirtual = null
        lastDecodedSize = 0 to 0
        fileSender.cancelActive()
        audioPlayer.stop()
        decoder.reset()
        clearKeptPassword()
        afterLogin = false
        signingIn = false
        mutableSignInStep.value = 0
        mutableCover.value = false
        mutableFirstFrame.value = false
        mutableStalled.value = false
        mutableState.value = MacSessionState.Reconnecting
        if (!foreground) {
            reconnectOnReturn = true
            return true
        }
        val task = Runnable {
            pendingReconnectTask = null
            if (foreground) reconnectNow() else reconnectOnReturn = true
        }
        pendingReconnectTask = task
        main.postDelayed(task, RemotePolicy.RECONNECT_GAP_MS)
        return true
    }

    private fun reconnectNow() {
        if (closed.get()) return
        val pw = reconnectPassword?.copyOf() ?: CharArray(0)
        clearKeptPassword()
        if (pw.isNotEmpty()) keptPassword = pw.copyOf()
        connectAttempt(keptAccount, pw, verify = pw.isNotEmpty())
    }

    /** Another display is on screen: what was chosen was for the one before, which goes back to how it was. */
    private fun showDisplay(id: Long) {
        if (mutableDisplayId.value == id) return
        mutableDisplayId.value = id
        lastPhysical?.takeIf { it.id != id }?.let {
            if (it.w > 0 || it.scale > 0) client?.sendRawEncoded(MacProtocol.physicalDisplayFrame(PhysicalRequest(it.id, 0, 0, 0)))
            lastPhysical = null
        }
        mutableScreenChoice.value = ScreenChoice()
    }

    /** The resolution and scale of the computer's own screen; both are put back at the end. */
    fun setScreen(choice: ScreenChoice) {
        main.post {
            if (closed.get() || mutableVirtualOk.value || mutableState.value !is MacSessionState.Active) return@post
            sizeBefore = mutableScreenChoice.value.size
            mutableScreenChoice.value = choice
            screenChoiceFor = mutableDisplayId.value
            mutableScreenFailed.value = false
            sendScreenChoice()
        }
    }

    private fun sendScreenChoice() {
        if (!windows || mutableVirtualOk.value) return
        val req = RemotePolicy.physicalRequest(lastPhysical, mutableDisplayId.value, mutableScreenChoice.value) ?: return
        lastPhysical = req
        client?.sendRawEncoded(MacProtocol.physicalDisplayFrame(req))
    }

    // The screen kept the resolution it had, so that is what is shown as chosen.
    private fun onScreenRefused() {
        mutableScreenFailed.value = true
        mutableScreenChoice.value = mutableScreenChoice.value.copy(size = sizeBefore)
        lastPhysical = lastPhysical?.copy(w = sizeBefore?.first ?: 0, h = sizeBefore?.second ?: 0)
    }

    private fun onImeFocus(editing: Boolean, tapSeq: Long) {
        val prev = mutableImeFocus.value
        if (prev.editing != editing || prev.tapSeq != tapSeq) {
            mutableImeFocus.value = MacImeFocus(editing = editing, tapSeq = tapSeq, eventSeq = ++imeFocusSeq)
        }
    }

    /** Windows says locked in two ways: the flag, and a desktop other than the person's ("default"). */
    private fun onDesktop(desktop: String?, locked: Boolean) {
        if (desktop != null) remoteDesktop = desktop
        mutableLocked.value = locked || remoteDesktop != "default"
        updateCoverAndDisplay()
    }

    // The display change that was asked for is not on screen yet. The computer's display list
    // alone does not say so: it also sends one when its agent starts over after the unlock.
    private fun resizing(): Boolean {
        if (virtualAsked > 0 || pendingVirtualTask != null) return true
        val asked = lastVirtual ?: return false
        val (w, h) = lastDecodedSize
        return w > 0 && !matchesRequestedSize(w, h, asked.w, asked.h)
    }

    private fun updateCoverAndDisplay() {
        val active = mutableState.value is MacSessionState.Active
        // Signing Windows in: unlocked is not enough, the desktop has to be up too. With nothing to
        // type the screen is shown as it is, lock screen included.
        val up = !mutableLocked.value && (!windows || !signingIn || desktopReady)
        if (active && statsSeen && (up || unlockWaited || (windows && !signingIn)) && !initialDisplayApplied) {
            initialDisplayApplied = true
            main.removeCallbacks(unlockWaitTask)
            sendCaptureConfigLocked(force = true)
            applyDisplayTargetLocked(immediate = true, hideUntilSettled = mutableVirtualOk.value)
            sendScreenChoice()
        }
        // V1 does not say when a picture is shown, so only v2 waits for it.
        val ready = up && (windows || MacLogin.desktopReady(
            afterLogin, loginDone, desktopPicture || videoProtocol != MacProtocol.VIDEO_PROTOCOL_V2))
        // Changing the display size takes Windows several seconds, with no new picture meanwhile:
        // the last one is the lock screen. Stay covered until the computer answers, then give the
        // fading lock screen time to leave.
        if (!ready && revealDelayMs != 0L) {
            main.removeCallbacks(revealTask)
            revealDelayMs = 0L
            revealed = false
        }
        if (signingIn && active && statsSeen && ready && !revealed) {
            main.removeCallbacks(desktopWaitTask)
            val delay = if (resizing()) 15_000L else if (windows) 2_000L else 1_000L
            if (revealDelayMs != delay) {
                revealDelayMs = delay
                main.removeCallbacks(revealTask)
                main.postDelayed(revealTask, delay)
            }
        }
        val settled = active && statsSeen &&
            (unlockWaited || (up && (!signingIn || revealed)) || (windows && !signingIn))
        if (signingIn && active && !settled && !up && !mutableLocked.value && !desktopWaitPosted) {
            desktopWaitPosted = true
            main.postDelayed(desktopWaitTask, 6_000L)
        }
        mutableSignInStep.value = when {
            !signingIn || !active -> 0
            !up || (!windows && !statsSeen) -> 1
            resizing() -> 2
            else -> 3
        }
        mutableCover.value = active && !settled
        // The cover is for signing in only. A lock later on is shown as it is: nothing types
        // the password again, and the person has to see the screen to do it.
        if (signingIn && active && settled) {
            signingIn = false
            mutableSignInStep.value = 0
        }
    }

    private fun computeTargetResolution(): Pair<Int, Int>? {
        val raw = when (quality) {
            RdpQuality.ADAPTIVE -> if (viewportWidth >= 320 && viewportHeight >= 200) viewportWidth to viewportHeight else null
            RdpQuality.ECONOMY, RdpQuality.BALANCED, RdpQuality.DETAIL -> {
                val portrait = viewportHeight > viewportWidth && viewportWidth > 0
                if (portrait) quality.height to quality.width else quality.width to quality.height
            }
        } ?: return null
        if (windows && quality == RdpQuality.ADAPTIVE) phoneSize(raw.first, raw.second)?.let { return it }
        val w = (raw.first / 2 * 2).coerceIn(320, 4096)
        val h = (raw.second / 2 * 2).coerceIn(if (windows) 320 else 200, 4096)
        return w to h
    }

    // A phone-shaped window asks for 1080 on the short edge and a multiple of 8 on the long one.
    // The host plugs the virtual display in again when it does not list that size.
    private fun phoneSize(width: Int, height: Int): Pair<Int, Int>? {
        val long = max(width, height)
        val short = minOf(width, height)
        if (short <= 0 || long * 10 < short * 20 || long * 10 > short * 25) return null
        val edge = (long * 1080 / short / 8 * 8).coerceIn(2160, 2640)
        return if (width >= height) edge to 1080 else 1080 to edge
    }

    private fun computeTargetScale(w: Int, h: Int): Int {
        if (scaleOption.percent in 100..500) {
            return scaleOption.percent.coerceIn(100, 200)
        }
        // Align AUTO scale with Windows RdpScale while respecting Mac's 960x540 pt HiDPI floor:
        // 540p & 720p use 100% so their logical desktop sizes (960x540 vs 1280x720) remain distinct;
        // 1080p & Adaptive use HiDPI 125-150% only when points stay >= 960x540.
        val preferred = when (quality) {
            RdpQuality.ECONOMY, RdpQuality.BALANCED -> 100
            RdpQuality.DETAIL -> if (displayDensity >= 2.25f) 150 else 125
            RdpQuality.ADAPTIVE -> if (displayDensity >= 2.25f) 150 else if (displayDensity >= 1.75f) 125 else 100
        }
        return listOf(150, 125, 100).firstOrNull { pct ->
            pct <= preferred && (pct == 100 || (w * 100 >= 960 * pct && h * 100 >= 540 * pct))
        } ?: 100
    }

    private fun displayRequest(): VirtualRequest? {
        val (w, h) = computeTargetResolution() ?: return null
        return VirtualRequest(w, h, computeTargetScale(w, h), if (windows) targetFps else 0)
    }

    private fun applyDisplayTargetLocked(immediate: Boolean, hideUntilSettled: Boolean = false) {
        if (closed.get() || mutableState.value !is MacSessionState.Active) return
        val req = displayRequest() ?: return

        if (mutableVirtualOk.value) {
            // First: a size that only showed for a moment must not be sent once the old one is back.
            pendingVirtualTask?.let { main.removeCallbacks(it) }
            pendingVirtualTask = null
            if (RemotePolicy.sameDisplay(lastVirtual, req, quality == RdpQuality.ADAPTIVE, windows)) return

            val sendNow = Runnable {
                pendingVirtualTask = null
                if (closed.get() || mutableState.value !is MacSessionState.Active) return@Runnable
                lastVirtual = req
                sentViewport = viewportWidth to viewportHeight
                if (hideUntilSettled) {
                    awaitingVirtualAspect = req.w to req.h
                    main.removeCallbacks(virtualSettleFallback)
                    main.postDelayed(virtualSettleFallback, 2_500L)
                }
                virtualAsked++
                client?.sendRawEncoded(MacProtocol.virtualDisplayFrame(req.w, req.h, req.scale))
                client?.requestKeyframeThrottled()
            }
            if (immediate || lastVirtual == null) {
                sendNow.run()
            } else {
                pendingVirtualTask = sendNow
                main.postDelayed(sendNow, 600L)
            }
        } else {
            sendCaptureConfigLocked()
        }
    }

    private fun resolveBitrateBps(): Int {
        val base = when (quality) {
            RdpQuality.ECONOMY -> when {
                targetFps >= 120 -> 6_000_000
                targetFps >= 60 -> 4_000_000
                else -> 3_000_000
            }
            RdpQuality.BALANCED -> when {
                targetFps >= 120 -> 10_000_000
                targetFps >= 60 -> 6_000_000
                else -> 4_000_000
            }
            RdpQuality.DETAIL, RdpQuality.ADAPTIVE -> when {
                targetFps >= 120 -> 20_000_000
                targetFps >= 60 -> 12_000_000
                else -> 6_000_000
            }
        }
        val factor = when (mutableActiveVideoCodec.value) {
            "hevc" -> 0.7
            "av1" -> 0.55
            else -> 1.0
        }
        return ((base * factor + 50_000.0) / 100_000.0).toInt().coerceAtLeast(2) * 100_000
    }

    private fun sendCaptureConfigLocked(force: Boolean = false) {
        if (closed.get() || mutableState.value !is MacSessionState.Active) return
        val maxEdge = if (mutableVirtualOk.value) {
            0
        } else {
            computeTargetResolution()?.let { max(it.first, it.second).coerceIn(640, 4096) } ?: 0
        }
        val req = CaptureConfigRequest(targetFps, if (foreground) resolveBitrateBps() else RemotePolicy.BACKGROUND_BITRATE, maxEdge)
        if (!force && req == lastSentConfig) return
        lastSentConfig = req
        val body = JSONObject()
            .put("fps", req.fps)
            .put("bitrate", req.bitrate)
        if (req.maxEdge > 0) body.put("max_edge", req.maxEdge)
        client?.sendRawEncoded(MacProtocol.encodeJsonFrame(MacProtocol.TYPE_CONFIG, body))
        // In the background it would only be thrown away, and hold back the request made on return.
        if (foreground) client?.requestKeyframeThrottled()
    }

    fun viewport(width: Int, height: Int) {
        if (width < 320 || height < 200) return
        main.post {
            if (closed.get()) return@post
            viewportWidth = width
            viewportHeight = height
            if (quality == RdpQuality.ADAPTIVE && initialDisplayApplied) {
                applyDisplayTargetLocked(immediate = false)
            }
        }
    }

    /** The window is not at its real size now (keyboard, system bars, another app): forget a size still waiting to be sent. */
    fun holdViewport() {
        main.post { if (!closed.get()) dropPendingViewport() }
    }

    private fun dropPendingViewport() {
        val task = pendingVirtualTask ?: return
        main.removeCallbacks(task)
        pendingVirtualTask = null
        sentViewport?.let { (w, h) -> viewportWidth = w; viewportHeight = h }
        if (signingIn) updateCoverAndDisplay()
    }

    fun setDisplayMode(nextQuality: RdpQuality, nextScale: RdpScale) {
        main.post {
            if (closed.get()) return@post
            quality = nextQuality
            mutableQuality.value = nextQuality
            scaleOption = nextScale
            if (initialDisplayApplied) sendCaptureConfigLocked()
            applyDisplayTargetLocked(immediate = true)
        }
    }

    fun setFps(nextFps: Int) {
        main.post {
            if (closed.get()) return@post
            targetFps = sanitizeFps(nextFps)
            if (initialDisplayApplied) {
                sendCaptureConfigLocked()
                if (windows && mutableVirtualOk.value) applyDisplayTargetLocked(immediate = true)
            }
        }
    }

    fun checkVideoCodecSupport(pref: String): MacCodecSwitchResult {
        val clean = sanitizeVideoPreference(pref)
        if (clean == "auto") {
            return if (videoProtocol == MacProtocol.VIDEO_PROTOCOL_V2) MacCodecSwitchResult.OK else MacCodecSwitchResult.UNSUPPORTED_V1
        }
        if (videoProtocol != MacProtocol.VIDEO_PROTOCOL_V2) {
            return if (clean == "h264") MacCodecSwitchResult.OK else MacCodecSwitchResult.UNSUPPORTED_V1
        }
        val ctl = controllerVideoCodecs
        val host = hostVideoCodecs
        val ctlOk = ctl == null || clean in ctl
        val hostOk = host == null || clean in host
        return when {
            !ctlOk && !hostOk -> MacCodecSwitchResult.UNSUPPORTED_BOTH
            !ctlOk -> MacCodecSwitchResult.UNSUPPORTED_CONTROLLER
            !hostOk -> MacCodecSwitchResult.UNSUPPORTED_HOST
            else -> MacCodecSwitchResult.OK
        }
    }

    fun setVideoPreference(pref: String): MacCodecSwitchResult {
        val clean = sanitizeVideoPreference(pref)
        val result = checkVideoCodecSupport(clean)
        if (result != MacCodecSwitchResult.OK) return result
        mutableVideoPreference.value = clean
        if (!closed.get() && videoProtocol == MacProtocol.VIDEO_PROTOCOL_V2) {
            sendVideoCapabilitiesAsync(clean)
        }
        return MacCodecSwitchResult.OK
    }

    private fun sendVideoCapabilitiesAsync(preference: String) {
        worker.execute {
            if (closed.get()) return@execute
            val caps = MacVideoDecoder.probeCapabilitiesJson(preference)
            val decArr = caps.optJSONArray("decoders")
            if (decArr != null) {
                controllerVideoCodecs = buildList {
                    for (i in 0 until decArr.length()) {
                        val c = decArr.optJSONObject(i)?.optString("codec", "") ?: ""
                        if (c.isNotEmpty()) add(c)
                    }
                }
            }
            client?.sendVideoCapabilities(caps)
        }
    }

    fun selectDisplay(displayId: Long) {
        main.post {
            if (closed.get()) return@post
            showDisplay(displayId)
            val frame = MacProtocol.encodeJsonFrame(MacProtocol.TYPE_SELECT_DISPLAY, JSONObject().put("id", displayId))
            client?.sendRawEncoded(frame)
            client?.requestKeyframeThrottled()
        }
    }

    fun statsSnapshot(): MacStatsSnapshot {
        val now = SystemClock.elapsedRealtime()
        val (w, h) = mutableVideoSize.value
        return MacStatsSnapshot(
            width = w,
            height = h,
            frames = receivedFrames.get(),
            bytes = receivedBytes.get(),
            connectedMs = if (connectedAt > 0L) now - connectedAt else 0L,
            atMs = now,
            capFps = streamCapFps,
        )
    }

    fun setSurface(surface: Surface?) {
        decoder.setSurface(surface)
    }

    private fun tryAutoTypeLoginPassword() {
        val st = mutableState.value
        if (closed.get() || loginAutoTyped || st !is MacSessionState.LoginWindow || st.phase != MacLoginPhase.WAKING) return
        val pw = keptPassword
        val pwStr = pw?.let { String(it) }.orEmpty()
        if (!MacRfbClient.isTypableAscii(pwStr)) {
            mutableState.value = MacSessionState.LoginWindow(MacLoginPhase.MANUAL)
            return
        }
        loginAutoTyped = true
        mutableState.value = MacSessionState.LoginWindow(MacLoginPhase.TYPING)
        // Wake password field with a harmless Shift tap, then wait 2.5s before typing (matches desktop session.ts).
        client?.sendRfbTap(MacRfbClient.KEY_SHIFT_L)
        pendingAutoTypeTask?.let { main.removeCallbacks(it) }
        val task = Runnable {
            pendingAutoTypeTask = null
            if (closed.get() || mutableState.value !is MacSessionState.LoginWindow) return@Runnable
            val latest = keptPassword?.let { String(it) }.orEmpty()
            if (MacRfbClient.isTypableAscii(latest)) {
                client?.sendRfbText(latest, pressReturn = true)
                main.removeCallbacks(autoTypeGiveUpTask)
                main.postDelayed(autoTypeGiveUpTask, 12_000L)
            } else {
                mutableState.value = MacSessionState.LoginWindow(MacLoginPhase.MANUAL)
            }
        }
        pendingAutoTypeTask = task
        main.postDelayed(task, 2_500L)
    }

    private fun scheduleHandoverReconnect() {
        cancelLoginTimers()
        reconnectUntil = 0L
        client?.close()
        client = null
        val now = SystemClock.elapsedRealtime()
        if (!handedOver) {
            handedOver = true
            handoverSince = now
        }
        if (now - handoverSince > 120_000L) {
            handedOver = false
            close(MacSessionState.Failed("handover_timeout"))
            return
        }
        afterLogin = true
        mutableState.value = MacSessionState.Handover
        pendingReconnectTask?.let { main.removeCallbacks(it) }
        val task = Runnable {
            pendingReconnectTask = null
            // Handover reconnect sends verify=false (matches desktop session.ts `this.connect()`):
            // password was already verified on the initial connection and kept only for post-login lock screen.
            if (!closed.get()) connectAttempt(keptAccount, CharArray(0), verify = false)
        }
        pendingReconnectTask = task
        main.postDelayed(task, 1_500L)
    }

    private fun cancelLoginTimers() {
        main.removeCallbacks(wakeGiveUpTask)
        main.removeCallbacks(wakeNudgeTask)
        main.removeCallbacks(autoTypeGiveUpTask)
        pendingAutoTypeTask?.let { main.removeCallbacks(it) }
        pendingAutoTypeTask = null
        pendingReconnectTask?.let { main.removeCallbacks(it) }
        pendingReconnectTask = null
    }

    fun takeOverLogin() {
        main.post {
            if (!closed.get() && mutableState.value is MacSessionState.LoginWindow) {
                cancelLoginTimers()
                mutableState.value = MacSessionState.LoginWindow(MacLoginPhase.MANUAL)
            }
        }
    }

    fun sendMove(nx: Float, ny: Float) {
        if (mutableState.value is MacSessionState.LoginWindow) {
            client?.sendRfbPointer(rfbButtons, nx, ny)
            return
        }
        val disp = mutableDisplayId.value
        client?.sendFrame(MacProtocol.TYPE_INPUT, MacProtocol.movePayload(disp, nx, ny))
    }

    fun sendButton(nx: Float, ny: Float, button: Int, down: Boolean, clicks: Int = 1) {
        if (mutableState.value is MacSessionState.LoginWindow) {
            val mask = when (button) {
                0 -> 1
                1 -> 4
                else -> 2
            }
            rfbButtons = if (down) (rfbButtons or mask) else (rfbButtons and mask.inv())
            client?.sendRfbPointer(rfbButtons, nx, ny)
            return
        }
        val disp = mutableDisplayId.value
        client?.sendFrame(MacProtocol.TYPE_INPUT, MacProtocol.buttonPayload(disp, nx, ny, button, down, clicks))
    }

    fun sendScroll(dx: Int, dy: Int, pixels: Boolean = true) {
        if (dx == 0 && dy == 0 || mutableState.value is MacSessionState.LoginWindow) return
        // The picture follows the finger. Windows' horizontal wheel runs the opposite way to a Mac's.
        client?.sendFrame(MacProtocol.TYPE_INPUT, MacProtocol.scrollPayload(if (windows) -dx else dx, dy, pixels))
    }

    fun sendKey(macKeyCode: Int, down: Boolean, flags: Long = 0L) {
        if (mutableState.value is MacSessionState.LoginWindow) {
            MacRfbClient.macKeyCodeToX11(macKeyCode)?.let { client?.sendRfbKey(it, down) }
            return
        }
        if (windows) {
            val usage = WinKeys.usage(macKeyCode) ?: return
            if (down) heldKeys.add(macKeyCode) else heldKeys.remove(macKeyCode)
            client?.sendFrame(MacProtocol.TYPE_INPUT, MacProtocol.keyHidPayload(usage, down))
            return
        }
        client?.sendFrame(MacProtocol.TYPE_INPUT, MacProtocol.keyPayload(macKeyCode, down, flags))
    }

    fun pressKey(macKeyCode: Int, flags: Long = 0L) {
        val own = if (windows) WinKeys.missingModifiers(flags, heldKeys.toSet()) else emptyList()
        own.forEach { sendKey(it, true, flags) }
        sendKey(macKeyCode, true, flags)
        sendKey(macKeyCode, false, flags)
        own.asReversed().forEach { sendKey(it, false, flags) }
    }

    /** Ctrl+Alt+Del, lock, the Windows key or Task Manager on a Windows computer. */
    fun systemAction(action: String) {
        if (!windows || mutableState.value !is MacSessionState.Active) return
        client?.sendRawEncoded(MacProtocol.encodeJsonFrame(MacProtocol.TYPE_SYSTEM_ACTION, JSONObject().put("action", action)))
    }

    fun sendText(text: String) {
        if (mutableState.value is MacSessionState.LoginWindow) {
            client?.sendRfbText(text, pressReturn = false)
            return
        }
        for (payload in MacProtocol.textPayloads(text)) {
            client?.sendFrame(MacProtocol.TYPE_INPUT, payload)
        }
    }

    fun sendUnlock(password: String) {
        mutableUnlockNotice.value = null
        val chars = password.toCharArray()
        try {
            client?.sendUnlock(chars)
        } finally {
            chars.fill('\u0000')
        }
    }

    fun clearUnlockNotice() {
        mutableUnlockNotice.value = null
    }

    fun clearAudioNotice() {
        mutableAudioNotice.value = null
    }

    /**
     * Offers the phone's clipboard text to the Mac (when the session is active, unlocked, and the Mac
     * supports clipboard sync). Deduplicates against the last sent/received text so it never bounces back.
     */
    fun offerClipboard(text: String): Boolean {
        if (closed.get() || mutableState.value !is MacSessionState.Active || !mutableClipboardOk.value || mutableLocked.value || mutableCover.value) {
            return false
        }
        val mac = MacProtocol.toMacText(text)
        if (mac.isEmpty() || mac == lastClip) return false
        if (mac.toByteArray(Charsets.UTF_8).size > MacProtocol.CLIPBOARD_LIMIT) return false
        if (client?.sendClipboard(mac) == true) {
            lastClip = mac
            return true
        }
        return false
    }

    /** Sends an image URI to the Mac clipboard as PNG and triggers ⌘V on the Mac. */
    fun pasteImage(resolver: ContentResolver, uri: Uri) {
        val accepted = if (windows) mutableClipImageOk.value else mutableFilesOk.value
        if (closed.get() || mutableState.value !is MacSessionState.Active || !accepted || mutableLocked.value || mutableCover.value) return
        if (windows) {
            // The computer takes the image off the wire before the paste, which follows it on the same stream.
            fileSender.pasteClipboardImage(resolver, uri) { main.postDelayed({ pressKey(9, shortcutFlag) }, 300L) }
        } else {
            fileSender.startPasteImage(resolver, uri)
        }
    }

    /** Sends a file URI to be saved directly into the Mac's ~/Downloads/Calabi folder. */
    fun sendFile(context: Context, uri: Uri, displayName: String, expectedSize: Long) {
        if (closed.get() || mutableState.value !is MacSessionState.Active || !mutableFilesOk.value || mutableLocked.value || mutableCover.value) return
        fileSender.startSendFile(context, uri, displayName, expectedSize)
    }

    fun cancelFileTransfer() {
        fileSender.cancelActive()
    }

    /**
     * The session is kept, as an office (RDP) one is. Pictures are not decoded meanwhile, so the
     * computer is asked for as little data as it can send.
     */
    fun background() {
        if (closed.get() || !foreground) return
        foreground = false
        decoder.setPaused(true)
        audioPlayer.setPaused(true)
        dropPendingViewport()
        main.removeCallbacks(resumePictureTask)
        if (initialDisplayApplied) sendCaptureConfigLocked()
    }

    // A still screen sends nothing on its own, so a request lost to throttling, or answered before
    // the surface was back, would leave the old picture up.
    private var resumeAsks = 0
    private val resumePictureTask = object : Runnable {
        override fun run() {
            if (closed.get() || !foreground || !decoder.awaitingKeyframe() || resumeAsks++ >= 10) return
            client?.requestKeyframeThrottled()
            main.postDelayed(this, 600L)
        }
    }

    fun foreground() {
        if (closed.get() || foreground) return
        foreground = true
        if (reconnectOnReturn) {
            reconnectOnReturn = false
            decoder.setPaused(false)
            audioPlayer.setPaused(false)
            reconnectUntil = SystemClock.elapsedRealtime() + RemotePolicy.RECONNECT_GIVE_UP_MS
            reconnectNow()
            return
        }
        if (initialDisplayApplied) sendCaptureConfigLocked()
        decoder.setPaused(false)
        audioPlayer.setPaused(false)
        resumeAsks = 0
        main.removeCallbacks(resumePictureTask)
        main.post(resumePictureTask)
        worker.execute {
            val auth = verifyAuthority()
            main.post {
                if (closed.get()) return@post
                if (auth < 0) close(MacSessionState.Failed("identity_changed"))
                else client?.requestKeyframeThrottled()
            }
        }
    }

    private fun verifyAuthority(): Int {
        if (closed.get()) return -1
        val res = CoreClient.callBlocking("POST", "$remoteApi/verify", JSONObject().put("token", ticket))
        return when {
            res.ok -> 1
            res.status == 503 && res.json().optString("reason") == "mesh_reconnecting" -> 0
            else -> -1
        }
    }

    private fun clearKeptPassword() {
        keptPassword?.fill('\u0000')
        keptPassword = null
    }

    fun close(terminalState: MacSessionState? = null) {
        if (!closed.compareAndSet(false, true)) return
        clearKeptPassword()
        reconnectPassword?.fill('\u0000')
        reconnectPassword = null
        cancelLoginTimers()
        pendingVirtualTask?.let { main.removeCallbacks(it) }
        pendingVirtualTask = null
        main.removeCallbacks(virtualSettleFallback)
        main.removeCallbacks(clearPasswordTask)
        main.removeCallbacks(desktopWaitTask)
        main.removeCallbacks(revealTask)
        main.removeCallbacks(unlockWaitTask)
        main.removeCallbacks(resumePictureTask)
        if (terminalState != null) {
            mutableState.value = terminalState
        }
        client?.close()
        client = null
        fileSender.close()
        audioPlayer.close()
        decoder.close()
        worker.shutdownNow()
        val tokenToClose = ticket
        Thread {
            runCatching { CoreClient.callBlocking("POST", "$remoteApi/close", JSONObject().put("token", tokenToClose)) }
        }.start()
    }

    companion object {
        val FPS_OPTIONS = listOf(30, 60, 120)
        val CODEC_OPTIONS = listOf("auto", "hevc", "h264", "av1")

        fun sanitizeFps(fps: Int): Int = if (fps in FPS_OPTIONS) fps else 60

        fun sanitizeVideoPreference(pref: String?): String = if (pref in CODEC_OPTIONS) pref!! else "auto"

        fun formatCodecLabel(codec: String): String = when (codec) {
            "hevc" -> "HEVC"
            "av1" -> "AV1"
            else -> "H.264"
        }

        private fun matchesRequestedSize(w: Int, h: Int, reqW: Int, reqH: Int): Boolean {
            if (w <= 0 || h <= 0 || reqW <= 0 || reqH <= 0) return false
            val sameOrientation = (w >= h) == (reqW >= reqH)
            val ratioA = w.toFloat() / h.toFloat()
            val ratioB = reqW.toFloat() / reqH.toFloat()
            return sameOrientation && abs(ratioA - ratioB) < 0.08f
        }
    }
}
