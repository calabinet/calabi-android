package net.calabi.app.rdp

import android.content.res.Configuration
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.calabi.app.R
import net.calabi.app.ui.Palette
import net.calabi.app.ui.Styles
import kotlin.math.roundToInt

/** A single recognizer distinguishes a short action from a spoken-name hint. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RdpIconControl(
    @DrawableRes icon: Int,
    label: String,
    enabled: Boolean = true,
    selected: Boolean? = null,
    tint: Color = Palette.ink,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    Box(
        Modifier.size(48.dp).clip(CircleShape)
            .combinedClickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick ?: { android.widget.Toast.makeText(context, label, android.widget.Toast.LENGTH_SHORT).show() },
                onLongClickLabel = longClickLabel,
            )
            .then(if (selected != null) Modifier.semantics { this.selected = selected } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = label,
            tint = if (!enabled) Palette.muted else if (selected == true) Palette.accent else tint,
            modifier = Modifier.size(22.dp),
        )
    }
}

/** Blocks pointer hit-testing from reaching siblings behind floating chrome without consuming child scrolls/clicks. */
internal fun Modifier.consumeControlTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent(PointerEventPass.Final)
        }
    }
}

/** Draggable, edge-snapping translucent handle so it never permanently covers Windows system tray. */
@Composable
internal fun RdpFloatingHandle(
    containerWidthPx: Float,
    containerHeightPx: Float,
    snapRight: Boolean,
    yFraction: Float,
    onOpen: () -> Unit,
    onPositionSaved: (snapRight: Boolean, yFraction: Float) -> Unit,
) {
    val density = LocalDensity.current
    val sizePx = with(density) { 48.dp.toPx() }
    val marginPx = with(density) { 12.dp.toPx() }
    val maxX = (containerWidthPx - sizePx - marginPx).coerceAtLeast(marginPx)
    val maxY = (containerHeightPx - sizePx - marginPx).coerceAtLeast(marginPx)
    val targetX = if (snapRight) maxX else marginPx
    val targetY = (marginPx + (maxY - marginPx) * yFraction.coerceIn(0f, 1f)).coerceIn(marginPx, maxY)

    var dragging by remember { mutableStateOf(false) }
    var dragX by remember(targetX, maxX) { mutableFloatStateOf(targetX) }
    var dragY by remember(targetY, maxY) { mutableFloatStateOf(targetY) }

    val displayX = if (dragging) dragX else targetX
    val displayY = if (dragging) dragY else targetY

    Surface(
        modifier = Modifier
            .offset { IntOffset(displayX.roundToInt(), displayY.roundToInt()) }
            .size(48.dp)
            .alpha(if (dragging) 1f else 0.72f)
            .pointerInput(maxX, maxY, targetX, targetY) {
                detectDragGestures(
                    onDragStart = {
                        dragging = true
                        dragX = targetX
                        dragY = targetY
                    },
                    onDragEnd = {
                        dragging = false
                        val right = dragX + sizePx / 2f >= containerWidthPx / 2f
                        val frac = if (maxY > marginPx) ((dragY - marginPx) / (maxY - marginPx)).coerceIn(0f, 1f) else 0.82f
                        onPositionSaved(right, frac)
                    },
                    onDragCancel = { dragging = false },
                    onDrag = { change, amount ->
                        change.consume()
                        dragX = (dragX + amount.x).coerceIn(marginPx, maxX)
                        dragY = (dragY + amount.y).coerceIn(marginPx, maxY)
                    },
                )
            },
        shape = RoundedCornerShape(16.dp),
        color = Palette.surface,
        shadowElevation = 6.dp,
    ) {
        RdpIconControl(R.drawable.ic_rdp_controls, stringResource(R.string.mobile_show_controls), onClick = onOpen)
    }
}

/** Compact single-row scrollable toolbar shown directly above the soft keyboard or modifier bar. */
@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun RdpKeyboardBar(
    modifiers: Int,
    keyboardVisible: Boolean,
    editReady: Boolean,
    sendReady: Boolean,
    onToggleModifier: (Int) -> Unit,
    onPress: (Int) -> Unit,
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
            listOf("Ctrl" to 1, "Alt" to 2, "Shift" to 4, "Win" to 8).forEach { (label, bit) ->
                val selected = modifiers and bit != 0
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (selected) Palette.accentSoft else Palette.surface,
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { onToggleModifier(bit) },
                ) {
                    Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text(label, fontSize = 12.sp, color = if (selected) Palette.accent else Palette.ink)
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
                    Text("Fn", fontSize = 12.sp, color = if (showFnKeys) Palette.accent else Palette.ink)
                }
            }
            val actionKeys = if (showFnKeys) {
                listOf(
                    "F1" to 0x3b,
                    "F2" to 0x3c,
                    "F3" to 0x3d,
                    "F4" to 0x3e,
                    "F5" to 0x3f,
                    "F6" to 0x40,
                    "F7" to 0x41,
                    "F8" to 0x42,
                    "F9" to 0x43,
                    "F10" to 0x44,
                    "F11" to 0x57,
                    "F12" to 0x58,
                )
            } else {
                listOf(
                    "Esc" to 0x01,
                    "Tab" to 0x0f,
                    "Enter" to 0x1c,
                    "⌫" to 0x0e,
                    "←" to 0x14b,
                    "↑" to 0x148,
                    "↓" to 0x150,
                    "→" to 0x14d,
                    "Del" to 0x153,
                )
            }
            actionKeys.forEach { (label, scan) ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Palette.surface,
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { onPress(scan) },
                ) {
                    Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text(label, fontSize = 12.sp, color = Palette.ink)
                    }
                }
            }
            Surface(shape = RoundedCornerShape(8.dp), color = Palette.surface,
                modifier = Modifier.height(34.dp).clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = editReady, role = Role.Button, onClick = onCopy)) {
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
                Surface(shape = RoundedCornerShape(8.dp), color = Palette.surface,
                    modifier = Modifier.height(34.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onSend)) {
                    Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.rdp_send), fontSize = 12.sp, color = Palette.accent)
                    }
                }
            }
        }
        RdpIconControl(
            R.drawable.ic_chevron_down,
            stringResource(if (keyboardVisible) R.string.rdp_hide_keyboard else R.string.mobile_hide_controls),
            onClick = onHide,
        )
    }
}

internal data class RdpToolAction(
    val icon: Int,
    val label: String,
    val enabled: Boolean = true,
    val selected: Boolean = false,
    val action: () -> Unit,
)

/** Labels wrap naturally at large font scales; the grid changes to two columns. */
@Composable
internal fun RdpToolGrid(actions: List<RdpToolAction>) {
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val columns = when {
        LocalDensity.current.fontScale > 1.2f -> 2
        actions.size == 4 -> if (landscape) 4 else 2
        else -> 3
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        actions.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { item ->
                    Surface(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        shape = RoundedCornerShape(14.dp),
                        color = if (item.selected) Palette.accentSoft else Palette.surface,
                    ) {
                        Column(
                            Modifier.fillMaxWidth().heightIn(min = 84.dp)
                                .clickable(enabled = item.enabled, role = Role.Button, onClick = item.action)
                                .padding(horizontal = 8.dp, vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val color = if (!item.enabled) Palette.muted else if (item.selected) Palette.accent else Palette.ink
                            Icon(painterResource(item.icon), contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
                            Text(item.label, color = color, fontSize = 12.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        }
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

private fun RdpQuality.drawerDetail(): String? = when (this) {
    RdpQuality.ADAPTIVE -> null
    RdpQuality.ECONOMY -> "540p"
    RdpQuality.BALANCED -> "720p"
    RdpQuality.DETAIL -> "1080p"
}

private object RdpGlass {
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

/** One box of [RemoteOptionGroup]; [detail] goes on a second line. */
internal data class RemoteOption(val label: String, val selected: Boolean, val detail: String? = null, val action: () -> Unit)

/**
 * One setting of a session drawer. Every box has the same size, in every setting: they stand in the
 * columns of the tool grid above instead of being as wide as their text.
 */
@Composable
internal fun RemoteOptionGroup(title: String, enabled: Boolean, options: List<RemoteOption>) {
    val columns = if (LocalDensity.current.fontScale > 1.2f) 2 else 3
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = Styles.sectionLabel, color = RdpGlass.muted, modifier = Modifier.padding(bottom = 2.dp))
        options.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { option ->
                    val ink = if (!enabled) RdpGlass.disabled else if (option.selected) RdpGlass.accentText else RdpGlass.chipText
                    Surface(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        shape = RoundedCornerShape(10.dp),
                        color = if (option.selected) RdpGlass.accentBg else RdpGlass.chipBg,
                        border = BorderStroke(1.dp, if (option.selected) RdpGlass.accentBorder else RdpGlass.cardBorder),
                    ) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .selectable(selected = option.selected, enabled = enabled, role = Role.RadioButton, onClick = option.action)
                                .padding(horizontal = 4.dp, vertical = 5.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(option.label, color = ink, fontSize = 13.sp, lineHeight = 16.sp, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            option.detail?.let {
                                Text(it, color = if (enabled && !option.selected) RdpGlass.muted else ink, fontSize = 11.sp, lineHeight = 14.sp, maxLines = 1)
                            }
                        }
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** The picture settings both drawers have. */
@Composable
internal fun RemotePictureOptions(
    enabled: Boolean,
    quality: RdpQuality,
    scaleOption: RdpScale,
    onSelectQuality: (RdpQuality) -> Unit,
    onSelectScale: (RdpScale) -> Unit,
    showScale: Boolean = true,
) {
    RemoteOptionGroup(stringResource(R.string.rdp_quality), enabled,
        listOf(RdpQuality.ADAPTIVE, RdpQuality.ECONOMY, RdpQuality.BALANCED, RdpQuality.DETAIL).map { option ->
            RemoteOption(stringResource(option.title), quality == option, option.drawerDetail()) { onSelectQuality(option) }
        })
    if (!showScale) return
    HorizontalDivider(color = RdpGlass.divider, thickness = 1.dp)
    RemoteOptionGroup(stringResource(R.string.rdp_scale), enabled,
        RdpScale.entries.map { option -> RemoteOption(stringResource(option.title), scaleOption == option) { onSelectScale(option) } })
}

@Composable
private fun RdpGlassToolGrid(actions: List<RdpToolAction>) {
    val columns = if (LocalDensity.current.fontScale > 1.2f) 2 else 3
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        actions.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { item ->
                    val bg = if (item.selected) RdpGlass.accentBg else RdpGlass.card
                    val border = if (item.selected) RdpGlass.accentBorder else RdpGlass.cardBorder
                    val tint = if (!item.enabled) RdpGlass.disabled else if (item.selected) RdpGlass.accentText else RdpGlass.ink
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
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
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

/** Unified dark frosted-glass control drawer: slides from right in landscape, from bottom in portrait. */
@Composable
internal fun BoxScope.RdpRightDrawer(
    visible: Boolean,
    title: String,
    ready: Boolean,
    statusMessage: String?,
    trackpad: Boolean,
    pasteReady: Boolean,
    imageReady: Boolean,
    filesReady: Boolean,
    copyEnabled: Boolean,
    statisticsVisible: Boolean,
    quality: RdpQuality,
    scaleOption: RdpScale,
    autoKeyboard: Boolean,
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
            color = RdpGlass.bg,
            border = BorderStroke(1.dp, RdpGlass.border),
            shadowElevation = 12.dp,
        ) {
            Column(Modifier.fillMaxWidth()) {
                if (!landscape) {
                    Box(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(width = 40.dp, height = 4.dp).clip(CircleShape).background(RdpGlass.handle))
                    }
                }
                if (showGestures) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RdpIconControl(R.drawable.ic_chevron_left, stringResource(R.string.back), tint = RdpGlass.ink, onClick = { onShowGesturesChange(false) })
                        Text(
                            text = stringResource(R.string.rdp_gestures),
                            style = Styles.section,
                            color = RdpGlass.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        RdpIconControl(R.drawable.ic_close, stringResource(R.string.mobile_dismiss), tint = RdpGlass.ink, onClick = onDismiss)
                    }
                    HorizontalDivider(color = RdpGlass.divider, thickness = 1.dp)
                    Column(
                        Modifier
                            .weight(1f, fill = landscape)
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp),
                    ) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = RdpGlass.card,
                            border = BorderStroke(1.dp, RdpGlass.cardBorder),
                        ) {
                            Text(
                                text = stringResource(R.string.rdp_gestures_hint),
                                style = MaterialTheme.typography.bodyMedium,
                                color = RdpGlass.ink,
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
                            color = RdpGlass.ink,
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
                            Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.mobile_dismiss), tint = RdpGlass.ink, modifier = Modifier.size(18.dp))
                        }
                    }
                    HorizontalDivider(color = RdpGlass.divider, thickness = 1.dp)
                    Column(
                        Modifier
                            .weight(1f, fill = landscape)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (statusMessage != null) {
                            Text(statusMessage, style = Styles.hint, color = RdpGlass.muted)
                        }
                        RdpGlassToolGrid(listOf(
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
                        ))
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = RdpGlass.card,
                            border = BorderStroke(1.dp, RdpGlass.cardBorder),
                        ) {
                            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(
                                        enabled = imageReady,
                                        onClick = onSendImage,
                                        border = BorderStroke(1.dp, if (imageReady) RdpGlass.cardBorder else RdpGlass.divider),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            containerColor = RdpGlass.chipBg,
                                            contentColor = RdpGlass.ink,
                                            disabledContentColor = RdpGlass.disabled,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                                    ) {
                                        Text(stringResource(R.string.rdp_clip_choose_image), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    OutlinedButton(
                                        enabled = filesReady,
                                        onClick = onSendFile,
                                        border = BorderStroke(1.dp, if (filesReady) RdpGlass.cardBorder else RdpGlass.divider),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            containerColor = RdpGlass.chipBg,
                                            contentColor = RdpGlass.ink,
                                            disabledContentColor = RdpGlass.disabled,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                                    ) {
                                        Text(stringResource(R.string.rdp_send_files), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                if (!copyEnabled) {
                                    Text(stringResource(R.string.rdp_send_files_disabled), style = Styles.hint, color = RdpGlass.muted)
                                }
                            }
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = RdpGlass.card,
                            border = BorderStroke(1.dp, RdpGlass.cardBorder),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                RemotePictureOptions(ready, quality, scaleOption, onSelectQuality, onSelectScale)
                            }
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = RdpGlass.card,
                            border = BorderStroke(1.dp, RdpGlass.cardBorder),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.rdp_auto_keyboard), style = Styles.rowTitle, color = RdpGlass.ink)
                                    Text(stringResource(R.string.rdp_auto_keyboard_hint), style = Styles.hint, color = RdpGlass.muted)
                                }
                                Switch(
                                    checked = autoKeyboard,
                                    onCheckedChange = onAutoKeyboardChange,
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = Color.White,
                                        checkedTrackColor = Palette.accent,
                                        uncheckedThumbColor = RdpGlass.chipText,
                                        uncheckedTrackColor = RdpGlass.chipBg,
                                        uncheckedBorderColor = RdpGlass.cardBorder,
                                    ),
                                )
                            }
                        }
                    }
                    HorizontalDivider(color = RdpGlass.divider, thickness = 1.dp)
                    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
                        if (confirmingDisconnect) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(stringResource(R.string.mobile_disconnect_body), style = Styles.hint, color = RdpGlass.muted)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = { confirmingDisconnect = false },
                                        border = BorderStroke(1.dp, RdpGlass.cardBorder),
                                        colors = ButtonDefaults.outlinedButtonColors(containerColor = RdpGlass.chipBg, contentColor = RdpGlass.ink),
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
                                border = BorderStroke(1.dp, RdpGlass.dangerBorder),
                                colors = ButtonDefaults.outlinedButtonColors(containerColor = RdpGlass.dangerBg, contentColor = RdpGlass.dangerText),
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
