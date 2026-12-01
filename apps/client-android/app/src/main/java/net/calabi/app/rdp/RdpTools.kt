package net.calabi.app.rdp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.calabi.app.R

@Composable
internal fun RdpSendDialog(imageReady: Boolean, filesReady: Boolean, onImage: () -> Unit,
    onFile: () -> Unit, dismiss: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.rdp_send)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.rdp_send_hint), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(enabled = imageReady, onClick = onImage, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.rdp_clip_choose_image))
            }
            OutlinedButton(enabled = filesReady, onClick = onFile, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.rdp_send_files))
            }
            if (!filesReady) Text(stringResource(R.string.rdp_send_files_disabled), style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.settings_cancel)) } })
}

internal data class RdpShortcut(val label: String, val modifiers: IntArray, val scan: Int)
internal object RdpShortcuts {
    val items = listOf(
        RdpShortcut("Ctrl+A", intArrayOf(0x1d), 0x1e), RdpShortcut("Ctrl+C", intArrayOf(0x1d), 0x2e),
        RdpShortcut("Ctrl+V", intArrayOf(0x1d), 0x2f), RdpShortcut("Ctrl+X", intArrayOf(0x1d), 0x2d),
        RdpShortcut("Ctrl+Z", intArrayOf(0x1d), 0x2c), RdpShortcut("Ctrl+Y", intArrayOf(0x1d), 0x15),
        RdpShortcut("Ctrl+F", intArrayOf(0x1d), 0x21), RdpShortcut("Ctrl+S", intArrayOf(0x1d), 0x1f),
        RdpShortcut("Ctrl+Shift+Z", intArrayOf(0x1d, 0x2a), 0x2c),
        RdpShortcut("Ctrl+Home", intArrayOf(0x1d), 0x147), RdpShortcut("Ctrl+End", intArrayOf(0x1d), 0x14f),
        RdpShortcut("Shift+Tab", intArrayOf(0x2a), 0x0f),
        RdpShortcut("Shift+←", intArrayOf(0x2a), 0x14b), RdpShortcut("Shift+→", intArrayOf(0x2a), 0x14d),
        RdpShortcut("Shift+Home", intArrayOf(0x2a), 0x147), RdpShortcut("Shift+End", intArrayOf(0x2a), 0x14f),
        RdpShortcut("Ctrl+←", intArrayOf(0x1d), 0x14b), RdpShortcut("Ctrl+→", intArrayOf(0x1d), 0x14d),
        RdpShortcut("Alt+Tab", intArrayOf(0x38), 0x0f), RdpShortcut("Alt+F4", intArrayOf(0x38), 0x3e),
        RdpShortcut("Win+D", intArrayOf(0x15b), 0x20), RdpShortcut("Win+E", intArrayOf(0x15b), 0x12),
        RdpShortcut("Ctrl+Shift+Esc", intArrayOf(0x1d, 0x2a), 0x01),
        RdpShortcut("Ctrl+Alt+End", intArrayOf(0x1d, 0x38), 0x14f),
        RdpShortcut("←", intArrayOf(), 0x14b), RdpShortcut("↑", intArrayOf(), 0x148),
        RdpShortcut("→", intArrayOf(), 0x14d), RdpShortcut("↓", intArrayOf(), 0x150),
        RdpShortcut("Home", intArrayOf(), 0x147), RdpShortcut("End", intArrayOf(), 0x14f),
        RdpShortcut("PgUp", intArrayOf(), 0x149), RdpShortcut("PgDn", intArrayOf(), 0x151),
        RdpShortcut("Delete", intArrayOf(), 0x153), RdpShortcut("F2", intArrayOf(), 0x3c), RdpShortcut("F5", intArrayOf(), 0x3f),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun RdpShortcutDialog(session: RdpSession, dismiss: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.rdp_shortcuts)) }, text = {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                RdpShortcuts.items.forEach { shortcut ->
                    TextButton(onClick = {
                        session.view?.shortcut(shortcut.modifiers, shortcut.scan)
                        dismiss()
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text(shortcut.label, fontSize = 12.sp) }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(android.R.string.cancel)) } })
}

internal object RdpClipboardText {
    const val MAX = 32768
    fun windows(text: String): String {
        val result = text.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\r\n")
        require(result.length <= MAX && '\u0000' !in result)
        var i = 0
        while (i < result.length) {
            val c = result[i++]
            require(!c.isLowSurrogate())
            if (c.isHighSurrogate()) require(i < result.length && result[i++].isLowSurrogate())
        }
        return result
    }
}
