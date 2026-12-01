package net.calabi.app.rdp

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.runtime.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** Installed only for an active foreground desktop; manual dialogs keep their own request. */
@Composable
internal fun RdpClipboardSync(
    session: RdpSession,
    manager: ClipboardManager,
    sharing: RdpClipboardSharing,
    active: Boolean,
    canAccess: () -> Boolean,
) {
    val remote by session.remoteClipboard.collectAsState()
    val wake = remember(session) { Channel<Unit>(Channel.CONFLATED) }
    val access by rememberUpdatedState(canAccess)
    fun phoneText(): String? = runCatching {
        val clip = manager.primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.toString() else null
        text?.let { RdpClipboardText.windows(it) }
    }.getOrNull()

    DisposableEffect(session, active) {
        if (!active) return@DisposableEffect onDispose { }
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            if (access()) { sharing.phoneChanged(phoneText()); wake.trySend(Unit) }
        }
        manager.addPrimaryClipChangedListener(listener)
        sharing.resume(phoneText(), session.remoteClipboard.value)
        wake.trySend(Unit)
        onDispose {
            manager.removePrimaryClipChangedListener(listener)
            sharing.pause()
        }
    }
    LaunchedEffect(session, active, remote) {
        if (active) { sharing.remoteChanged(remote); wake.trySend(Unit) }
    }
    LaunchedEffect(session, active) {
        if (!active) return@LaunchedEffect
        var request = 0
        try {
            while (true) {
                wake.receive()
                while (true) {
                    val action = sharing.take() ?: break
                    request = session.clipboard(action.text)
                    val result = withTimeoutOrNull(9000) {
                        session.clipboardResult.awaitClipboardResult(request)
                    }
                    val text = result?.text?.let { runCatching { RdpClipboardText.windows(it) }.getOrNull() }
                    sharing.remoteChanged(session.remoteClipboard.value)
                    val publish = if (access()) sharing.complete(action, result?.error == 0, text) else null
                    if (publish != null) {
                        // Policy updates before Android notifies listeners, preventing feedback.
                        runCatching { manager.setPrimaryClip(ClipData.newPlainText("Calabi", publish.replace("\r\n", "\n"))) }
                    }
                    session.cancelClipboard(request)
                    request = 0
                }
            }
        } finally {
            if (request != 0) session.cancelClipboard(request)
        }
    }
}
