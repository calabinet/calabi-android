package net.calabi.app.macremote

import android.content.res.Configuration
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import net.calabi.app.R
import net.calabi.app.rdp.RdpIconControl
import net.calabi.app.rdp.RdpQuality
import net.calabi.app.rdp.RdpRates
import net.calabi.app.rdp.RdpScale
import net.calabi.app.rdp.RdpToolAction
import net.calabi.app.rdp.RemoteOption
import net.calabi.app.rdp.RemoteOptionGroup
import net.calabi.app.rdp.RemotePictureOptions
import net.calabi.app.rdp.consumeControlTouches
import net.calabi.app.ui.Palette
import net.calabi.app.ui.Styles

private object MacGlass {
    val bg = Color(0xCC111C2E)
    val border = Color(0x4D9BB1CF)
    val card = Color(0x18FFFFFF)
    val cardBorder = Color(0x22FFFFFF)
    val ink = Color(0xFFE3EAF8)
    val muted = Color(0xFF9BB1CF)
    val disabled = Color(0x669BB1CF)
    val divider = Color(0x20FFFFFF)
    val handle = Color(0x57E3EAF8)
    val accentBg = Color(0x3D2DB376)
    val accentBorder = Color(0x854ADE98)
    val accentText = Color(0xFF7CF0B8)
    val chipBg = Color(0x16FFFFFF)
    val chipText = Color(0xFFD7E2F4)
    val dangerText = Color(0xFFFFB4A5)
    val dangerBorder = Color(0x6BFFB4A5)
    val dangerBg = Color(0x2EB42318)
}

@Composable
private fun MacGlassToolGrid(actions: List<RdpToolAction>) {
    val columns = if (LocalDensity.current.fontScale > 1.2f) 2 else 3
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        actions.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { item ->
                    val bg = if (item.selected) MacGlass.accentBg else MacGlass.card
                    val border = if (item.selected) MacGlass.accentBorder else MacGlass.cardBorder
                    val tint = if (!item.enabled) MacGlass.disabled else if (item.selected) MacGlass.accentText else MacGlass.ink
                    Surface(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        shape = RoundedCornerShape(12.dp),
                        color = bg,
                        border = BorderStroke(1.dp, border),
                    ) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .clickable(enabled = item.enabled, role = Role.Button, onClick = item.action)
                                .padding(horizontal = 4.dp, vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                        ) {
                            Icon(painterResource(item.icon), contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
                            Text(
                                item.label,
                                color = tint,
                                fontSize = 11.sp,
                                lineHeight = 13.sp,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** Compact single-row Mac helper toolbar shown directly above the soft keyboard (44dp, matching RdpKeyboardBar). */
@Composable
internal fun MacKeyboardBar(
    modifiers: Long,
    editReady: Boolean,
    sendReady: Boolean,
    windows: Boolean = false,
    onCtrlAltDel: () -> Unit = {},
    onToggleModifier: (Long) -> Unit,
    onPressMacKey: (Int) -> Unit,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onSend: () -> Unit,
    onHide: () -> Unit,
) {
    var showFnKeys by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(Palette.ground)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            (if (windows) listOf(
                "Ctrl" to MacKeyMap.FLAG_CONTROL,
                "Alt" to MacKeyMap.FLAG_OPTION,
                "Win" to MacKeyMap.FLAG_COMMAND,
                "Shift" to MacKeyMap.FLAG_SHIFT,
            ) else listOf(
                "⌘" to MacKeyMap.FLAG_COMMAND,
                "⌥" to MacKeyMap.FLAG_OPTION,
                "⌃" to MacKeyMap.FLAG_CONTROL,
                "⇧" to MacKeyMap.FLAG_SHIFT,
                "Fn" to MacKeyMap.FLAG_FN,
            )).forEach { (label, flag) ->
                val selected = (modifiers and flag) != 0L
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (selected) Palette.accentSoft else Palette.surface,
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { onToggleModifier(flag) },
                ) {
                    Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text(label, fontSize = if (label.length > 1) 12.sp else 13.sp, color = if (selected) Palette.accent else Palette.ink)
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (showFnKeys) Palette.accentSoft else Palette.surface,
                modifier = Modifier
                    .height(34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button) { showFnKeys = !showFnKeys },
            ) {
                Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                    Text("F1-12", fontSize = 12.sp, color = if (showFnKeys) Palette.accent else Palette.ink)
                }
            }
            if (windows) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Palette.surface,
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button, onClick = onCtrlAltDel),
                ) {
                    Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text("Ctrl+Alt+Del", fontSize = 12.sp, color = Palette.ink)
                    }
                }
            }
            val actionKeys = if (showFnKeys) {
                listOf(
                    "F1" to MacKeyMap.KEY_F1,
                    "F2" to MacKeyMap.KEY_F2,
                    "F3" to MacKeyMap.KEY_F3,
                    "F4" to MacKeyMap.KEY_F4,
                    "F5" to MacKeyMap.KEY_F5,
                    "F6" to MacKeyMap.KEY_F6,
                    "F7" to MacKeyMap.KEY_F7,
                    "F8" to MacKeyMap.KEY_F8,
                    "F9" to MacKeyMap.KEY_F9,
                    "F10" to MacKeyMap.KEY_F10,
                    "F11" to MacKeyMap.KEY_F11,
                    "F12" to MacKeyMap.KEY_F12,
                )
            } else {
                listOf(
                    "Esc" to MacKeyMap.KEY_ESCAPE,
                    "Tab" to MacKeyMap.KEY_TAB,
                    "Enter" to MacKeyMap.KEY_RETURN,
                    "⌫" to MacKeyMap.KEY_BACKSPACE,
                    "←" to MacKeyMap.KEY_LEFT,
                    "↑" to MacKeyMap.KEY_UP,
                    "↓" to MacKeyMap.KEY_DOWN,
                    "→" to MacKeyMap.KEY_RIGHT,
                    "Del" to MacKeyMap.KEY_FORWARD_DELETE,
                )
            }
            // Copy, paste and send sit right after Enter, where they are reached most.
            val editKeys: @Composable () -> Unit = {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Palette.surface,
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = editReady, role = Role.Button, onClick = onCopy),
                ) {
                    Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text(stringResource(android.R.string.copy), fontSize = 12.sp, color = if (editReady) Palette.accent else Palette.muted)
                    }
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Palette.surface,
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = editReady, role = Role.Button, onClick = onPaste),
                ) {
                    Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text(stringResource(android.R.string.paste), fontSize = 12.sp, color = if (editReady) Palette.accent else Palette.muted)
                    }
                }
                if (sendReady) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Palette.surface,
                        modifier = Modifier
                            .height(34.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button, onClick = onSend),
                    ) {
                        Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.rdp_send), fontSize = 12.sp, color = Palette.accent)
                        }
                    }
                }
            }
            actionKeys.forEach { (label, code) ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Palette.surface,
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { onPressMacKey(code) },
                ) {
                    Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text(label, fontSize = 12.sp, color = Palette.ink)
                    }
                }
                if (code == MacKeyMap.KEY_RETURN) editKeys()
            }
            if (showFnKeys) editKeys()
        }
        RdpIconControl(
            R.drawable.ic_chevron_down,
            stringResource(R.string.rdp_hide_keyboard),
            onClick = onHide,
        )
    }
}

/** One line at the top of the picture; a tap puts it away where that makes sense. */
@Composable
internal fun BoxScope.RemoteTopNotice(text: String, onDismiss: (() -> Unit)? = null) {
    Surface(
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .widthIn(max = 420.dp)
            .consumeControlTouches()
            .then(if (onDismiss != null) Modifier.clickable(role = Role.Button, onClick = onDismiss) else Modifier),
        shape = RoundedCornerShape(14.dp),
        color = Color(0xD9111C2E),
        border = BorderStroke(1.dp, Color(0x559BB1CF)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(text, color = Color(0xFFE3EAF8), fontSize = 12.sp, modifier = Modifier.weight(1f, fill = false))
            if (onDismiss != null) Text("×", color = Color(0x99E3EAF8), fontSize = 14.sp)
        }
    }
}

/** Dark frosted-glass control drawer matching Windows RDP (slides from right in landscape, bottom in portrait). */
@Composable
internal fun BoxScope.MacRightDrawer(
    visible: Boolean,
    title: String,
    ready: Boolean,
    pasteReady: Boolean,
    trackpad: Boolean,
    statisticsVisible: Boolean,
    quality: RdpQuality,
    scaleOption: RdpScale,
    fps: Int,
    videoProtocol: Int,
    videoPreference: String,
    activeCodec: String,
    codecWarning: String?,
    autoKeyboard: Boolean,
    copyEnabled: Boolean,
    imageReady: Boolean,
    filesReady: Boolean,
    virtualOk: Boolean,
    displays: List<MacProtocol.Display>,
    activeDisplayId: Long,
    screenChoice: ScreenChoice,
    onSelectScreen: (ScreenChoice) -> Unit,
    showGestures: Boolean,
    onShowGesturesChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onKeyboard: () -> Unit,
    onToggleTrackpad: () -> Unit,
    onPaste: () -> Unit,
    onRotate: () -> Unit,
    onToggleStatistics: () -> Unit,
    onSendImage: () -> Unit,
    onSendFile: () -> Unit,
    onSelectQuality: (RdpQuality) -> Unit,
    onSelectScale: (RdpScale) -> Unit,
    onSelectFps: (Int) -> Unit,
    onSelectCodec: (String) -> Unit,
    onSelectDisplay: (Long) -> Unit,
    onAutoKeyboardChange: (Boolean) -> Unit,
    onDisconnect: () -> Unit,
) {
    val config = LocalConfiguration.current
    val landscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    var confirmingDisconnect by remember(visible) { mutableStateOf(false) }
    val scrimInteraction = remember { MutableInteractionSource() }
    if (visible) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.24f))
                .clickable(interactionSource = scrimInteraction, indication = null, onClick = onDismiss),
        )
    }
    AnimatedVisibility(
        visible = visible,
        modifier = Modifier
            .align(if (landscape) Alignment.CenterEnd else Alignment.BottomCenter)
            .padding(8.dp),
        enter = if (landscape) slideInHorizontally { it } + fadeIn() else slideInVertically { it } + fadeIn(),
        exit = if (landscape) slideOutHorizontally { it } + fadeOut() else slideOutVertically { it } + fadeOut(),
    ) {
        val drawerModifier = if (landscape) {
            Modifier.fillMaxHeight().widthIn(max = 316.dp).fillMaxWidth(0.84f)
        } else {
            Modifier.fillMaxWidth().heightIn(max = (config.screenHeightDp * 0.72f).dp)
        }
        Surface(
            modifier = drawerModifier.consumeControlTouches(),
            shape = RoundedCornerShape(if (landscape) 20.dp else 22.dp),
            color = MacGlass.bg,
            border = BorderStroke(1.dp, MacGlass.border),
            shadowElevation = 12.dp,
        ) {
            Column(Modifier.fillMaxWidth()) {
                if (!landscape) {
                    Box(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(width = 40.dp, height = 4.dp).clip(CircleShape).background(MacGlass.handle))
                    }
                }
                if (showGestures) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RdpIconControl(R.drawable.ic_chevron_left, stringResource(R.string.back), tint = MacGlass.ink, onClick = { onShowGesturesChange(false) })
                        Text(
                            text = stringResource(R.string.rdp_gestures),
                            style = Styles.section,
                            color = MacGlass.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        RdpIconControl(R.drawable.ic_close, stringResource(R.string.mobile_dismiss), tint = MacGlass.ink, onClick = onDismiss)
                    }
                    HorizontalDivider(color = MacGlass.divider, thickness = 1.dp)
                    Column(
                        Modifier
                            .weight(1f, fill = landscape)
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp),
                    ) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = MacGlass.card,
                            border = BorderStroke(1.dp, MacGlass.cardBorder),
                        ) {
                            Text(
                                text = stringResource(R.string.rdp_gestures_hint),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MacGlass.ink,
                                modifier = Modifier.padding(14.dp),
                            )
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            title,
                            style = Styles.rowTitle,
                            color = MacGlass.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button, onClick = onDismiss),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.mobile_dismiss), tint = MacGlass.ink, modifier = Modifier.size(18.dp))
                        }
                    }
                    HorizontalDivider(color = MacGlass.divider, thickness = 1.dp)
                    Column(
                        Modifier
                            .weight(1f, fill = landscape)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MacGlassToolGrid(
                            listOf(
                                RdpToolAction(R.drawable.ic_rdp_keyboard, stringResource(R.string.rdp_keyboard), enabled = ready, action = onKeyboard),
                                RdpToolAction(
                                    icon = if (trackpad) R.drawable.ic_rdp_touchpad else R.drawable.ic_rdp_touch,
                                    label = stringResource(if (trackpad) R.string.rdp_trackpad else R.string.rdp_direct_touch),
                                    enabled = ready,
                                    selected = trackpad,
                                    action = onToggleTrackpad,
                                ),
                                RdpToolAction(R.drawable.ic_copy, stringResource(R.string.rdp_quick_paste), enabled = ready && pasteReady, action = onPaste),
                                RdpToolAction(R.drawable.ic_rdp_rotate, stringResource(R.string.rdp_rotate_display), enabled = ready, action = onRotate),
                                RdpToolAction(R.drawable.ic_info, stringResource(R.string.rdp_statistics), selected = statisticsVisible, action = onToggleStatistics),
                                RdpToolAction(R.drawable.ic_rdp_drag, stringResource(R.string.rdp_gestures), action = { onShowGesturesChange(true) }),
                            ),
                        )

                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MacGlass.card,
                            border = BorderStroke(1.dp, MacGlass.cardBorder),
                        ) {
                            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(
                                        enabled = imageReady,
                                        onClick = onSendImage,
                                        border = BorderStroke(1.dp, if (imageReady) MacGlass.cardBorder else MacGlass.divider),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            containerColor = MacGlass.chipBg,
                                            contentColor = MacGlass.ink,
                                            disabledContentColor = MacGlass.disabled,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                                    ) {
                                        Text(stringResource(R.string.rdp_clip_choose_image), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    OutlinedButton(
                                        enabled = filesReady,
                                        onClick = onSendFile,
                                        border = BorderStroke(1.dp, if (filesReady) MacGlass.cardBorder else MacGlass.divider),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            containerColor = MacGlass.chipBg,
                                            contentColor = MacGlass.ink,
                                            disabledContentColor = MacGlass.disabled,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                                    ) {
                                        Text(stringResource(R.string.rdp_send_files), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                if (!copyEnabled) {
                                    Text(stringResource(R.string.rdp_send_files_disabled), style = Styles.hint, color = MacGlass.muted)
                                }
                            }
                        }

                        if (!virtualOk && displays.size > 1) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                                color = MacGlass.card,
                                border = BorderStroke(1.dp, MacGlass.cardBorder),
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    RemoteOptionGroup(stringResource(R.string.mac_remote_display_label), ready,
                                        displays.mapIndexed { idx, d ->
                                            RemoteOption("#${idx + 1}", d.id == activeDisplayId, "${d.w}×${d.h}") { onSelectDisplay(d.id) }
                                        })
                                }
                            }
                        }

                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = MacGlass.card,
                            border = BorderStroke(1.dp, MacGlass.cardBorder),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                // Without a made-up display, the computer's own screen is what can be set.
                                val screen = displays.firstOrNull { it.id == activeDisplayId }?.takeIf { !virtualOk && it.sizes.isNotEmpty() }
                                RemotePictureOptions(ready, quality, scaleOption, onSelectQuality, onSelectScale, showScale = screen == null)
                                if (screen != null) {
                                    val keep = stringResource(R.string.win_remote_screen_keep)
                                    HorizontalDivider(color = MacGlass.divider, thickness = 1.dp)
                                    RemoteOptionGroup(stringResource(R.string.win_remote_screen_size), ready,
                                        listOf(RemoteOption(keep, screenChoice.size == null) { onSelectScreen(screenChoice.copy(size = null)) }) +
                                            screen.sizes.asReversed().map { size ->
                                                RemoteOption("${size.first}×${size.second}", screenChoice.size == size) { onSelectScreen(screenChoice.copy(size = size)) }
                                            })
                                    if (screen.scales.isNotEmpty()) {
                                        HorizontalDivider(color = MacGlass.divider, thickness = 1.dp)
                                        RemoteOptionGroup(stringResource(R.string.win_remote_screen_scale), ready,
                                            listOf(RemoteOption(keep, screenChoice.scale == null) { onSelectScreen(screenChoice.copy(scale = null)) }) +
                                                screen.scales.map { pct ->
                                                    RemoteOption("$pct%", screenChoice.scale == pct) { onSelectScreen(screenChoice.copy(scale = pct)) }
                                                })
                                    }
                                    Text(stringResource(R.string.win_remote_screen_hint), style = Styles.hint, color = MacGlass.muted)
                                }
                                HorizontalDivider(color = MacGlass.divider, thickness = 1.dp)
                                RemoteOptionGroup(stringResource(R.string.rdp_info_fps), ready,
                                    MacSession.FPS_OPTIONS.map { option -> RemoteOption("$option fps", fps == option) { onSelectFps(option) } })
                                HorizontalDivider(color = MacGlass.divider, thickness = 1.dp)
                                val shownCodec = if (videoProtocol == MacProtocol.VIDEO_PROTOCOL_V2) videoPreference else "h264"
                                RemoteOptionGroup(stringResource(R.string.mac_remote_codec), ready,
                                    MacSession.CODEC_OPTIONS.map { option ->
                                        val label = if (option == "auto") stringResource(R.string.mac_remote_codec_auto) else MacSession.formatCodecLabel(option)
                                        RemoteOption(label, shownCodec == option) { onSelectCodec(option) }
                                    })
                                if (!codecWarning.isNullOrEmpty()) {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(8.dp),
                                        color = Color(0x26F59E0B),
                                        border = BorderStroke(1.dp, Color(0xFFF59E0B)),
                                    ) {
                                        Text(
                                            text = codecWarning,
                                            color = Color(0xFFFDE68A),
                                            style = Styles.hint,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = if (videoProtocol == MacProtocol.VIDEO_PROTOCOL_V2) {
                                        stringResource(R.string.mac_remote_codec_hint, MacSession.formatCodecLabel(activeCodec))
                                    } else {
                                        stringResource(R.string.mac_remote_codec_v1_hint)
                                    },
                                    style = Styles.hint,
                                    color = MacGlass.muted,
                                )
                            }
                        }

                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = MacGlass.card,
                            border = BorderStroke(1.dp, MacGlass.cardBorder),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.rdp_auto_keyboard), style = Styles.rowTitle, color = MacGlass.ink)
                                    Text(stringResource(R.string.rdp_auto_keyboard_hint), style = Styles.hint, color = MacGlass.muted)
                                }
                                Switch(
                                    checked = autoKeyboard,
                                    onCheckedChange = onAutoKeyboardChange,
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = Color.White,
                                        checkedTrackColor = Palette.accent,
                                        uncheckedThumbColor = MacGlass.chipText,
                                        uncheckedTrackColor = MacGlass.chipBg,
                                        uncheckedBorderColor = MacGlass.cardBorder,
                                    ),
                                )
                            }
                        }
                    }
                    HorizontalDivider(color = MacGlass.divider, thickness = 1.dp)
                    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
                        if (confirmingDisconnect) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(stringResource(R.string.mobile_disconnect_body), style = Styles.hint, color = MacGlass.muted)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = { confirmingDisconnect = false },
                                        border = BorderStroke(1.dp, MacGlass.cardBorder),
                                        colors = ButtonDefaults.outlinedButtonColors(containerColor = MacGlass.chipBg, contentColor = MacGlass.ink),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                                    ) {
                                        Text(stringResource(R.string.settings_cancel), fontSize = 12.sp)
                                    }
                                    Button(
                                        onClick = { confirmingDisconnect = false; onDisconnect() },
                                        colors = ButtonDefaults.buttonColors(containerColor = Palette.danger, contentColor = Color.White),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                                    ) {
                                        Text(stringResource(R.string.rdp_disconnect), fontSize = 12.sp)
                                    }
                                }
                            }
                        } else {
                            OutlinedButton(
                                onClick = { confirmingDisconnect = true },
                                border = BorderStroke(1.dp, MacGlass.dangerBorder),
                                colors = ButtonDefaults.outlinedButtonColors(containerColor = MacGlass.dangerBg, contentColor = MacGlass.dangerText),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp),
                            ) {
                                Text(stringResource(R.string.rdp_disconnect), fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Compact top-left live connection info panel matching Windows RdpStatisticsOverlay 1:1. */
@Composable
internal fun MacStatisticsOverlay(
    session: MacSession,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeQuality by session.currentQuality.collectAsState()
    val decoderHardware by session.decoderHardware.collectAsState()
    val activeCodec by session.activeVideoCodec.collectAsState()
    var snapshot by remember(session) { mutableStateOf<MacStatsSnapshot?>(null) }
    var fps by remember(session) { mutableStateOf<Double?>(null) }
    var mbps by remember(session) { mutableStateOf<Double?>(null) }
    LaunchedEffect(session) {
        var prev: MacStatsSnapshot? = null
        while (true) {
            val next = session.statsSnapshot()
            val last = prev
            if (last != null && next.atMs > last.atMs) {
                val dtMs = (next.atMs - last.atMs).toDouble()
                fps = ((next.frames - last.frames).coerceAtLeast(0L) * 1000.0) / dtMs
                mbps = ((next.bytes - last.bytes).coerceAtLeast(0L) * 8.0) / (dtMs * 1000.0)
            }
            prev = next
            snapshot = next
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
                val cur = snapshot
                MacInfoRow(
                    label = stringResource(R.string.rdp_info_resolution),
                    value = if (cur != null && cur.width > 0 && cur.height > 0) {
                        RdpRates.formatResolution(cur.width.toLong(), cur.height.toLong())
                    } else "—",
                )
                MacInfoRow(
                    label = stringResource(R.string.rdp_info_fps),
                    value = RdpRates.formatFps(fps, cur?.capFps),
                )
                MacInfoRow(
                    label = stringResource(R.string.rdp_info_bitrate),
                    value = RdpRates.formatBitrate(mbps),
                )
                MacInfoRow(
                    label = stringResource(R.string.rdp_quality),
                    value = stringResource(activeQuality.title),
                )
                MacInfoRow(
                    label = stringResource(R.string.rdp_info_graphics),
                    value = stringResource(
                        if (decoderHardware) R.string.mac_remote_graphics_hw else R.string.mac_remote_graphics_sw,
                        MacSession.formatCodecLabel(activeCodec),
                    ),
                )
                MacInfoRow(
                    label = stringResource(R.string.rdp_info_duration),
                    value = RdpRates.formatDuration(cur?.connectedMs),
                )
            }
        }
    }
}

@Composable
private fun MacInfoRow(label: String, value: String) {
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
