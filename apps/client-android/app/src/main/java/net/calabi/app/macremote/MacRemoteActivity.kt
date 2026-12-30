package net.calabi.app.macremote

import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Animatable
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.calabi.app.BuildConfig
import net.calabi.app.CoreClient
import net.calabi.app.R
import net.calabi.app.rdp.RdpCredentialStore
import net.calabi.app.rdp.RdpFloatingHandle
import net.calabi.app.rdp.RdpHardware
import net.calabi.app.rdp.RdpIconControl
import net.calabi.app.rdp.RdpImeLayout
import net.calabi.app.rdp.RdpQuality
import net.calabi.app.rdp.RdpRecent
import net.calabi.app.rdp.RdpRecentStore
import net.calabi.app.rdp.RdpScale
import net.calabi.app.rdp.consumeControlTouches
import net.calabi.app.ui.CalabiTheme
import net.calabi.app.ui.Glyph
import net.calabi.app.ui.InlineNotice
import net.calabi.app.ui.NoticeTone
import net.calabi.app.ui.Palette
import net.calabi.app.ui.Styles
import org.json.JSONObject

/** Mac remote control activity matching Windows RDP UX: portrait sign-in, frosted-glass drawer, 44dp IME helper bar, adaptive virtual display. */
class MacRemoteActivity : ComponentActivity() {
    companion object {
        private var current = java.lang.ref.WeakReference<MacRemoteActivity>(null)
    }

    private var activeSession: MacSession? = null
    private var activeView: MacRemoteView? = null
    private var desktopPresentation = false
    private var resumed by mutableStateOf(false)
    private var windowFocused by mutableStateOf(false)

    /** The computer runs Windows: the high frame rate session. */
    private var windows = false
    private fun named(id: Int): Int = WinStrings.of(windows, id)
    private val remoteApi: String get() = if (windows) "/v1/remote/win-native" else "/v1/remote/mac"
    private val recentKind: String get() = if (windows) "win" else "mac"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        current.get()?.takeIf { it !== this }?.let {
            it.activeSession?.close()
            it.finish()
        }
        current = java.lang.ref.WeakReference(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val overlay = intent.getStringExtra("overlay").orEmpty()
        windows = intent.getBooleanExtra("windows", false)
        val deviceKey = intent.getStringExtra("device_key").orEmpty()
        val deviceName = intent.getStringExtra("device_name").orEmpty()
        setContent { CalabiTheme { Screen(overlay, deviceKey, deviceName) } }
    }

    @Suppress("DEPRECATION")
    private fun enterFullscreen() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    @android.annotation.SuppressLint("SourceLockedOrientationActivity")
    @Suppress("DEPRECATION")
    private fun showLoginPresentation() {
        desktopPresentation = false
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    @android.annotation.SuppressLint("SourceLockedOrientationActivity")
    private fun showDesktopPresentation(portrait: Boolean) {
        desktopPresentation = true
        requestedOrientation = if (portrait) ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
        else ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
        enterFullscreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        windowFocused = hasFocus
        if (hasFocus && desktopPresentation) enterFullscreen()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        activeView?.let { v -> v.post { v.refreshRemoteViewport() } }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (desktopPresentation) enterFullscreen()
        activeSession?.foreground()
    }

    override fun onPause() {
        resumed = false
        activeView?.releaseModifiers()
        if (isFinishing) activeSession?.close() else activeSession?.background()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(window.decorView.windowToken, 0)
        activeView?.clearInputFocus()
        super.onPause()
    }

    override fun onDestroy() {
        activeSession?.close()
        activeSession = null
        activeView = null
        super.onDestroy()
    }

    private fun computeInitialViewport(targetPortrait: Boolean): Pair<Int, Int> {
        var realW = resources.displayMetrics.widthPixels
        var realH = resources.displayMetrics.heightPixels
        var cLeft = 0
        var cTop = 0
        var cRight = 0
        var cBottom = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            realW = metrics.bounds.width()
            realH = metrics.bounds.height()
            metrics.windowInsets.displayCutout?.let { dc ->
                cLeft = dc.safeInsetLeft
                cTop = dc.safeInsetTop
                cRight = dc.safeInsetRight
                cBottom = dc.safeInsetBottom
            }
        } else {
            val size = android.graphics.Point()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay?.getRealSize(size)
            if (size.x > 0) realW = size.x
            if (size.y > 0) realH = size.y
            ViewCompat.getRootWindowInsets(window.decorView)?.displayCutout?.let { dc ->
                cLeft = dc.safeInsetLeft
                cTop = dc.safeInsetTop
                cRight = dc.safeInsetRight
                cBottom = dc.safeInsetBottom
            }
        }
        val currentlyPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        return RdpImeLayout.initialViewportSize(
            realWidth = realW,
            realHeight = realH,
            currentlyPortrait = currentlyPortrait,
            targetPortrait = targetPortrait,
            cutoutLeft = cLeft,
            cutoutTop = cTop,
            cutoutRight = cRight,
            cutoutBottom = cBottom,
            topCornerClearancePx = 0,
        )
    }

    @OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
    @Composable
    private fun Screen(overlay: String, initialKey: String, initialName: String) {
        val scope = rememberCoroutineScope()
        val displayPrefs = remember { getSharedPreferences("mac-remote-display", MODE_PRIVATE) }
        val credStore = remember { RemoteCredentials(this, windows) }
        val recentStore = remember { RdpRecentStore(this) }
        var target by remember { mutableStateOf<JSONObject?>(null) }
        var credentialScope by remember { mutableStateOf<String?>(null) }
        var needsMesh by remember { mutableStateOf(false) }
        var loadError by remember { mutableStateOf("") }
        var credentialMessage by remember { mutableStateOf("") }
        var account by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        var rememberPassword by remember { mutableStateOf(false) }
        var allowFileCopy by remember { mutableStateOf(true) }
        var playAudio by remember { mutableStateOf(false) }
        var savedCredentials by remember { mutableStateOf(false) }
        var clearingCredentials by remember { mutableStateOf(false) }
        var pendingSave by remember { mutableStateOf<MacCredentials?>(null) }
        var connectionOptions by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var session by remember { mutableStateOf<MacSession?>(null) }
        var remoteView by remember { mutableStateOf<MacRemoteView?>(null) }

        var preferredPortrait by remember { mutableStateOf(displayPrefs.getBoolean("portrait", false)) }
        var trackpad by remember { mutableStateOf(displayPrefs.getBoolean("trackpad", false)) }
        var autoKeyboard by remember { mutableStateOf(displayPrefs.getBoolean("auto_keyboard", true)) }
        var hardware by remember { mutableStateOf(displayPrefs.getBoolean("hardware", true)) }
        var quality by remember { mutableStateOf(RdpQuality.from(displayPrefs.getInt("quality", RdpQuality.ADAPTIVE.ordinal))) }
        var scaleOption by remember { mutableStateOf(RdpScale.from(displayPrefs.getInt("scale", RdpScale.AUTO.ordinal))) }
        var targetFps by remember { mutableIntStateOf(MacSession.sanitizeFps(displayPrefs.getInt("mac_fps", 60))) }
        var videoPref by remember { mutableStateOf(MacSession.sanitizeVideoPreference(displayPrefs.getString("mac_video_codec", "auto"))) }
        var codecWarning by remember { mutableStateOf<String?>(null) }
        var fabRight by remember { mutableStateOf(displayPrefs.getBoolean("fab_right", true)) }
        var fabYFraction by remember { mutableFloatStateOf(displayPrefs.getFloat("fab_y", 0.82f)) }

        var drawerOpen by remember { mutableStateOf(false) }
        var drawerGestures by remember { mutableStateOf(false) }
        var statistics by remember { mutableStateOf(false) }
        var unlockDialogOpen by remember { mutableStateOf(false) }
        var unlockPassword by remember { mutableStateOf("") }
        var confirmDisconnect by remember { mutableStateOf(false) }
        var confirmFps120 by remember { mutableStateOf(false) }
        var zoom by remember { mutableFloatStateOf(1f) }
        var modifiers by remember { mutableLongStateOf(0L) }
        var reload by remember { mutableIntStateOf(0) }

        val serviceFailed = stringResource(R.string.remote_service_failed)
        val storageFailed = stringResource(R.string.rdp_credentials_failed)
        LaunchedEffect(overlay, initialKey, reload) {
            loadError = ""
            needsMesh = false
            target = null
            password = ""
            savedCredentials = false
            rememberPassword = false
            val state = CoreClient.call("GET", "/v1/state")
            if (!state.ok) {
                loadError = serviceFailed
                return@LaunchedEffect
            }
            credentialScope = RdpCredentialStore.scope(state.json(), BuildConfig.BFF_URL)
            if (!state.json().optBoolean("connected")) {
                needsMesh = true
                return@LaunchedEffect
            }
            val res = CoreClient.call("GET", "$remoteApi/targets")
            val items = res.json().optJSONArray("items")
            if (!res.ok || !res.json().optBoolean("available") || items == null) {
                loadError = serviceFailed
                return@LaunchedEffect
            }
            target = (0 until items.length()).map { items.getJSONObject(it) }.firstOrNull {
                it.optString("overlay") == overlay && (initialKey.isBlank() || it.optString("device_key") == initialKey)
            }
            if (target?.optBoolean("available") != true) {
                loadError = getString(named(R.string.mac_remote_target_unavailable))
            }
            if (intent.hasExtra("credential_scope") && intent.getStringExtra("credential_scope") != credentialScope) {
                target = null
                loadError = getString(R.string.rdp_identity_changed)
            }
        }
        LaunchedEffect(needsMesh) {
            while (needsMesh) {
                delay(2000)
                val state = CoreClient.call("GET", "/v1/state")
                if (state.ok && state.json().optBoolean("connected")) {
                    reload++
                    break
                }
            }
        }

        val resolvedDeviceKey = target?.optString("device_key").orEmpty().ifBlank { initialKey }
        val accountPrefs = remember { getSharedPreferences("mac-remote-accounts", MODE_PRIVATE) }
        LaunchedEffect(credentialScope, resolvedDeviceKey, target) {
            credentialMessage = ""
            val identity = credentialScope
            if (identity != null && resolvedDeviceKey.isNotBlank() && target?.optBoolean("available") == true) {
                val loaded = withContext(Dispatchers.IO) { runCatching { credStore.load(identity, resolvedDeviceKey) } }
                loaded.onSuccess { creds ->
                    if (creds != null) {
                        account = creds.account
                        password = creds.password
                        rememberPassword = true
                        savedCredentials = true
                    } else if (account.isBlank()) {
                        account = accountPrefs.getString(resolvedDeviceKey, "").orEmpty()
                    }
                }.onFailure {
                    credentialMessage = storageFailed
                }
            } else if (account.isBlank() && resolvedDeviceKey.isNotBlank()) {
                account = accountPrefs.getString(resolvedDeviceKey, "").orEmpty()
            }
        }

        val currentSession = session
        if (currentSession == null) {
            LaunchedEffect(Unit) { showLoginPresentation() }
            val title = target?.optString("name")?.ifBlank { null } ?: initialName.ifBlank { overlay }

            Column(Modifier.fillMaxSize().background(Palette.ground).safeDrawingPadding().imePadding()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RdpIconControl(R.drawable.ic_chevron_left, stringResource(R.string.back), enabled = !busy, onClick = { finish() })
                    Text(stringResource(R.string.remote_login), modifier = Modifier.weight(1f))
                    RdpIconControl(R.drawable.ic_rdp_sliders, stringResource(R.string.rdp_connection_options), enabled = !busy, onClick = { connectionOptions = true })
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    RemoteDeviceHeader(title, overlay, windows, needsMesh)
                    if (windows) RemoteModeSwitch(overlay, frame = true, enabled = !busy)
                    OutlinedTextField(
                        shape = RoundedCornerShape(12.dp),
                        value = account,
                        enabled = !busy,
                        onValueChange = { account = it },
                        label = { Text(stringResource(named(R.string.mac_remote_account))) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        shape = RoundedCornerShape(12.dp),
                        value = password,
                        enabled = !busy,
                        onValueChange = { password = it },
                        label = { Text(stringResource(R.string.login_password)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    RemoteOptions {
                        RemoteOption(
                            stringResource(R.string.rdp_remember_password),
                            rememberPassword,
                            enabled = !busy && !clearingCredentials && credentialScope != null,
                            onChange = { rememberPassword = it },
                        ) {
                            if (savedCredentials) {
                                TextButton(
                                    enabled = !busy && !clearingCredentials && credentialScope != null && resolvedDeviceKey.isNotBlank(),
                                    onClick = {
                                        val identity = credentialScope ?: return@TextButton
                                        clearingCredentials = true
                                        scope.launch {
                                            try {
                                                val result = withContext(Dispatchers.IO) { runCatching { credStore.forget(identity, resolvedDeviceKey) } }
                                                if (result.isSuccess) {
                                                    savedCredentials = false
                                                    rememberPassword = false
                                                    password = ""
                                                    credentialMessage = ""
                                                } else {
                                                    credentialMessage = storageFailed
                                                }
                                            } finally {
                                                clearingCredentials = false
                                            }
                                        }
                                    },
                                ) {
                                    Text(stringResource(R.string.rdp_clear_credentials))
                                }
                            }
                        }
                        if (BuildConfig.FILE_TRANSFER_ENABLED) {
                            RemoteOption(stringResource(R.string.rdp_allow_file_copy), allowFileCopy, enabled = !busy, onChange = { allowFileCopy = it })
                        }
                        RemoteOption(stringResource(R.string.rdp_play_audio), playAudio, enabled = !busy, onChange = { playAudio = it })
                    }
                    if (playAudio) Text(stringResource(R.string.remote_sound_moves_here), style = Styles.hint)

                    Text(stringResource(named(R.string.mac_remote_login_hint)), style = Styles.hint)
                    if (credentialMessage.isNotEmpty()) InlineNotice(credentialMessage, tone = NoticeTone.Error)
                    if (loadError.isNotBlank()) {
                        InlineNotice(
                            message = loadError,
                            tone = NoticeTone.Error,
                            actionIcon = R.drawable.ic_refresh,
                            actionLabel = stringResource(R.string.rdp_retry),
                            onAction = { if (!busy) reload++ },
                        )
                    }
                }
                Column(Modifier.fillMaxWidth().padding(20.dp)) {
                    Button(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Palette.accent, contentColor = Color.White),
                        enabled = !busy && !clearingCredentials && target?.optBoolean("available") == true && account.isNotBlank() && password.isNotEmpty() && loadError.isEmpty(),
                        onClick = {
                            val key = target?.optString("device_key").orEmpty()
                            if (key.isBlank()) return@Button
                            busy = true
                            loadError = ""
                            val acct = account.trim()
                            val pw = password
                            accountPrefs.edit().putString(key, acct).apply()
                            scope.launch {
                                val prep = CoreClient.call("POST", "$remoteApi/prepare", JSONObject().put("device_key", key))
                                if (!prep.ok) {
                                    busy = false
                                    loadError = prep.error(serviceFailed)
                                    return@launch
                                }
                                val identity = credentialScope
                                val currentIdentity = RdpCredentialStore.scope(CoreClient.call("GET", "/v1/state").json(), BuildConfig.BFF_URL)
                                if (identity == null || currentIdentity != identity) {
                                    CoreClient.call("POST", "$remoteApi/close", JSONObject().put("token", prep.json().getString("token")))
                                    busy = false
                                    password = ""
                                    loadError = serviceFailed
                                    return@launch
                                }
                                if (!rememberPassword) {
                                    val removed = withContext(Dispatchers.IO) { runCatching { credStore.forget(identity, key) } }
                                    if (removed.isFailure) credentialMessage = storageFailed
                                    else savedCredentials = false
                                }
                                pendingSave = if (rememberPassword) MacCredentials(acct, pw) else null
                                val (vw, vh) = computeInitialViewport(preferredPortrait)
                                val created = MacSession(
                                    prepared = prep.json(),
                                    clientName = Build.MODEL.ifBlank { "Calabi Android" },
                                    initialQuality = quality,
                                    initialScale = scaleOption,
                                    initialFps = targetFps,
                                    initialVideoPreference = videoPref,
                                    preferHardware = hardware && quality != RdpQuality.ECONOMY,
                                    audioWanted = playAudio,
                                    filesWanted = BuildConfig.FILE_TRANSFER_ENABLED && allowFileCopy,
                                    displayDensity = resources.displayMetrics.density,
                                    initialViewportWidth = vw,
                                    initialViewportHeight = vh,
                                )
                                busy = false
                                password = ""
                                drawerOpen = false
                                drawerGestures = false
                                statistics = false
                                zoom = 1f
                                modifiers = 0L
                                activeSession = created
                                session = created
                                created.start(acct, pw)
                            }
                        },
                    ) {
                        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                        else Glyph(if (windows) R.drawable.ic_monitor else R.drawable.ic_laptop, Color.White, 20.dp)
                        Spacer(Modifier.size(8.dp))
                        Text(stringResource(if (busy) named(R.string.mac_remote_connecting) else R.string.rdp_connect))
                    }
                }
            }

            if (connectionOptions) {
                ModalBottomSheet(
                    modifier = Modifier.statusBarsPadding(),
                    onDismissRequest = { connectionOptions = false },
                    containerColor = Palette.ground,
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .imePadding()
                            .verticalScroll(rememberScrollState())
                            .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.rdp_connection_options), style = Styles.section, modifier = Modifier.weight(1f))
                            RdpIconControl(R.drawable.ic_close, stringResource(R.string.mobile_dismiss), onClick = { connectionOptions = false })
                        }
                        Text(stringResource(R.string.rdp_quality), style = Styles.section)
                        FlowRow(Modifier.fillMaxWidth()) {
                            RdpQuality.entries.forEach { option ->
                                FilterChip(
                                    selected = quality == option,
                                    enabled = !busy,
                                    onClick = {
                                        quality = option
                                        displayPrefs.edit().putInt("quality", option.ordinal).apply()
                                    },
                                    label = { Text(stringResource(option.title)) },
                                    modifier = Modifier.padding(end = 8.dp).heightIn(min = 48.dp),
                                )
                            }
                        }
                        Text(stringResource(R.string.rdp_quality_hint), style = Styles.hint)
                        if (quality == RdpQuality.ADAPTIVE) Text(stringResource(R.string.rdp_quality_adaptive_hint), style = Styles.hint)
                        Text(stringResource(R.string.rdp_scale), style = Styles.section)
                        FlowRow(Modifier.fillMaxWidth()) {
                            RdpScale.entries.forEach { option ->
                                FilterChip(
                                    selected = scaleOption == option,
                                    enabled = !busy,
                                    onClick = {
                                        scaleOption = option
                                        displayPrefs.edit().putInt("scale", option.ordinal).apply()
                                    },
                                    label = { Text(stringResource(option.title)) },
                                    modifier = Modifier.padding(end = 8.dp).heightIn(min = 48.dp),
                                )
                            }
                        }
                        Text(stringResource(R.string.rdp_scale_hint), style = Styles.hint)
                        Text(stringResource(R.string.rdp_info_fps), style = Styles.section)
                        FlowRow(Modifier.fillMaxWidth()) {
                            MacSession.FPS_OPTIONS.forEach { option ->
                                FilterChip(
                                    selected = targetFps == option,
                                    enabled = !busy,
                                    onClick = {
                                        targetFps = option
                                        displayPrefs.edit().putInt("mac_fps", option).apply()
                                    },
                                    label = { Text("$option fps") },
                                    modifier = Modifier.padding(end = 8.dp).heightIn(min = 48.dp),
                                )
                            }
                        }
                        Text(stringResource(R.string.mac_remote_codec), style = Styles.section)
                        FlowRow(Modifier.fillMaxWidth()) {
                            MacSession.CODEC_OPTIONS.forEach { option ->
                                val label = if (option == "auto") {
                                    stringResource(R.string.mac_remote_codec_auto)
                                } else {
                                    MacSession.formatCodecLabel(option)
                                }
                                FilterChip(
                                    selected = videoPref == option,
                                    enabled = !busy,
                                    onClick = {
                                        videoPref = option
                                        displayPrefs.edit().putString("mac_video_codec", option).apply()
                                    },
                                    label = { Text(label) },
                                    modifier = Modifier.padding(end = 8.dp).heightIn(min = 48.dp),
                                )
                            }
                        }
                        Row {
                            Checkbox(
                                checked = hardware && quality != RdpQuality.ECONOMY,
                                enabled = !busy && quality != RdpQuality.ECONOMY && RdpHardware.decoder.isNotEmpty(),
                                onCheckedChange = {
                                    hardware = it
                                    displayPrefs.edit().putBoolean("hardware", it).apply()
                                },
                            )
                            Text(stringResource(R.string.rdp_hardware_prefer), modifier = Modifier.weight(1f).padding(top = 12.dp))
                        }
                        Text(stringResource(R.string.rdp_hardware_hint), style = Styles.hint)
                    }
                }
            }
            return
        }

        val sessionState by currentSession.state.collectAsState()
        val videoSize by currentSession.videoSize.collectAsState()
        val firstFrame by currentSession.firstFrame.collectAsState()
        val locked by currentSession.locked.collectAsState()
        val lidClosed by currentSession.lidClosed.collectAsState()
        val cover by currentSession.cover.collectAsState()
        val signInStep by currentSession.signInStep.collectAsState()
        val unlockNotice by currentSession.unlockNotice.collectAsState()
        val virtualOk by currentSession.virtualOk.collectAsState()
        val clipboardOk by currentSession.clipboardOk.collectAsState()
        val remoteClipboard by currentSession.remoteClipboard.collectAsState()
        val audioNotice by currentSession.audioNotice.collectAsState()
        val displays by currentSession.displays.collectAsState()
        val videoProtocol by currentSession.videoProtocolFlow.collectAsState()
        val activeVideoCodec by currentSession.activeVideoCodec.collectAsState()
        val screenChoice by currentSession.screenChoice.collectAsState()
        val activeDisplayId by currentSession.activeDisplayId.collectAsState()
        val loginPicture by currentSession.loginPicture.collectAsState()
        val loginLit by currentSession.loginLit.collectAsState()
        val sessionReady = sessionState is MacSessionState.Active
        val isManualLogin = (sessionState as? MacSessionState.LoginWindow)?.phase == MacLoginPhase.MANUAL
        val canInteract = (sessionReady && !cover) || isManualLogin
        val targetTitle = target?.optString("name")?.ifBlank { null } ?: initialName.ifBlank { overlay }

        LaunchedEffect(sessionState, preferredPortrait) {
            if (sessionState is MacSessionState.Active || sessionState is MacSessionState.LoginWindow) {
                showDesktopPresentation(preferredPortrait)
            }
        }
        LaunchedEffect(loginPicture, remoteView) {
            remoteView?.setLoginBitmap(loginPicture)
        }
        LaunchedEffect(sessionState) {
            if (sessionState is MacSessionState.Active) {
                val identity = credentialScope
                val key = target?.optString("device_key").orEmpty()
                val name = target?.optString("name")?.ifBlank { null } ?: initialName.ifBlank { overlay }
                if (identity != null && key.isNotBlank()) {
                    val rec = RdpRecent(key, name, overlay, currentSession.port, System.currentTimeMillis(), kind = recentKind)
                    withContext(Dispatchers.IO) {
                        runCatching {
                            check(RdpCredentialStore.scope(CoreClient.callBlocking("GET", "/v1/state").json(), BuildConfig.BFF_URL) == identity)
                            recentStore.record(identity, rec)
                        }
                    }
                }
                val toSave = pendingSave
                pendingSave = null
                if (toSave != null && identity != null && key.isNotBlank()) {
                    val res = withContext(Dispatchers.IO) {
                        runCatching {
                            check(RdpCredentialStore.scope(CoreClient.callBlocking("GET", "/v1/state").json(), BuildConfig.BFF_URL) == identity)
                            credStore.save(identity, key, toSave)
                        }
                    }
                    if (res.isSuccess) savedCredentials = true
                    else credentialMessage = storageFailed
                }
            } else if (sessionState is MacSessionState.Failed || sessionState is MacSessionState.Ended) {
                pendingSave = null
            }
        }
        LaunchedEffect(currentSession, sessionReady, firstFrame, cover, locked, resumed) {
            if (!sessionReady || !firstFrame || cover || locked || !resumed) return@LaunchedEffect
            val identity = credentialScope ?: return@LaunchedEffect
            val key = target?.optString("device_key").orEmpty()
            if (key.isBlank()) return@LaunchedEffect
            val name = target?.optString("name")?.ifBlank { null } ?: initialName.ifBlank { overlay }
            delay(3_000L)
            while (sessionReady && resumed) {
                val bmp = remoteView?.captureThumbnail()
                if (bmp != null) {
                    val rec = RdpRecent(key, name, overlay, currentSession.port, System.currentTimeMillis(), kind = recentKind)
                    withContext(Dispatchers.IO) {
                        runCatching { recentStore.savePreview(identity, rec, bmp) }
                    }
                    bmp.recycle()
                }
                delay(15_000L)
            }
        }
        LaunchedEffect(videoSize, remoteView) {
            if (videoSize.first > 0 && videoSize.second > 0) {
                remoteView?.setVideoSize(videoSize.first, videoSize.second)
            }
        }
        LaunchedEffect(unlockNotice) {
            if (unlockNotice != null) {
                delay(4_500L)
                currentSession.clearUnlockNotice()
            }
        }

        // Bidirectional text clipboard sync.
        val clipboardManager = remember { getSystemService(CLIPBOARD_SERVICE) as ClipboardManager }
        val clipboardReady = sessionReady && !cover && !locked && clipboardOk
        val filesOk by currentSession.filesOk.collectAsState()
        val transferState by currentSession.transferState.collectAsState()
        val imeFocus by currentSession.imeFocus.collectAsState()
        val filesReady = sessionReady && !cover && !locked && filesOk
        val clipImageOk by currentSession.clipImageOk.collectAsState()
        val imageReady = sessionReady && !cover && !locked && if (windows) clipImageOk else filesOk
        var lastTapAtMs by remember(currentSession) { mutableLongStateOf(0L) }
        var handledTapSeq by remember(currentSession) { mutableLongStateOf(0L) }
        var autoOpenedKeyboard by remember(currentSession) { mutableStateOf(false) }
        var pendingAutoHideJob by remember(currentSession) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
        var selectedImage by remember(currentSession) { mutableStateOf<android.net.Uri?>(null) }
        var sendFileDialog by remember(currentSession) { mutableStateOf(false) }
        var launchFilePicker by remember(currentSession) { mutableStateOf(false) }
        val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { selectedImage = it }
        LaunchedEffect(resumed, imageReady, selectedImage) {
            val uri = selectedImage
            if (resumed && imageReady && uri != null) {
                selectedImage = null
                currentSession.pasteImage(contentResolver, uri)
            }
        }
        LaunchedEffect(transferState.seq) {
            if (transferState.isImage && transferState.phase == MacTransferPhase.FAILED) {
                val msg = if (transferState.reason == "invalid_image") R.string.rdp_clip_image_invalid else R.string.rdp_file_copy_failed
                net.calabi.app.ui.toast(this@MacRemoteActivity, getString(msg))
            }
        }
        if (currentSession.filesWanted) {
            MacFileTransferUi(
                session = currentSession,
                visible = sendFileDialog,
                launchPicker = launchFilePicker,
                onPickerLaunched = { launchFilePicker = false },
                onDismiss = { sendFileDialog = false; launchFilePicker = false },
            )
        }
        var lastAppliedClipSeq by remember(currentSession) { mutableLongStateOf(0L) }
        LaunchedEffect(currentSession, remoteClipboard, resumed) {
            val item = remoteClipboard ?: return@LaunchedEffect
            if (!resumed || item.first <= lastAppliedClipSeq) return@LaunchedEffect
            lastAppliedClipSeq = item.first
            runCatching {
                clipboardManager.setPrimaryClip(ClipData.newPlainText("Calabi", item.second))
            }
        }
        DisposableEffect(currentSession, clipboardReady, resumed, windowFocused) {
            if (!clipboardReady || !resumed || !windowFocused) {
                onDispose {}
            } else {
                fun offerCurrent() {
                    runCatching {
                        val clip = clipboardManager.primaryClip
                        val text = if (clip != null && clip.itemCount > 0) {
                            clip.getItemAt(0).coerceToText(this@MacRemoteActivity)?.toString()
                        } else null
                        if (!text.isNullOrEmpty()) currentSession.offerClipboard(text)
                    }
                }
                offerCurrent()
                val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
                    if (resumed && windowFocused) offerCurrent()
                }
                clipboardManager.addPrimaryClipChangedListener(clipListener)
                onDispose {
                    clipboardManager.removePrimaryClipChangedListener(clipListener)
                }
            }
        }

        // Exact same IME overlap tracking as RdpActivity (fixes Android 10 EMUI + Android 11+ double-padding).
        val density = LocalDensity.current
        var windowTopPx by remember { mutableIntStateOf(0) }
        var windowHeightPx by remember { mutableIntStateOf(0) }
        var contentBottomPx by remember { mutableIntStateOf(0) }
        var visibleBottomPx by remember { mutableIntStateOf(0) }
        var legacyImeVisible by remember { mutableStateOf(false) }
        val contentView = LocalView.current
        DisposableEffect(contentView, resumed, windowFocused) {
            val decor = window.decorView
            val rect = android.graphics.Rect()
            val decorLocation = IntArray(2)
            val contentLocation = IntArray(2)
            fun updateImeOverlap() {
                if (resumed && windowFocused && contentView.isShown) {
                    decor.getWindowVisibleDisplayFrame(rect)
                    decor.getLocationOnScreen(decorLocation)
                    contentView.getLocationOnScreen(contentLocation)
                    windowTopPx = decorLocation[1]
                    windowHeightPx = decor.height
                    contentBottomPx = contentLocation[1] + contentView.height
                    visibleBottomPx = rect.bottom
                    legacyImeVisible = RdpImeLayout.legacyBottomPadding(
                        decorLocation[1], decor.height,
                        decorLocation[1] + decor.height, rect.bottom,
                    ) > 0
                } else {
                    legacyImeVisible = false
                    windowHeightPx = 0
                }
            }
            val observer = contentView.viewTreeObserver
            val listener = android.view.ViewTreeObserver.OnPreDrawListener {
                updateImeOverlap()
                true
            }
            observer.addOnPreDrawListener(listener)
            val refresh = Runnable {
                ViewCompat.requestApplyInsets(contentView)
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
        val layoutDirection = LocalLayoutDirection.current
        val safeLeftPx = WindowInsets.safeDrawing.getLeft(density, layoutDirection)
        val safeRightPx = WindowInsets.safeDrawing.getRight(density, layoutDirection)
        val safeTopPx = WindowInsets.safeDrawing.getTop(density)
        val safeBottomPx = WindowInsets.safeDrawing.getBottom(density)
        val useLegacyImeFallback = Build.VERSION.SDK_INT < Build.VERSION_CODES.R
        val imeBarThresholdPx = with(density) { 16.dp.roundToPx() }
        val imeFadeRangePx = with(density) { 48.dp.toPx() }
        val keyboardVisible = insetImePx >= imeBarThresholdPx || (useLegacyImeFallback && legacyImeVisible)
        LaunchedEffect(keyboardVisible) {
            if (!keyboardVisible) {
                autoOpenedKeyboard = false
                pendingAutoHideJob?.cancel()
                pendingAutoHideJob = null
            }
        }
        LaunchedEffect(imeFocus.eventSeq, autoKeyboard, sessionReady, cover, locked, drawerOpen, resumed) {
            // Says why the keyboard did or did not open; flags only, nothing typed.
            android.util.Log.i(
                "CalabiFocus",
                "seq=${imeFocus.tapSeq} handled=$handledTapSeq editing=${imeFocus.editing} " +
                    "tapAgo=${android.os.SystemClock.uptimeMillis() - lastTapAtMs} auto=$autoKeyboard " +
                    "ready=$sessionReady cover=$cover locked=$locked drawer=$drawerOpen resumed=$resumed " +
                    "shown=$keyboardVisible hardware=${net.calabi.app.rdp.RdpHardwareKeyboard.isConnected(this@MacRemoteActivity)}",
            )
            if (!resumed || !sessionReady || cover || locked || drawerOpen) {
                pendingAutoHideJob?.cancel()
                pendingAutoHideJob = null
                return@LaunchedEffect
            }
            if (!autoKeyboard || net.calabi.app.rdp.RdpHardwareKeyboard.isConnected(this@MacRemoteActivity)) {
                return@LaunchedEffect
            }
            val now = android.os.SystemClock.uptimeMillis()
            val recentTap = lastTapAtMs > 0L && (now - lastTapAtMs) <= (if (currentSession.windows) 3000L else 900L)
            val isNewTap = imeFocus.tapSeq > 0L && imeFocus.tapSeq != handledTapSeq
            if (imeFocus.editing) {
                pendingAutoHideJob?.cancel()
                pendingAutoHideJob = null
                if (recentTap && isNewTap) {
                    handledTapSeq = imeFocus.tapSeq
                    if (!keyboardVisible) {
                        autoOpenedKeyboard = true
                        remoteView?.showSoftKeyboard()
                    }
                }
            } else if (recentTap && autoOpenedKeyboard && keyboardVisible) {
                pendingAutoHideJob?.cancel()
                pendingAutoHideJob = scope.launch {
                    delay(250L)
                    if (autoOpenedKeyboard && !currentSession.imeFocus.value.editing) {
                        autoOpenedKeyboard = false
                        remoteView?.hideSoftKeyboard()
                    }
                }
            }
        }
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
        val startPadding = with(density) { safeLeftPx.toDp() }
        val topPadding = with(density) { safeTopPx.toDp() }
        val endPadding = with(density) { safeRightPx.toDp() }
        val bottomPadding = with(density) { bottomPaddingPx.toDp() }

        var imeWindowSettled by remember(currentSession) { mutableStateOf(false) }
        val orientationMatched = (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) == preferredPortrait
        val viewportSyncAllowed = imeWindowSettled && orientationMatched && sessionReady && !cover
        LaunchedEffect(currentSession, resumed, windowFocused, safeTopPx) {
            if (!resumed || !windowFocused) {
                imeWindowSettled = false
                return@LaunchedEffect
            }
            if (safeTopPx > 0) delay(450) else delay(60)
            imeWindowSettled = true
            remoteView?.restartInput()
        }
        LaunchedEffect(currentSession, viewportSyncAllowed) {
            if (viewportSyncAllowed) remoteView?.let { v -> v.post { v.refreshRemoteViewport() } }
        }
        LaunchedEffect(keyboardVisible, remoteView) {
            remoteView?.setImeVisible(keyboardVisible)
            if (!keyboardVisible) {
                remoteView?.releaseModifiers()
                modifiers = 0L
            }
        }

        BackHandler(enabled = !confirmDisconnect && !keyboardVisible) {
            when {
                unlockDialogOpen -> unlockDialogOpen = false
                drawerOpen && drawerGestures -> drawerGestures = false
                drawerOpen -> {
                    remoteView?.releaseModifiers()
                    modifiers = 0L
                    drawerOpen = false
                }
                statistics -> statistics = false
                else -> confirmDisconnect = true
            }
        }

        Column(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .padding(start = startPadding, top = topPadding, end = endPadding, bottom = bottomPadding),
        ) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val containerWidthPx = constraints.maxWidth.toFloat()
                val containerHeightPx = constraints.maxHeight.toFloat()

                AndroidView(
                    factory = { ctx ->
                        MacRemoteView(ctx, currentSession).also { view ->
                            view.onZoomChanged = { zoom = it }
                            view.onModifiersChanged = { modifiers = it }
                            view.onPrimaryTap = { lastTapAtMs = android.os.SystemClock.uptimeMillis() }
                            remoteView = view
                            activeView = view
                            view.inputView.requestFocus()
                        }
                    },
                    update = { view ->
                        view.interactive = canInteract
                        view.viewportSyncAllowed = viewportSyncAllowed
                        view.trackpadMode = trackpad
                    },
                    modifier = Modifier.fillMaxSize(),
                )

                if (statistics && sessionReady) {
                    MacStatisticsOverlay(
                        session = currentSession,
                        onDismiss = { statistics = false },
                        modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                    )
                }

                if (!keyboardVisible && sessionReady && zoom > 1.001f) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(12.dp)
                            .consumeControlTouches()
                            .clickable(role = Role.Button) { remoteView?.fitScreen() },
                        shape = RoundedCornerShape(16.dp),
                        color = Palette.surface.copy(alpha = 0.85f),
                        shadowElevation = 4.dp,
                    ) {
                        Text(
                            text = "${(zoom * 100).toInt()}% ↺",
                            style = Styles.mono,
                            fontSize = 12.sp,
                            color = Palette.ink,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }

                if (isManualLogin && !keyboardVisible && !drawerOpen) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                            .widthIn(max = 420.dp),
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xD9111C2E),
                        border = BorderStroke(1.dp, Color(0x559BB1CF)),
                    ) {
                        Text(
                            text = stringResource(R.string.mac_remote_login_manual_hint),
                            color = Color(0xFFE3EAF8),
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        )
                    }
                }

                if (sessionState is MacSessionState.Connecting ||
                    sessionState is MacSessionState.Reconnecting ||
                    sessionState is MacSessionState.Handover ||
                    (sessionState is MacSessionState.LoginWindow && !isManualLogin) ||
                    (sessionReady && (cover || !firstFrame))
                ) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(if (cover || sessionState is MacSessionState.Handover) Color.Black else Color.Black.copy(alpha = 0.90f))
                            .padding(horizontal = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            modifier = Modifier.widthIn(max = 360.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            val signingSteps = windows && cover && signInStep > 0 && sessionState is MacSessionState.Active
                            val loginState = sessionState as? MacSessionState.LoginWindow
                            val macSteps = !windows && (sessionState is MacSessionState.Handover ||
                                loginState != null && loginState.phase != MacLoginPhase.MANUAL ||
                                cover && sessionState is MacSessionState.Active)
                            // One call for every Mac stage, so the bar carries on from where it was.
                            val macStep = if (sessionState is MacSessionState.Active && signInStep >= 2) signInStep else 1
                            val macLoading = macStep == 1 && (sessionState is MacSessionState.Handover || currentSession.afterLogin)
                            when {
                                signingSteps -> SignInSteps(
                                    signInStep,
                                    listOf(
                                        R.string.win_remote_step_connected,
                                        R.string.win_remote_step_signin,
                                        R.string.win_remote_step_resize,
                                        R.string.win_remote_step_open,
                                    ),
                                    R.string.win_remote_step_hint,
                                    7_000,
                                    10_000,
                                )
                                macSteps -> SignInSteps(
                                    macStep,
                                    listOf(
                                        R.string.mac_remote_step_mac_connected,
                                        R.string.mac_remote_step_mac_signin,
                                        R.string.win_remote_step_resize,
                                        R.string.win_remote_step_open,
                                    ),
                                    when {
                                        macLoading -> R.string.mac_remote_handover_hint
                                        loginState != null && !loginLit -> R.string.mac_remote_login_waking
                                        else -> null
                                    },
                                    if (macLoading) 35_000 else 8_000,
                                    10_000,
                                )
                                else -> CircularProgressIndicator(color = Palette.accent)
                            }
                            when (val st = sessionState) {
                                is MacSessionState.Handover -> Unit
                                is MacSessionState.Reconnecting -> {
                                    Text(
                                        text = stringResource(R.string.remote_reconnecting, targetTitle),
                                        color = Color.White,
                                        style = Styles.row,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            currentSession.close()
                                            activeSession = null
                                            activeView = null
                                            finish()
                                        },
                                        border = BorderStroke(1.dp, Color(0x669BB1CF)),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFE3EAF8)),
                                    ) {
                                        Text(stringResource(R.string.rdp_disconnect))
                                    }
                                }
                                is MacSessionState.LoginWindow -> {
                                    if (st.phase == MacLoginPhase.MANUAL) {
                                        Text(
                                            text = stringResource(R.string.mac_remote_login_waking),
                                            color = Color.White,
                                            style = Styles.row,
                                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = { currentSession.takeOverLogin() },
                                        border = BorderStroke(1.dp, Color(0x669BB1CF)),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFE3EAF8)),
                                    ) {
                                        Text(stringResource(R.string.mac_remote_login_manual))
                                    }
                                }
                                is MacSessionState.Active -> if (!signingSteps && !macSteps) {
                                    Text(
                                        text = stringResource(R.string.mac_remote_connecting_named, targetTitle),
                                        color = Color.White,
                                        style = Styles.row,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    )
                                }
                                else -> {
                                    Text(
                                        text = stringResource(R.string.mac_remote_connecting_named, targetTitle),
                                        color = Color.White,
                                        style = Styles.row,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    )
                                }
                            }
                        }
                    }
                }

                if (sessionState is MacSessionState.Failed || sessionState is MacSessionState.Ended) {
                    val msg = when (val st = sessionState) {
                        is MacSessionState.Failed -> failureMessage(st.code, st.reason)
                        is MacSessionState.Ended -> RemotePolicy.readableReason(st.reason) ?: stringResource(R.string.mac_remote_ended)
                        else -> ""
                    }
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.88f)).padding(24.dp), contentAlignment = Alignment.Center) {
                        Surface(shape = RoundedCornerShape(18.dp), color = Palette.surface, modifier = Modifier.widthIn(max = 360.dp)) {
                            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                Text(msg, style = Styles.row)
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(onClick = {
                                        currentSession.close()
                                        activeSession = null
                                        activeView = null
                                        finish()
                                    }, modifier = Modifier.weight(1f)) {
                                        Text(stringResource(R.string.back))
                                    }
                                    Button(onClick = {
                                        currentSession.close()
                                        activeSession = null
                                        activeView = null
                                        session = null
                                        remoteView = null
                                    }, modifier = Modifier.weight(1f)) {
                                        Text(stringResource(R.string.rdp_retry))
                                    }
                                }
                            }
                        }
                    }
                }

                if (canInteract && !keyboardVisible && !drawerOpen) {
                    RdpFloatingHandle(
                        containerWidthPx = containerWidthPx,
                        containerHeightPx = containerHeightPx,
                        snapRight = fabRight,
                        yFraction = fabYFraction,
                        onOpen = { drawerGestures = false; drawerOpen = true },
                        onPositionSaved = { right, frac ->
                            fabRight = right
                            fabYFraction = frac
                            displayPrefs.edit().putBoolean("fab_right", right).putFloat("fab_y", frac).apply()
                        },
                    )
                }

                // One notice at a time at the top, the most pressing first.
                val displayNotice by currentSession.displayNotice.collectAsState()
                val stalled by currentSession.stalled.collectAsState()
                val exposed by currentSession.exposed.collectAsState()
                val screenFailed by currentSession.screenFailed.collectAsState()
                var exposedGone by remember(currentSession) { mutableStateOf("") }
                val exposedText = when (exposed.takeIf { it != exposedGone }) {
                    "restart" -> R.string.win_remote_exposed_restart
                    "hdr" -> R.string.win_remote_exposed_hdr
                    "unsupported" -> R.string.win_remote_exposed_unsupported
                    else -> null
                }
                if (sessionReady && !cover && stalled) {
                    RemoteTopNotice(stringResource(R.string.remote_not_responding, targetTitle))
                } else if (sessionReady && !cover && !keyboardVisible && !drawerOpen) {
                    val notice = displayNotice
                    if (exposedText != null) {
                        RemoteTopNotice(stringResource(exposedText)) { exposedGone = exposed }
                    } else if (screenFailed) {
                        RemoteTopNotice(stringResource(R.string.win_remote_screen_failed)) { currentSession.clearScreenFailed() }
                    } else if (audioNotice != null) {
                        val audioMsg = when (audioNotice) {
                            "notMuted" -> stringResource(named(R.string.mac_remote_audio_not_muted))
                            "unsupported" -> stringResource(named(R.string.mac_remote_audio_unsupported))
                            "oldMac" -> stringResource(named(R.string.mac_remote_audio_old_mac))
                            "noDecoder" -> stringResource(named(R.string.mac_remote_audio_no_decoder))
                            else -> stringResource(named(R.string.mac_remote_audio_failed))
                        }
                        RemoteTopNotice(audioMsg) { currentSession.clearAudioNotice() }
                    } else if (notice != null) {
                        val lines = listOfNotNull(
                            when {
                                !notice.warnHz -> null
                                notice.own -> stringResource(R.string.win_remote_screen_refresh_short, notice.actualHz, notice.hz)
                                notice.actualHz == 0 -> stringResource(R.string.win_remote_refresh_unknown, notice.hz)
                                else -> stringResource(R.string.win_remote_refresh_short, notice.actualHz, notice.hz)
                            },
                            when {
                                !notice.warnScale -> null
                                notice.own -> stringResource(R.string.win_remote_screen_scale_failed, notice.scale)
                                notice.actualScale == 0 -> stringResource(R.string.win_remote_scale_unknown, notice.scale)
                                else -> stringResource(R.string.win_remote_scale_mismatch, notice.actualScale, notice.scale)
                            },
                        )
                        RemoteTopNotice(lines.joinToString("\n")) { currentSession.clearDisplayNotice() }
                    }
                }

                // Compact centered bottom toast (no full-width banner).
                if (sessionReady && !cover && !keyboardVisible && !drawerOpen) {
                    val toastText = when {
                        lidClosed -> stringResource(R.string.mac_remote_lid_closed)
                        unlockNotice != null && unlockNotice?.ok == false -> stringResource(named(R.string.mac_remote_unlock_failed))
                        locked -> stringResource(named(R.string.mac_remote_locked_hint))
                        else -> null
                    }
                    if (toastText != null) {
                        Surface(
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 18.dp),
                            shape = RoundedCornerShape(20.dp),
                            color = Color(0xCC111C2E),
                            border = BorderStroke(1.dp, Color(0x4D9BB1CF)),
                        ) {
                            Text(
                                text = toastText,
                                color = Color(0xFFE3EAF8),
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }

                MacRightDrawer(
                    visible = canInteract && !keyboardVisible && drawerOpen,
                    title = target?.optString("name")?.ifBlank { null } ?: initialName.ifBlank { overlay },
                    ready = canInteract,
                    pasteReady = sessionReady && !cover && !locked,
                    trackpad = trackpad,
                    statisticsVisible = statistics,
                    quality = quality,
                    scaleOption = scaleOption,
                    fps = targetFps,
                    videoProtocol = videoProtocol,
                    videoPreference = videoPref,
                    activeCodec = activeVideoCodec,
                    codecWarning = codecWarning,
                    autoKeyboard = autoKeyboard,
                    copyEnabled = currentSession.filesWanted,
                    imageReady = imageReady,
                    filesReady = filesReady,
                    virtualOk = virtualOk,
                    displays = displays,
                    activeDisplayId = activeDisplayId,
                    screenChoice = screenChoice,
                    onSelectScreen = currentSession::setScreen,
                    showGestures = drawerGestures,
                    onShowGesturesChange = { drawerGestures = it },
                    onDismiss = { drawerOpen = false; drawerGestures = false; codecWarning = null; remoteView?.releaseModifiers(); modifiers = 0L },
                    onKeyboard = {
                        drawerOpen = false
                        drawerGestures = false
                        autoOpenedKeyboard = false
                        pendingAutoHideJob?.cancel()
                        remoteView?.showSoftKeyboard()
                    },
                    onToggleTrackpad = {
                        trackpad = !trackpad
                        displayPrefs.edit().putBoolean("trackpad", trackpad).apply()
                        android.widget.Toast.makeText(
                            this@MacRemoteActivity,
                            getString(if (trackpad) R.string.rdp_trackpad else R.string.rdp_direct_touch),
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    },
                    onPaste = {
                        drawerOpen = false
                        drawerGestures = false
                        val clipText = runCatching {
                            val clip = clipboardManager.primaryClip
                            if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.toString() else null
                        }.getOrNull()
                        scope.launch {
                            if (!clipText.isNullOrEmpty() && clipboardReady) {
                                if (currentSession.offerClipboard(clipText)) {
                                    delay(60L)
                                }
                            }
                            currentSession.pressKey(9, currentSession.shortcutFlag)
                        }
                    },
                    onRotate = {
                        drawerOpen = false
                        drawerGestures = false
                        val nextPortrait = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        preferredPortrait = nextPortrait
                        displayPrefs.edit().putBoolean("portrait", nextPortrait).apply()
                        showDesktopPresentation(nextPortrait)
                    },
                    onToggleStatistics = { statistics = !statistics },
                    onSendImage = {
                        drawerOpen = false
                        drawerGestures = false
                        if (imageReady) imagePicker.launch("image/*")
                    },
                    onSendFile = {
                        drawerOpen = false
                        drawerGestures = false
                        if (filesReady) {
                            sendFileDialog = true
                            launchFilePicker = true
                        }
                    },
                    onSelectQuality = { option ->
                        quality = option
                        displayPrefs.edit().putInt("quality", option.ordinal).apply()
                        currentSession.setDisplayMode(option, scaleOption)
                    },
                    onSelectScale = { option ->
                        scaleOption = option
                        displayPrefs.edit().putInt("scale", option.ordinal).apply()
                        currentSession.setDisplayMode(quality, option)
                    },
                    onSelectFps = { option ->
                        if (option == 120 && targetFps != 120) {
                            confirmFps120 = true
                        } else {
                            targetFps = option
                            displayPrefs.edit().putInt("mac_fps", option).apply()
                            currentSession.setFps(option)
                        }
                    },
                    onSelectCodec = { option ->
                        val label = if (option == "auto") {
                            getString(R.string.mac_remote_codec_auto)
                        } else {
                            MacSession.formatCodecLabel(option)
                        }
                        when (currentSession.setVideoPreference(option)) {
                            MacCodecSwitchResult.OK -> {
                                codecWarning = null
                                videoPref = option
                                displayPrefs.edit().putString("mac_video_codec", option).apply()
                            }
                            MacCodecSwitchResult.UNSUPPORTED_BOTH -> {
                                codecWarning = getString(named(R.string.mac_remote_codec_unsupported_both), label)
                            }
                            MacCodecSwitchResult.UNSUPPORTED_CONTROLLER -> {
                                codecWarning = getString(R.string.mac_remote_codec_unsupported_controller, label)
                            }
                            MacCodecSwitchResult.UNSUPPORTED_HOST -> {
                                codecWarning = getString(named(R.string.mac_remote_codec_unsupported_host), label)
                            }
                            MacCodecSwitchResult.UNSUPPORTED_V1 -> {
                                codecWarning = getString(named(R.string.mac_remote_codec_unsupported_v1), label)
                            }
                        }
                    },
                    onSelectDisplay = { id ->
                        currentSession.selectDisplay(id)
                    },
                    onAutoKeyboardChange = { enabled ->
                        autoKeyboard = enabled
                        displayPrefs.edit().putBoolean("auto_keyboard", enabled).apply()
                        if (!enabled) {
                            autoOpenedKeyboard = false
                            pendingAutoHideJob?.cancel()
                        }
                    },
                    onDisconnect = {
                        drawerOpen = false
                        drawerGestures = false
                        currentSession.close()
                        activeSession = null
                        activeView = null
                        finish()
                    },
                )
            }

            if (keyboardVisible && canInteract) {
                val barAlpha = if (useLegacyImeFallback && insetImePx == 0) 1f else (insetImePx / imeFadeRangePx).coerceIn(0f, 1f)
                Box(Modifier.graphicsLayer { alpha = barAlpha }) {
                    MacKeyboardBar(
                        modifiers = modifiers,
                        editReady = sessionReady && !cover && !locked,
                        sendReady = filesReady,
                        windows = windows,
                        onCtrlAltDel = { currentSession.systemAction("sas") },
                        onToggleModifier = { flag -> remoteView?.toggleModifier(flag) },
                        onPressMacKey = { code -> remoteView?.pressMacKey(code) },
                        onCopy = {
                            remoteView?.commandShortcut(8)
                        },
                        onPaste = {
                            val clipText = runCatching {
                                val clip = clipboardManager.primaryClip
                                if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.toString() else null
                            }.getOrNull()
                            scope.launch {
                                if (!clipText.isNullOrEmpty() && clipboardReady) {
                                    if (currentSession.offerClipboard(clipText)) {
                                        delay(60L)
                                    }
                                }
                                currentSession.pressKey(9, currentSession.shortcutFlag)
                            }
                        },
                        onSend = {
                            autoOpenedKeyboard = false
                            pendingAutoHideJob?.cancel()
                            remoteView?.hideSoftKeyboard()
                            drawerGestures = false
                            drawerOpen = true
                        },
                        onHide = {
                            autoOpenedKeyboard = false
                            pendingAutoHideJob?.cancel()
                            remoteView?.hideSoftKeyboard()
                        },
                    )
                }
            }
        }

        if (unlockDialogOpen) {
            AlertDialog(
                onDismissRequest = { unlockPassword = ""; unlockDialogOpen = false },
                title = { Text(stringResource(named(R.string.mac_remote_unlock))) },
                text = {
                    OutlinedTextField(
                        value = unlockPassword,
                        onValueChange = { unlockPassword = it },
                        label = { Text(stringResource(R.string.login_password)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                },
                confirmButton = {
                    TextButton(
                        enabled = unlockPassword.isNotEmpty(),
                        onClick = {
                            val pw = unlockPassword
                            unlockPassword = ""
                            unlockDialogOpen = false
                            currentSession.sendUnlock(pw)
                        },
                    ) { Text(stringResource(named(R.string.mac_remote_unlock))) }
                },
                dismissButton = {
                    TextButton(onClick = { unlockPassword = ""; unlockDialogOpen = false }) {
                        Text(stringResource(R.string.settings_cancel))
                    }
                },
            )
        }

        if (confirmFps120) {
            AlertDialog(
                onDismissRequest = { confirmFps120 = false },
                title = { Text(stringResource(R.string.mac_remote_fps120_title)) },
                text = { Text(stringResource(R.string.mac_remote_fps120_body)) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmFps120 = false
                        targetFps = 120
                        displayPrefs.edit().putInt("mac_fps", 120).apply()
                        currentSession.setFps(120)
                    }) { Text(stringResource(R.string.mac_remote_fps120_confirm)) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmFps120 = false }) {
                        Text(stringResource(R.string.settings_cancel))
                    }
                },
            )
        }

        if (confirmDisconnect) {
            AlertDialog(
                onDismissRequest = { confirmDisconnect = false },
                title = { Text(stringResource(R.string.mobile_disconnect_title)) },
                text = { Text(stringResource(R.string.mobile_disconnect_body)) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDisconnect = false
                        currentSession.close()
                        activeSession = null
                        activeView = null
                        finish()
                    }) { Text(stringResource(R.string.rdp_disconnect), color = Palette.danger) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDisconnect = false }) {
                        Text(stringResource(R.string.settings_cancel))
                    }
                },
            )
        }
    }

    @Composable
    private fun failureMessage(code: String, reason: String): String = when (code) {
        "login_failed" -> stringResource(named(R.string.mac_remote_err_wrong_password))
        "too_many_attempts", "rate_limited" -> stringResource(R.string.mac_remote_err_too_many_attempts)
        "refused" -> stringResource(named(R.string.mac_remote_err_refused))
        "permissions" -> stringResource(R.string.mac_remote_err_permissions)
        "other_user" -> stringResource(named(R.string.mac_remote_err_other_user))
        "busy" -> stringResource(named(R.string.mac_remote_err_busy))
        "login_window_off" -> stringResource(R.string.mac_remote_err_login_window_off)
        "screen_sharing_off" -> stringResource(R.string.mac_remote_err_screen_sharing_off)
        "handover_timeout", "login_handover" -> stringResource(R.string.mac_remote_err_handover_timeout)
        "login_window_unsupported" -> stringResource(R.string.mac_remote_err_login_window)
        "identity_changed" -> stringResource(R.string.rdp_identity_changed)
        else -> RemotePolicy.readableReason(reason) ?: stringResource(named(R.string.mac_remote_err_disconnected))
    }
}

/** The cover while Windows is signed in: it takes a while, so show that it is moving along. */
@Composable
private fun SignInSteps(step: Int, labels: List<Int>, hint: Int?, signInMillis: Int, waitMillis: Int) {
    val progress = remember { Animatable(0.1f) }
    LaunchedEffect(step, signInMillis) {
        // The last step is the short wait before the desktop is uncovered.
        val (to, ms) = when (step) {
            1 -> 0.45f to signInMillis
            2 -> 0.9f to waitMillis
            else -> 1f to 1_800
        }
        progress.animateTo(to, tween(ms, easing = LinearOutSlowInEasing))
    }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.widthIn(max = 300.dp)) {
        labels.forEachIndexed { index, label ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                    when {
                        index < step -> Text("\u2713", color = Color(0xFF6EE7B7), fontSize = 15.sp)
                        index == step -> CircularProgressIndicator(Modifier.size(16.dp), color = Palette.accent, strokeWidth = 2.dp)
                        else -> Box(Modifier.size(6.dp).background(Color.White.copy(alpha = 0.3f), RoundedCornerShape(3.dp)))
                    }
                }
                Text(
                    text = stringResource(label),
                    color = Color.White.copy(alpha = if (index > step) 0.45f else 1f),
                    style = Styles.row,
                )
            }
        }
        LinearProgressIndicator(
            progress = { progress.value },
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            color = Palette.accent,
            trackColor = Color.White.copy(alpha = 0.15f),
        )
        if (hint != null) {
            Text(stringResource(hint), color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp)
        }
    }
}

