package net.calabi.app.rdp

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

internal data class RdpClipboardResult(
    val id: Int = 0,
    val error: Int = 0,
    val text: String? = null,
    val sending: Boolean = false,
    val pendingId: Int = 0,
)

// Cancellation/supersession does not produce a native result for the old id.
// Stop waiting immediately so a new remote copy can be shared while foreground.
internal suspend fun StateFlow<RdpClipboardResult>.awaitClipboardResult(request: Int): RdpClipboardResult? =
    first { it.id == request || it.pendingId != request }.takeIf { it.id == request }
