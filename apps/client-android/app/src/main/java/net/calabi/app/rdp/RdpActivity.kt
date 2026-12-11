package net.calabi.app.rdp

import android.os.Bundle
import android.content.ClipboardManager
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.calabi.app.BuildConfig
import net.calabi.app.CoreClient
import net.calabi.app.ui.InlineNotice
import net.calabi.app.ui.NoticeTone
import net.calabi.app.ui.StatusBadge
import net.calabi.app.R
import net.calabi.app.ui.CalabiTheme
import net.calabi.app.ui.Palette
import net.calabi.app.ui.Styles
import org.json.JSONObject

/** Internal remote desktop preview, launched from a selected Mesh device. */
class RdpActivity : ComponentActivity() {
    companion object { private var current = java.lang.ref.WeakReference<RdpActivity>(null) }
    private var session: RdpSession? = null
    private var desktopPresentation = false
    private var resumed by mutableStateOf(false)
    private var closing by mutableStateOf(false)
    private var clipboardWindowFocused by mutableStateOf(false)
    private var hardwareKeyboard by mutableStateOf(false)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hardwareKeyboard = RdpHardwareKeyboard.isConnected(this)
        // Dispatch IME insets to Compose as well as resizing the canvas (Android 10+).
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        current.get()?.takeIf { it !== this }?.let { it.closing = true; it.session?.close(); it.finish() }
        current = java.lang.ref.WeakReference(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { CalabiTheme { Screen(intent.getStringExtra("overlay").orEmpty()) } }
    }

    @Suppress("DEPRECATION") // Android 10/EMUI needs FLAG_FULLSCREEN; Android 11+ uses WindowInsetsController only.
    private fun enterFullscreen() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            // EMUI on Android 10 needs the legacy flag to remove the reserved status-bar inset;
            // on Android 11+ combining FLAG_FULLSCREEN with edge-to-edge corrupts IME insets after resume.
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    @android.annotation.SuppressLint("SourceLockedOrientationActivity") // User-requested portrait sign-in, separate from desktop rotation.
    @Suppress("DEPRECATION") // Clear the legacy fullscreen flag when returning to sign-in.
    private fun showLogin() {
        desktopPresentation = false
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        clipboardWindowFocused = hasFocus
        if (hasFocus && desktopPresentation) enterFullscreen()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hardwareKeyboard = RdpHardwareKeyboard.isConnected(this)
        session?.view?.let { view -> view.post { view.refreshRemoteViewport() } }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        hardwareKeyboard = RdpHardwareKeyboard.isConnected(this)
        if (desktopPresentation) enterFullscreen()
        session?.foreground()
    }
    override fun onPause() {
        resumed = false
        if (isFinishing) { closing = true; session?.close() } else session?.background()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(window.decorView.windowToken, 0)
        // Clear focus on background so IME does not rebind mid-rotation before fullscreen settles on resume.
        session?.view?.clearFocus()
        super.onPause()
    }
    override fun onDestroy() { closing = true; session?.close(); session = null; super.onDestroy() }

    @OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
    @Composable private fun Screen(overlay: String) {
        val scope = rememberCoroutineScope()
        var target by remember { mutableStateOf<JSONObject?>(null) }
        var reload by remember { mutableStateOf(0) }
        var error by remember { mutableStateOf("") }
        var user by remember { mutableStateOf("") }
        var domain by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var needsMesh by remember { mutableStateOf(false) }
        var active by remember { mutableStateOf<RdpSession?>(null) }
        val store = remember { RdpCredentialStore(this) }
        var credentialScope by remember { mutableStateOf<String?>(null) }
        var rememberPassword by remember { mutableStateOf(false) }
        var saved by remember { mutableStateOf(false) }
        var clearingCredentials by remember { mutableStateOf(false) }
        var portText by rememberSaveable(overlay) { mutableStateOf("3389") }
        val selectedPort = portText.toIntOrNull()?.takeIf { it in 1..65535 }
        val loginPorts = target?.optJSONArray("login_ports")?.let { ports ->
            List(ports.length()) { ports.getInt(it) }
        }.orEmpty()
        val authorizedPort = loginPorts.isEmpty() || selectedPort != null && selectedPort in loginPorts
        var pendingPort by remember { mutableIntStateOf(3389) }
        val portPrefs = remember { getSharedPreferences("rdp-ports", MODE_PRIVATE) }
        var credentialMessage by remember { mutableStateOf("") }
        var pendingSave by remember { mutableStateOf<RdpCredentials?>(null) }
        var zoom by remember { mutableStateOf(1f) }
        val displayPrefs = remember { getSharedPreferences("rdp-display", MODE_PRIVATE) }
        var trackpad by remember { mutableStateOf(displayPrefs.getBoolean("trackpad", false)) }
        var autoKeyboard by remember { mutableStateOf(displayPrefs.getBoolean("auto_keyboard", true)) }
        var preferredPortrait by remember { mutableStateOf(displayPrefs.getBoolean("portrait", false)) }
        var fabRight by remember { mutableStateOf(displayPrefs.getBoolean("fab_right", true)) }
        var fabYFraction by remember { mutableFloatStateOf(displayPrefs.getFloat("fab_y", 0.82f)) }
        var connectionOptions by remember { mutableStateOf(false) }
        var drawerOpen by remember { mutableStateOf(false) }
        var drawerGestures by remember { mutableStateOf(false) }
        var confirmDisconnect by remember { mutableStateOf(false) }
        var fileClipboard by remember { mutableStateOf(false) }
        var sendFileMime by remember { mutableStateOf<String?>(null) }
        var playAudio by remember { mutableStateOf(false) }
        var lastPlayAudio by remember { mutableStateOf(false) }
        var reconnecting by remember { mutableStateOf(false) }
        var allowFileCopy by remember { mutableStateOf(true) }
        var modifiers by remember { mutableStateOf(0) }
        var originalSize by remember { mutableStateOf(false) }
        var quality by remember { mutableStateOf(RdpQuality.from(
            if (BuildConfig.DEBUG && intent.hasExtra("quality")) intent.getIntExtra("quality", 1) else displayPrefs.getInt("quality", RdpQuality.ADAPTIVE.ordinal))) }
        var scaleOption by remember { mutableStateOf(RdpScale.from(displayPrefs.getInt("scale", RdpScale.AUTO.ordinal))) }
        var statistics by remember { mutableStateOf(false) }
        var hardware by remember { mutableStateOf(displayPrefs.getBoolean("hardware", true) &&
            !(BuildConfig.DEBUG && intent.getBooleanExtra("classic", false))) }
        var quickClipMode by remember { mutableIntStateOf(0) } // 0=none, 1=publish phone content then paste
        var quickTextPaste by remember { mutableStateOf<RdpClipboardSharing.Paste?>(null) }
        var quickClipRequest by remember { mutableIntStateOf(0) }
        val storageFailed = stringResource(R.string.rdp_credentials_failed)
        val failed = stringResource(R.string.remote_service_failed)
        LaunchedEffect(overlay, reload) {
            error = ""; needsMesh = false; target = null; password = ""; busy = false; saved = false; rememberPassword = false
            if (!RdpNative.available) { error = failed; return@LaunchedEffect }
            val state = CoreClient.call("GET", "/v1/state")
            if (!state.ok) { error = failed; return@LaunchedEffect }
            credentialScope = RdpCredentialStore.scope(state.json(), BuildConfig.BFF_URL)
            if (!state.json().optBoolean("connected")) {
                needsMesh = true; return@LaunchedEffect
            }
            val result = CoreClient.call("GET", "/v1/remote/rdp/targets")
            if (!result.ok || result.json().optJSONArray("items") == null) {
                error = failed; return@LaunchedEffect
            }
            if (!result.json().optBoolean("available")) {
                error = failed; return@LaunchedEffect
            }
            val list = result.json().optJSONArray("items")
            target = (0 until (list?.length() ?: 0)).map { list!!.getJSONObject(it) }.firstOrNull { it.optString("overlay") == overlay &&
                (intent.getStringExtra("device_key") == null || it.optString("device_key") == intent.getStringExtra("device_key")) }
            if (target?.optBoolean("available") != true) error = getString(RdpErrors.reason(target?.optString("reason").orEmpty()))
            val identity = credentialScope
            if (intent.hasExtra("credential_scope") && intent.getStringExtra("credential_scope") != identity) {
                target = null; error = getString(R.string.rdp_identity_changed)
            }
            val key = target?.optString("device_key").orEmpty()
            if (identity != null && key.isNotBlank()) {
                val grants = target?.optJSONArray("login_ports")?.let { ports -> List(ports.length()) { ports.getInt(it) } }.orEmpty()
                val preferred = listOf(intent.getIntExtra("port", 0), portPrefs.getInt(store.file(identity, key).name, 3389))
                portText = (preferred.firstOrNull { it in 1..65535 && (grants.isEmpty() || it in grants) }
                    ?: grants.firstOrNull() ?: 3389).toString()
            }
        }
        LaunchedEffect(needsMesh) {
            while (needsMesh) {
                delay(2000)
                val state = CoreClient.call("GET", "/v1/state")
                if (state.ok && state.json().optBoolean("connected")) { reload++; break }
            }
        }
        val deviceKey = target?.optString("device_key").orEmpty()
        LaunchedEffect(credentialScope, deviceKey, selectedPort) {
            user = ""; domain = ""; password = ""; saved = false; rememberPassword = false; credentialMessage = ""
            val identity = credentialScope
            val port = selectedPort
            if (identity != null && deviceKey.isNotBlank() && port != null && target?.optBoolean("available") == true) {
                val loaded = withContext(Dispatchers.IO) { runCatching { store.load(identity, deviceKey, port) } }
                loaded.onSuccess { credentials ->
                    if (credentials != null) {
                        user = credentials.user; domain = credentials.domain; password = credentials.password
                        rememberPassword = true; saved = true
                    }
                }.onFailure { credentialMessage = storageFailed }
            }
        }
        fun rotateDisplay() {
            val nextPortrait = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            preferredPortrait = nextPortrait
            displayPrefs.edit().putBoolean("portrait", nextPortrait).apply()
            requestedOrientation = if (nextPortrait)
                ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
        }
        fun initialViewport(): Pair<Int, Int> {
            val (realW, realH, cutout) = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val metrics = windowManager.currentWindowMetrics
                Triple(metrics.bounds.width(), metrics.bounds.height(), metrics.windowInsets.displayCutout)
            } else {
                val size = android.graphics.Point()
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay?.getRealSize(size)
                val dm = resources.displayMetrics
                val w = if (size.x > 0) size.x else dm.widthPixels
                val h = if (size.y > 0) size.y else dm.heightPixels
                val dc = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView)?.displayCutout
                Triple(w, h, dc)
            }
            val currentlyPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            val cornerClearancePx = kotlin.math.round(16f * resources.displayMetrics.density).toInt()
            val cLeft = if (cutout is android.view.DisplayCutout) cutout.safeInsetLeft
                else (cutout as? androidx.core.view.DisplayCutoutCompat)?.safeInsetLeft ?: 0
            val cTop = if (cutout is android.view.DisplayCutout) cutout.safeInsetTop
                else (cutout as? androidx.core.view.DisplayCutoutCompat)?.safeInsetTop ?: 0
            val cRight = if (cutout is android.view.DisplayCutout) cutout.safeInsetRight
                else (cutout as? androidx.core.view.DisplayCutoutCompat)?.safeInsetRight ?: 0
            val cBottom = if (cutout is android.view.DisplayCutout) cutout.safeInsetBottom
                else (cutout as? androidx.core.view.DisplayCutoutCompat)?.safeInsetBottom ?: 0
            return RdpImeLayout.initialViewportSize(
                realWidth = realW,
                realHeight = realH,
                currentlyPortrait = currentlyPortrait,
                targetPortrait = preferredPortrait,
                cutoutLeft = cLeft,
                cutoutTop = cTop,
                cutoutRight = cRight,
                cutoutBottom = cBottom,
                endCornerClearancePx = cornerClearancePx,
            )
        }
        fun resolveScale(targetQuality: RdpQuality): Int {
            val (width, height) = initialViewport()
            return scaleOption.resolve(resources.displayMetrics.density, targetQuality, width, height)
        }
        fun showKeyboard() {
            active?.view?.let { view ->
                view.requestFocus()
                val ime = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                ime.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        fun hideKeyboard() {
            active?.view?.let { view ->
                val ime = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                ime.hideSoftInputFromWindow(view.windowToken, 0)
            }
        }
        fun toggleKeyboard(currentlyVisible: Boolean = false, onManualToggle: (Boolean) -> Unit = {}) {
            active?.view?.let { view ->
                view.requestFocus()
                val ime = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                val isVisible = currentlyVisible || androidx.core.view.ViewCompat.getRootWindowInsets(view)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
                onManualToggle(!isVisible)
                if (isVisible) {
                    ime.hideSoftInputFromWindow(view.windowToken, 0)
                } else {
                    ime.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
        fun returnToLogin(current: RdpSession) {
            current.close(); session = null; active = null; pendingSave = null
            showLogin()
            drawerOpen = false; drawerGestures = false; statistics = false
            zoom = 1f; reload++
        }
        fun directReconnect(current: RdpSession) {
            if (reconnecting || closing) return
            val currentState = current.state.value
            val identity = credentialScope
            val key = target?.optString("device_key").orEmpty()
            val port = pendingPort
            if (!RdpErrors.canDirectReconnect(currentState.first, currentState.second) ||
                identity == null || key.isBlank()
            ) {
                returnToLogin(current)
                return
            }
            reconnecting = true
            scope.launch {
                try {
                    val state = CoreClient.call("GET", "/v1/state")
                    val currentIdentity = if (state.ok) RdpCredentialStore.scope(state.json(), BuildConfig.BFF_URL) else null
                    val meshConnected = state.ok && state.json().optBoolean("connected")
                    val credentials = if (meshConnected && currentIdentity == identity) {
                        withContext(Dispatchers.IO) { runCatching { store.load(identity, key, port) }.getOrNull() }
                    } else null
                    if (closing) return@launch
                    if (!meshConnected || currentIdentity != identity || credentials == null) {
                        returnToLogin(current)
                        return@launch
                    }
                    current.close()
                    val prepared = CoreClient.call(
                        "POST",
                        "/v1/remote/rdp/prepare",
                        JSONObject().put("device_key", key).put("port", port).put("copy_files", allowFileCopy),
                    )
                    if (closing) {
                        if (prepared.ok) CoreClient.call("POST", "/v1/remote/rdp/close", JSONObject().put("token", prepared.json().getString("token")))
                        return@launch
                    }
                    if (!prepared.ok) {
                        returnToLogin(current)
                        return@launch
                    }
                    val afterIdentity = RdpCredentialStore.scope(CoreClient.call("GET", "/v1/state").json(), BuildConfig.BFF_URL)
                    if (afterIdentity != identity) {
                        CoreClient.call("POST", "/v1/remote/rdp/close", JSONObject().put("token", prepared.json().getString("token")))
                        returnToLogin(current)
                        return@launch
                    }
                    val (vw, vh) = initialViewport()
                    val next = RdpSession(
                        prepared.json(), quality, hardware, lastPlayAudio, resolveScale(quality),
                        resources.displayMetrics.density.takeIf { scaleOption == RdpScale.AUTO },
                        vw, vh,
                    )
                    fileClipboard = false; drawerOpen = false; drawerGestures = false; statistics = false; zoom = 1f
                    session = next
                    active = next
                    next.start(credentials.user, credentials.domain, credentials.password)
                    if (!resumed) next.background()
                } finally {
                    reconnecting = false
                }
            }
        }
        val running = active
        if (running != null) {
            val status by running.state.collectAsState()
            val interactive by running.interactive.collectAsState()
            val touchReady by running.touchReady.collectAsState()
            val imeFocus by running.imeFocus.collectAsState()
            val autoIme = remember(running) { RdpAutoImeController(enabled = autoKeyboard, hardwareKeyboard = hardwareKeyboard) }
            var pendingAutoHide by remember(running) { mutableIntStateOf(0) }
            fun applyAutoIme(action: RdpAutoImeController.Action) {
                when (action) {
                    RdpAutoImeController.Action.SHOW -> { pendingAutoHide = 0; showKeyboard() }
                    RdpAutoImeController.Action.HIDE_NOW -> { pendingAutoHide = 0; hideKeyboard() }
                    RdpAutoImeController.Action.HIDE_DELAYED -> pendingAutoHide++
                    RdpAutoImeController.Action.CANCEL_HIDE -> pendingAutoHide = 0
                    RdpAutoImeController.Action.NONE -> Unit
                }
            }
            LaunchedEffect(pendingAutoHide) {
                if (pendingAutoHide > 0) {
                    delay(RdpAutoImeController.HIDE_DEBOUNCE_MS)
                    if (autoIme.onDelayedHideFired() == RdpAutoImeController.Action.HIDE_NOW) hideKeyboard()
                    pendingAutoHide = 0
                }
            }
            val clipboardReady by running.clipboardReady.collectAsState()
            val clipboardResult by running.clipboardResult.collectAsState()
            val clipboardManager = remember { getSystemService(CLIPBOARD_SERVICE) as ClipboardManager }
            val clipboardSharing = remember(running) { RdpClipboardSharing() }
            var imageJob by remember(running) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
            var selectedImage by remember(running) { mutableStateOf<android.net.Uri?>(null) }
            RdpClipboardSync(running, clipboardManager, clipboardSharing,
                active = resumed && clipboardWindowFocused && interactive && clipboardReady && !fileClipboard &&
                    quickClipMode == 0 && imageJob?.isActive != true && selectedImage == null,
                canAccess = { resumed && clipboardWindowFocused && running.interactive.value })
            val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { selectedImage = it }
            fun choosePhoneImage() {
                if (!clipboardReady || !interactive || !resumed) return
                imageJob?.cancel()
                quickClipMode = 0; quickClipRequest = 0
                running.cancelClipboard()
                imagePicker.launch("image/*")
            }
            fun sendPhoneImage(uri: android.net.Uri) {
                imageJob?.cancel()
                running.cancelClipboard()
                quickClipMode = 0
                imageJob = scope.launch {
                    val image = try {
                        withContext(Dispatchers.IO) { RdpClipboardImage.read(contentResolver, uri) }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: OutOfMemoryError) {
                        net.calabi.app.ui.toast(this@RdpActivity, getString(R.string.rdp_clip_image_invalid))
                        return@launch
                    } catch (_: Exception) {
                        net.calabi.app.ui.toast(this@RdpActivity, getString(R.string.rdp_clip_image_invalid))
                        return@launch
                    }
                    try {
                        if (resumed && running.interactive.value) {
                            clipboardSharing.manualOffer()
                            quickTextPaste = null
                            quickClipMode = 1
                            quickClipRequest = running.clipboard(image = image)
                        }
                    } finally { image.clear() }
                }
            }
            LaunchedEffect(resumed, interactive, selectedImage) {
                val uri = selectedImage
                if (resumed && interactive && uri != null) { selectedImage = null; sendPhoneImage(uri) }
            }
            DisposableEffect(running) { onDispose { imageJob?.cancel() } }
            fun phoneClipboardText(): String? = runCatching {
                val clip = clipboardManager.primaryClip
                val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.toString() else null
                text?.let { RdpClipboardText.windows(it) }
            }.getOrNull()
            fun pasteOnComputer() {
                if (!resumed || !clipboardWindowFocused || !interactive || status.first != 1 || quickClipMode != 0) return
                val paste = clipboardSharing.preparePaste(phoneClipboardText(), running.remoteClipboard.value)
                if (paste == null) {
                    running.view?.shortcut(intArrayOf(0x1d), 0x2f)
                    return
                }
                if (!clipboardReady) {
                    net.calabi.app.ui.toast(this@RdpActivity, getString(R.string.rdp_clip_unavailable))
                    return
                }
                imageJob?.cancel()
                quickTextPaste = paste
                quickClipMode = 1
                quickClipRequest = running.clipboard(paste.text)
            }
            fun copyOnComputer() {
                if (!resumed || !clipboardWindowFocused || !interactive || status.first != 1 || quickClipMode != 0) return
                imageJob?.cancel()
                running.cancelClipboard()
                clipboardSharing.beginRemoteCopy(phoneClipboardText(), running.remoteClipboard.value)
                running.view?.shortcut(intArrayOf(0x1d), 0x2e)
            }
            LaunchedEffect(resumed, clipboardWindowFocused, interactive) {
                if (!resumed || !clipboardWindowFocused || !interactive) {
                    if (quickClipMode != 0) running.cancelClipboard()
                    quickTextPaste = null
                    quickClipMode = 0; quickClipRequest = 0
                }
            }
            LaunchedEffect(clipboardResult.id) {
                if (!resumed || !clipboardWindowFocused || !interactive) {
                    quickTextPaste = null
                    quickClipMode = 0; quickClipRequest = 0
                    return@LaunchedEffect
                }
                if (quickClipMode != 0 && clipboardResult.id != 0 && clipboardResult.id == quickClipRequest) {
                    val paste = quickTextPaste
                    quickTextPaste = null
                    quickClipMode = 0
                    quickClipRequest = 0
                    if (clipboardResult.error == 0) {
                        if (paste == null || clipboardSharing.finishPaste(paste, phoneClipboardText(), running.remoteClipboard.value)) {
                            running.view?.shortcut(intArrayOf(0x1d), 0x2f)
                        } else {
                            net.calabi.app.ui.toast(this@RdpActivity, getString(R.string.rdp_clip_changed))
                        }
                    } else {
                        val msg = when (clipboardResult.error) {
                            2 -> R.string.rdp_clip_no_text
                            3 -> R.string.rdp_clip_invalid
                            4 -> R.string.rdp_clip_timeout
                            5 -> R.string.rdp_clip_changed
                            else -> R.string.rdp_clip_unavailable
                        }
                        net.calabi.app.ui.toast(this@RdpActivity, getString(msg))
                    }
                }
            }
            if (running.copyEnabled) RdpFileCopy(running, fileClipboard, sendFileMime,
                onChooseLaunched = { sendFileMime = null }) { fileClipboard = false; sendFileMime = null }
            LaunchedEffect(resumed) {
                if (!resumed) { imageJob?.cancel(); drawerOpen = false; drawerGestures = false; quickClipMode = 0 }
            }
            LaunchedEffect(interactive) {
                if (!interactive) { imageJob?.cancel(); selectedImage = null; sendFileMime = null; drawerOpen = false; drawerGestures = false; modifiers = 0; quickClipMode = 0 }
            }
            LaunchedEffect(running, interactive, credentialScope, deviceKey) {
                val identity = credentialScope
                if (interactive && identity != null && deviceKey.isNotBlank()) {
                    delay(3000)
                    while (true) {
                        val image = running.view?.thumbnail()
                        if (image != null) {
                            try {
                                withContext(Dispatchers.IO) {
                                    runCatching {
                                        check(RdpCredentialStore.scope(CoreClient.callBlocking("GET", "/v1/state").json(), BuildConfig.BFF_URL) == identity)
                                        RdpRecentStore(this@RdpActivity).savePreview(identity,
                                            RdpRecent(deviceKey, "", overlay, running.port, System.currentTimeMillis()), image)
                                    }.onFailure { android.util.Log.w("CalabiRdp", "Could not save local preview") }
                                }
                            } finally { image.recycle() }
                        }
                        delay(if (image == null) 1000 else 15000)
                    }
                }
            }
            LaunchedEffect(running, status.first) {
                if (status.first == 1) {
                    if (!desktopPresentation) {
                        desktopPresentation = true
                        requestedOrientation = if (preferredPortrait)
                            ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
                        enterFullscreen()
                    }
                    val credentials = pendingSave
                    pendingSave = null
                    val identity = credentialScope
                    if (identity != null) {
                        val recent = withContext(Dispatchers.IO) { runCatching {
                            check(RdpCredentialStore.scope(CoreClient.callBlocking("GET", "/v1/state").json(), BuildConfig.BFF_URL) == identity)
                            RdpRecentStore(this@RdpActivity).record(identity, RdpRecent(
                                target!!.getString("device_key"), target!!.optString("name").ifBlank { overlay }, overlay, pendingPort, System.currentTimeMillis()))
                        } }
                        if (recent.isFailure) net.calabi.app.ui.toast(this@RdpActivity, getString(R.string.remote_recent_failed))
                    }
                    if (credentials != null && identity != null) {
                        val result = withContext(Dispatchers.IO) { runCatching {
                            check(RdpCredentialStore.scope(CoreClient.callBlocking("GET", "/v1/state").json(), BuildConfig.BFF_URL) == identity)
                            store.save(identity, target!!.getString("device_key"), credentials, pendingPort)
                        } }
                        credentialMessage = if (result.isSuccess) "" else storageFailed
                        if (result.isSuccess) saved = true
                    }
                } else if (RdpSession.terminal(status.first)) pendingSave = null
            }
            val density = LocalDensity.current
            // Track screen coordinates of decorView, Compose root, and visible frame so bottom padding
            // never double-counts adjustResize + WindowInsets.safeDrawing after returning from background.
            var windowTopPx by remember { mutableIntStateOf(0) }
            var windowHeightPx by remember { mutableIntStateOf(0) }
            var contentBottomPx by remember { mutableIntStateOf(0) }
            var visibleBottomPx by remember { mutableIntStateOf(0) }
            var legacyImeVisible by remember { mutableStateOf(false) }
            val contentView = LocalView.current
            DisposableEffect(contentView, resumed, clipboardWindowFocused) {
                val decor = window.decorView
                val rect = android.graphics.Rect()
                val decorLocation = IntArray(2)
                val contentLocation = IntArray(2)
                fun updateImeOverlap() {
                    if (resumed && clipboardWindowFocused && contentView.isShown) {
                        decor.getWindowVisibleDisplayFrame(rect)
                        decor.getLocationOnScreen(decorLocation)
                        contentView.getLocationOnScreen(contentLocation)
                        windowTopPx = decorLocation[1]
                        windowHeightPx = decor.height
                        contentBottomPx = contentLocation[1] + contentView.height
                        visibleBottomPx = rect.bottom
                        // A resized content area needs no padding but the helper bar must
                        // still stay visible while the keyboard covers the window below it.
                        legacyImeVisible = RdpImeLayout.legacyBottomPadding(
                            decorLocation[1], decor.height,
                            decorLocation[1] + decor.height, rect.bottom,
                        ) > 0
                    } else {
                        legacyImeVisible = false
                        windowHeightPx = 0
                    }
                }
                // Focus/fullscreen restoration can change the visible frame without a global
                // layout callback. Sample after layout on each draw, including the first return.
                val observer = contentView.viewTreeObserver
                val listener = android.view.ViewTreeObserver.OnPreDrawListener {
                    updateImeOverlap()
                    true
                }
                observer.addOnPreDrawListener(listener)
                val refresh = Runnable {
                    androidx.core.view.ViewCompat.requestApplyInsets(contentView)
                    updateImeOverlap()
                }
                contentView.post(refresh)
                updateImeOverlap()
                onDispose {
                    contentView.removeCallbacks(refresh)
                    if (observer.isAlive) observer.removeOnPreDrawListener(listener)
                }
            }
            val insetImePx = WindowInsets.ime.getBottom(density)
            val layoutDirection = androidx.compose.ui.platform.LocalLayoutDirection.current
            val safeLeftPx = WindowInsets.safeDrawing.getLeft(density, layoutDirection)
            val safeRightPx = WindowInsets.safeDrawing.getRight(density, layoutDirection)
            val safeTopPx = WindowInsets.safeDrawing.getTop(density)
            val safeBottomPx = WindowInsets.safeDrawing.getBottom(density)
            val cornerClearancePx = with(density) { 16.dp.roundToPx() }
            val startPadding = with(density) { safeLeftPx.toDp() }
            val endPadding = with(density) { maxOf(safeRightPx, cornerClearancePx).toDp() }
            val useLegacyImeFallback = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R
            val imeBarThresholdPx = with(density) { 16.dp.roundToPx() }
            val imeFadeRangePx = with(density) { 48.dp.toPx() }
            val keyboardVisible = insetImePx >= imeBarThresholdPx || (useLegacyImeFallback && legacyImeVisible)
            val bottomPaddingPx = if (keyboardVisible) {
                RdpImeLayout.effectiveKeyboardBottomPadding(
                    insetImePx = insetImePx,
                    contentBottom = contentBottomPx,
                    visibleBottom = visibleBottomPx,
                    windowTop = windowTopPx,
                    windowHeight = windowHeightPx,
                )
            } else {
                safeBottomPx
            }
            val bottomPadding = with(density) { bottomPaddingPx.toDp() }
            var imeWindowSettled by remember(running) { mutableStateOf(false) }
            val orientationMatched = (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) == preferredPortrait
            val viewportSyncAllowed = imeWindowSettled && orientationMatched && !fileClipboard && selectedImage == null
            LaunchedEffect(running, resumed, clipboardWindowFocused, safeTopPx) {
                if (!resumed || !clipboardWindowFocused) {
                    imeWindowSettled = false
                    return@LaunchedEffect
                }
                // Wait for portrait->landscape rotation and system-bar hide animation to settle
                // before re-focusing RdpView and rebinding IME; cap wait for devices with top cutouts.
                if (safeTopPx > 0) delay(450) else delay(60)
                imeWindowSettled = true
                running.view?.let { view ->
                    if (!view.hasFocus()) view.requestFocus()
                    (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).restartInput(view)
                }
            }
            LaunchedEffect(running, viewportSyncAllowed) {
                if (viewportSyncAllowed) running.view?.let { view -> view.post { view.refreshRemoteViewport() } }
            }
            LaunchedEffect(keyboardVisible) {
                autoIme.onKeyboardVisibilityChanged(keyboardVisible)
                if (!keyboardVisible) modifiers = 0
                running.view?.setImeVisible(keyboardVisible)
            }
            LaunchedEffect(imeFocus, interactive, status.first, imeWindowSettled) {
                if (interactive && status.first == 1 && imeWindowSettled) {
                    running.view?.updateImeFocus(imeFocus)
                    applyAutoIme(
                        autoIme.onRemoteFocus(
                            focus = imeFocus,
                            nowMs = android.os.SystemClock.uptimeMillis(),
                        )
                    )
                } else {
                    pendingAutoHide = 0
                    autoIme.reset()
                }
            }
            LaunchedEffect(hardwareKeyboard) {
                applyAutoIme(autoIme.onHardwareKeyboardChanged(hardwareKeyboard))
            }
            LaunchedEffect(autoKeyboard) {
                applyAutoIme(autoIme.onEnabledChanged(autoKeyboard))
            }
            val showStatusOverlay = !closing && (reconnecting || status.first != 1)
            Column(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                    .padding(start = startPadding, end = endPadding, bottom = bottomPadding),
            ) {
                if (showStatusOverlay) Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RdpIconControl(R.drawable.ic_chevron_left, stringResource(R.string.back), tint = Color.White, onClick = {
                        if (!reconnecting && RdpSession.terminal(status.first)) {
                            closing = true; running.close(); finish()
                        } else {
                            confirmDisconnect = true
                        }
                    })
                    Text(target?.optString("name").orEmpty().ifBlank { overlay } + ":" + running.port, color = Color.White,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
                if (!closing && credentialMessage.isNotEmpty()) InlineNotice(credentialMessage, tone = NoticeTone.Error, onDark = true, modifier = Modifier.padding(horizontal = 12.dp))
                if (showStatusOverlay) InlineNotice(
                    stringResource(if (reconnecting || status.first == 0) R.string.rdp_connecting else if (status.first == 6) { if (status.second == "offline") R.string.rdp_wait_network else R.string.rdp_repairing } else RdpErrors.session(status.first, status.second)),
                    tone = if (!reconnecting && RdpSession.terminal(status.first)) NoticeTone.Error else NoticeTone.Info, onDark = true, modifier = Modifier.padding(8.dp),
                )
                if (!closing && !reconnecting && RdpSession.terminal(status.first)) Button(
                    onClick = { directReconnect(running) },
                    modifier = Modifier.padding(horizontal = 12.dp),
                ) { Text(stringResource(R.string.rdp_reconnect)) }
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val containerWidthPx = constraints.maxWidth.toFloat()
                val containerHeightPx = constraints.maxHeight.toFloat()
                key(running) {
                AndroidView(factory = { context -> RdpView(context, running).also { view ->
                    view.onZoomChanged = { zoom = it; originalSize = view.viewport.originalSize }
                    view.onModifiersChanged = { modifiers = it }
                    view.onHardwareKeyboardChanged = { hardwareKeyboard = it }
                    view.onPrimaryTap = { rx, ry ->
                        val w = view.viewport.remoteWidth
                        val h = view.viewport.remoteHeight
                        if (w > 1 && h > 1 && !RdpTouchPolicy.isSecureDesktop(running.touchSuspended.value, running.imeFocus.value)) {
                            val tapId = autoIme.onUserTap(nowMs = android.os.SystemClock.uptimeMillis())
                            if (tapId != 0) {
                                val normX = ((rx / (w - 1)) * 65535f).toInt().coerceIn(0, 65535)
                                val normY = ((ry / (h - 1)) * 65535f).toInt().coerceIn(0, 65535)
                                running.imeTap(tapId, normX, normY)
                            }
                        }
                    }
                    running.view = view; view.requestFocus()
                } }, update = { view ->
                    view.interactive = interactive && status.first == 1
                    view.viewportSyncAllowed = viewportSyncAllowed
                    view.modifiers = modifiers
                    view.trackpadMode = trackpad
                    view.nativeTouchMode = RdpTouchPolicy.useNativeTouch(touchReady, imeFocus)
                },
                    modifier = Modifier.fillMaxSize())
                }
                if (statistics) {
                    RdpStatisticsOverlay(
                        running = running,
                        onDismiss = { statistics = false },
                        modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                    )
                }
                if (!keyboardVisible && (zoom > 1.001f || originalSize)) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(12.dp)
                            .consumeControlTouches()
                            .clickable(role = Role.Button) { running.view?.fitScreen() },
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                        color = Palette.surface.copy(alpha = 0.85f),
                        shadowElevation = 4.dp,
                    ) {
                        Text(
                            text = (if (originalSize && zoom < 1.001f) "1:1" else "${(zoom * 100).toInt()}%") + " ↺",
                            style = Styles.mono,
                            fontSize = 12.sp,
                            color = Palette.ink,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
                val sessionReady = interactive && status.first == 1
                if (!keyboardVisible && !drawerOpen) {
                    RdpFloatingHandle(
                        containerWidthPx = containerWidthPx,
                        containerHeightPx = containerHeightPx,
                        snapRight = fabRight,
                        yFraction = fabYFraction,
                        onOpen = { drawerGestures = false; drawerOpen = true },
                        onPositionSaved = { right, y ->
                            fabRight = right; fabYFraction = y
                            displayPrefs.edit().putBoolean("fab_right", right).putFloat("fab_y", y).apply()
                        },
                    )
                }
                RdpRightDrawer(
                    visible = !keyboardVisible && drawerOpen,
                    title = target?.optString("name").orEmpty().ifBlank { overlay } + ":" + running.port,
                    ready = sessionReady,
                    statusMessage = if (sessionReady) null else stringResource(if (status.second == "offline") R.string.rdp_wait_network else R.string.rdp_repairing),
                    trackpad = trackpad,
                    pasteReady = quickClipMode == 0,
                    imageReady = clipboardReady && sessionReady,
                    filesReady = running.copyEnabled && sessionReady,
                    copyEnabled = running.copyEnabled,
                    statisticsVisible = statistics,
                    quality = quality,
                    scaleOption = scaleOption,
                    autoKeyboard = autoKeyboard,
                    showGestures = drawerGestures,
                    onShowGesturesChange = { drawerGestures = it },
                    onDismiss = { drawerOpen = false; drawerGestures = false; modifiers = 0 },
                    onKeyboard = {
                        drawerOpen = false; drawerGestures = false; pendingAutoHide = 0
                        toggleKeyboard(keyboardVisible) { opening -> autoIme.onManualToggle(opening) }
                    },
                    onToggleTrackpad = {
                        trackpad = !trackpad
                        displayPrefs.edit().putBoolean("trackpad", trackpad).apply()
                        android.widget.Toast.makeText(this@RdpActivity, getString(if (trackpad) R.string.rdp_trackpad else R.string.rdp_direct_touch), android.widget.Toast.LENGTH_SHORT).show()
                    },
                    onPaste = { drawerOpen = false; drawerGestures = false; pasteOnComputer() },
                    onRotate = { drawerOpen = false; drawerGestures = false; rotateDisplay() },
                    onToggleStatistics = { statistics = !statistics },
                    onSendImage = { drawerOpen = false; drawerGestures = false; choosePhoneImage() },
                    onSendFile = { drawerOpen = false; drawerGestures = false; sendFileMime = "*/*"; fileClipboard = true },
                    onSelectQuality = { option ->
                        quality = option
                        displayPrefs.edit().putInt("quality", option.ordinal).apply()
                        running.setDisplayMode(
                            option,
                            resolveScale(option),
                            resources.displayMetrics.density.takeIf { scaleOption == RdpScale.AUTO },
                        )
                    },
                    onSelectScale = { option ->
                        scaleOption = option
                        displayPrefs.edit().putInt("scale", option.ordinal).apply()
                        running.setScale(
                            resolveScale(quality),
                            resources.displayMetrics.density.takeIf { option == RdpScale.AUTO },
                        )
                    },
                    onAutoKeyboardChange = {
                        autoKeyboard = it
                        displayPrefs.edit().putBoolean("auto_keyboard", it).apply()
                    },
                    onDisconnect = {
                        drawerOpen = false; drawerGestures = false
                        closing = true; running.close(); finish()
                    },
                )
                }
                // Compact single-row IME helper bar always available when typing.
                if (keyboardVisible && interactive && status.first == 1) {
                    val barAlpha = if (useLegacyImeFallback && insetImePx == 0) 1f else (insetImePx / imeFadeRangePx).coerceIn(0f, 1f)
                    Box(Modifier.graphicsLayer { alpha = barAlpha }) {
                        RdpKeyboardBar(
                            modifiers = modifiers,
                            keyboardVisible = true,
                            editReady = quickClipMode == 0,
                            onCopy = ::copyOnComputer,
                            sendReady = clipboardReady || running.copyEnabled,
                            onToggleModifier = { bit -> modifiers = modifiers xor bit },
                            onPress = { scan -> running.view?.press(scan) },
                            onPaste = ::pasteOnComputer,
                            onSend = {
                                pendingAutoHide = 0
                                autoIme.onManualToggle(false)
                                hideKeyboard()
                                drawerGestures = false
                                drawerOpen = true
                            },
                            onHide = {
                                pendingAutoHide = 0
                                autoIme.onManualToggle(false)
                                hideKeyboard()
                            },
                        )
                    }
                }
            }

            BackHandler(enabled = !fileClipboard && !confirmDisconnect && !keyboardVisible) {
                if (drawerOpen && drawerGestures) {
                    drawerGestures = false
                } else if (drawerOpen) {
                    modifiers = 0; drawerOpen = false
                } else if (statistics) {
                    statistics = false
                } else {
                    confirmDisconnect = true
                }
            }
            if (confirmDisconnect) AlertDialog(onDismissRequest = { confirmDisconnect = false },
                title = { Text(stringResource(R.string.mobile_disconnect_title)) },
                text = { Text(stringResource(R.string.mobile_disconnect_body), modifier = Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton(contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp), onClick = { closing = true; confirmDisconnect = false; running.close(); finish() }) { Text(stringResource(R.string.rdp_disconnect), color = Palette.danger) } },
                dismissButton = { TextButton(contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp), onClick = { confirmDisconnect = false }) { Text(stringResource(R.string.settings_cancel)) } })
        } else {
            Column(Modifier.fillMaxSize().background(Palette.ground).safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    RdpIconControl(R.drawable.ic_chevron_left, stringResource(R.string.back), enabled = !busy, onClick = { finish() })
                    Text(stringResource(R.string.rdp_preview_title), modifier = Modifier.weight(1f))
                    RdpIconControl(R.drawable.ic_rdp_sliders, stringResource(R.string.rdp_connection_options), enabled = !busy, onClick = { connectionOptions = true })
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), color = Palette.accentSoft) {
                        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { net.calabi.app.ui.Glyph(R.drawable.ic_monitor, Palette.accent, 24.dp) }
                    }
                    Column(Modifier.weight(1f)) {
                        Text(target?.optString("name") ?: overlay, style = Styles.section)
                        Text(if (selectedPort != null) "$overlay:$selectedPort" else overlay, style = Styles.mono)
                    }
                    if (needsMesh) StatusBadge(stringResource(R.string.remote_mesh_disconnected), modifier = Modifier.widthIn(max = 128.dp))
                }
                OutlinedTextField(shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp), value = user, enabled = !busy, onValueChange = { user = it }, label = { Text(stringResource(R.string.rdp_username)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (domain.isNotBlank()) Text(stringResource(R.string.rdp_domain) + ": " + domain, style = Styles.hint)
                OutlinedTextField(shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp), value = password, enabled = !busy, onValueChange = { password = it }, label = { Text(stringResource(R.string.login_password)) }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = portText, onValueChange = { value -> if (value.length <= 5 && value.all(Char::isDigit)) portText = value },
                    enabled = !busy && !clearingCredentials, isError = selectedPort == null || !authorizedPort, label = { Text(stringResource(R.string.rdp_port)) },
                    supportingText = {
                        if (selectedPort == null) Text(stringResource(R.string.rdp_port_invalid))
                        else if (loginPorts.isNotEmpty()) Text(loginPorts.joinToString())
                    },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = rememberPassword, enabled = !busy && !clearingCredentials && credentialScope != null, onCheckedChange = { rememberPassword = it })
                    Text(stringResource(R.string.rdp_remember_password), modifier = Modifier.weight(1f))
                    if (saved) TextButton(modifier = Modifier.heightIn(min = 48.dp),
                        enabled = !busy && !clearingCredentials && selectedPort != null && credentialScope != null && target != null, onClick = {
                            val forgottenPort = selectedPort ?: return@TextButton
                            val identity = credentialScope ?: return@TextButton
                            val deviceKey = target?.getString("device_key") ?: return@TextButton
                            clearingCredentials = true
                            scope.launch {
                                try {
                                    val result = withContext(Dispatchers.IO) { runCatching { store.forget(identity, deviceKey, forgottenPort) } }
                                    if (result.isSuccess) { saved = false; rememberPassword = false; password = ""; credentialMessage = "" }
                                    else credentialMessage = storageFailed
                                } finally { clearingCredentials = false }
                            }
                        }) { Text(stringResource(R.string.rdp_clear_credentials)) }
                }
                if (BuildConfig.FILE_TRANSFER_ENABLED) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = allowFileCopy, enabled = !busy, onCheckedChange = { allowFileCopy = it })
                    Text(stringResource(R.string.rdp_allow_file_copy))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = playAudio, enabled = !busy, onCheckedChange = { playAudio = it })
                    Text(stringResource(R.string.rdp_play_audio))
                }
                if (credentialMessage.isNotEmpty()) InlineNotice(credentialMessage, tone = NoticeTone.Error)
                if (error.isNotEmpty()) InlineNotice(error, tone = NoticeTone.Error, actionIcon = R.drawable.ic_refresh,
                    actionLabel = stringResource(R.string.rdp_retry), onAction = { if (!busy) reload++ })
                }
                Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Button(modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.accent, contentColor = Color.White), enabled = !busy && !clearingCredentials && selectedPort != null && authorizedPort && user.isNotBlank() && password.isNotEmpty() && target?.optBoolean("available") == true && error.isEmpty(), onClick = {
                    val connectionPort = selectedPort ?: return@Button
                    busy = true
                    scope.launch {
                        val result = CoreClient.call("POST", "/v1/remote/rdp/prepare", JSONObject().put("device_key", target!!.getString("device_key")).put("port", connectionPort).put("copy_files", allowFileCopy))
                        if (!result.ok) { busy = false; error = result.error(failed); return@launch }
                        val identity = credentialScope
                        val currentIdentity = RdpCredentialStore.scope(CoreClient.call("GET", "/v1/state").json(), BuildConfig.BFF_URL)
                        if (identity == null || currentIdentity != identity) {
                            CoreClient.call("POST", "/v1/remote/rdp/close", JSONObject().put("token", result.json().getString("token")))
                            busy = false; password = ""; error = failed; return@launch
                        }
                        if (!rememberPassword) {
                            val removed = withContext(Dispatchers.IO) { runCatching { store.forget(identity, target!!.getString("device_key"), connectionPort) } }
                            if (removed.isFailure) credentialMessage = storageFailed
                            else saved = false
                        }
                        pendingPort = connectionPort
                        portPrefs.edit().putInt(store.file(identity, target!!.getString("device_key")).name, connectionPort).apply()
                        pendingSave = if (rememberPassword) RdpCredentials(user.trim(), domain.trim(), password) else null
                        lastPlayAudio = playAudio
                        val (vw, vh) = initialViewport()
                        val connection = RdpSession(result.json(), quality, hardware, playAudio, resolveScale(quality),
                            resources.displayMetrics.density.takeIf { scaleOption == RdpScale.AUTO }, vw, vh)
                        playAudio = false
                        fileClipboard = false
                        session = connection
                        active = connection
                        connection.start(user.trim(), domain.trim(), password)
                        if (!resumed) connection.background()
                        password = ""
                    }
                }) {
                    if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                    else net.calabi.app.ui.Glyph(R.drawable.ic_monitor, Color.White, 20.dp)
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(if (busy) R.string.rdp_connecting else R.string.rdp_connect))
                }
                }
            }
            if (connectionOptions) ModalBottomSheet(modifier = Modifier.statusBarsPadding(), onDismissRequest = { connectionOptions = false }, containerColor = Palette.ground,
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.rdp_connection_options), style = Styles.section, modifier = Modifier.weight(1f))
                        RdpIconControl(R.drawable.ic_close, stringResource(R.string.mobile_dismiss), onClick = { connectionOptions = false })
                    }
                Text(stringResource(R.string.rdp_quality), style = Styles.section)
                FlowRow(Modifier.fillMaxWidth()) {
                    RdpQuality.entries.forEach { option ->
                        FilterChip(selected = quality == option, enabled = !busy, onClick = {
                            quality = option; displayPrefs.edit().putInt("quality", option.ordinal).apply()
                        }, label = { Text(stringResource(option.title)) }, modifier = Modifier.padding(end = 8.dp).heightIn(min = 48.dp))
                    }
                }
                Text(stringResource(R.string.rdp_quality_hint), style = Styles.hint)
                if (quality == RdpQuality.ADAPTIVE) Text(stringResource(R.string.rdp_quality_adaptive_hint), style = Styles.hint)
                Text(stringResource(R.string.rdp_scale), style = Styles.section)
                FlowRow(Modifier.fillMaxWidth()) {
                    RdpScale.entries.forEach { option ->
                        FilterChip(selected = scaleOption == option, enabled = !busy, onClick = {
                            scaleOption = option; displayPrefs.edit().putInt("scale", option.ordinal).apply()
                        }, label = { Text(stringResource(option.title)) }, modifier = Modifier.padding(end = 8.dp).heightIn(min = 48.dp))
                    }
                }
                Text(stringResource(R.string.rdp_scale_hint), style = Styles.hint)
                Row {
                    Checkbox(checked = hardware && quality != RdpQuality.ECONOMY, enabled = !busy && quality != RdpQuality.ECONOMY && RdpHardware.decoder.isNotEmpty(), onCheckedChange = {
                        hardware = it; displayPrefs.edit().putBoolean("hardware", it).apply()
                    })
                    Text(stringResource(R.string.rdp_hardware_prefer), modifier = Modifier.weight(1f).padding(top = 12.dp))
                }
                Text(stringResource(R.string.rdp_hardware_hint), style = Styles.hint)
                OutlinedTextField(value = domain, enabled = !busy, onValueChange = { domain = it }, label = { Text(stringResource(R.string.rdp_domain)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }

    @Composable
    private fun RdpStatisticsOverlay(running: RdpSession, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
        val graphics by running.graphics.collectAsState()
        val activeQuality by running.currentQuality.collectAsState()
        var sample by remember(running) { mutableStateOf(LongArray(0)) }
        var rates by remember(running) { mutableStateOf<RdpRates?>(null) }
        LaunchedEffect(running) {
            while (true) {
                val next = running.statistics()
                rates = RdpRates.between(sample, next)
                sample = next
                delay(1000)
            }
        }
        Surface(
            modifier = modifier
                .widthIn(min = 164.dp, max = 212.dp)
                .consumeControlTouches(),
            shape = RoundedCornerShape(8.dp),
            color = Color(0xD9111C2E),
            border = BorderStroke(1.dp, Color(0xFF405777)),
            shadowElevation = 6.dp,
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.rdp_statistics),
                        color = Color(0xFFE3EAF8),
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .clickable(role = Role.Button, onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = stringResource(R.string.rdp_info_close),
                            tint = Color(0xFFAEBFD7),
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
                HorizontalDivider(color = Color(0xFF293951), thickness = 1.dp)
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    RdpInfoRow(
                        label = stringResource(R.string.rdp_info_resolution),
                        value = if (sample.size >= 2) RdpRates.formatResolution(sample[0], sample[1]) else "—",
                    )
                    RdpInfoRow(
                        label = stringResource(R.string.rdp_info_fps),
                        value = RdpRates.formatFps(rates?.framesPerSecond),
                    )
                    RdpInfoRow(
                        label = stringResource(R.string.rdp_info_bitrate),
                        value = RdpRates.formatBitrate(rates?.megabitsPerSecond),
                    )
                    RdpInfoRow(
                        label = stringResource(R.string.rdp_quality),
                        value = stringResource(activeQuality.title),
                    )
                    RdpInfoRow(
                        label = stringResource(R.string.rdp_info_graphics),
                        value = stringResource(
                            when (graphics) {
                                1 -> R.string.rdp_graphics_gfx
                                2 -> R.string.rdp_graphics_hardware
                                3 -> R.string.rdp_graphics_fallback
                                else -> R.string.rdp_info_graphics_classic
                            },
                        ),
                    )
                    RdpInfoRow(
                        label = stringResource(R.string.rdp_info_duration),
                        value = RdpRates.formatDuration(sample.getOrNull(7)),
                    )
                }
            }
        }
    }

    @Composable
    private fun RdpInfoRow(label: String, value: String) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                color = Color(0xFF9BB1CF),
                fontSize = 10.sp,
                lineHeight = 13.sp,
                maxLines = 1,
            )
            Text(
                text = value,
                color = Color(0xFFE3EAF8),
                fontSize = 10.sp,
                lineHeight = 13.sp,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
