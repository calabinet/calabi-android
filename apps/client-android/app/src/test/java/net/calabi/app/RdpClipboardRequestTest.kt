package net.calabi.app

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.calabi.app.rdp.RdpClipboardResult
import net.calabi.app.rdp.RdpClipboardSharing
import net.calabi.app.rdp.RdpRemoteClipboard
import net.calabi.app.rdp.awaitClipboardResult
import org.junit.Assert.*
import org.junit.Test

class RdpClipboardRequestTest {
    @Test fun cancelledOldReadDoesNotDelaySharingTheNewRemoteSelection() = runBlocking {
        withTimeout(2000) {
            val sharing = RdpClipboardSharing()
            val before = RdpRemoteClipboard(1, true)
            sharing.resume("phone", before)
            val oldRead = sharing.take()!!
            val state = MutableStateFlow(RdpClipboardResult(pendingId = 7))
            val oldWait = async(start = CoroutineStart.UNDISPATCHED) { state.awaitClipboardResult(7) }
            val legacyWait = async(start = CoroutineStart.UNDISPATCHED) { state.first { it.id == 7 } }
            assertFalse(oldWait.isCompleted)
            // This is Session.cancelClipboard followed by the keyboard Copy action.
            state.value = RdpClipboardResult()
            sharing.beginRemoteCopy("phone", before)
            sharing.remoteChanged(RdpRemoteClipboard(2, true))
            val result = oldWait.await()
            assertNull(result) // Reset must not impersonate a successful empty read.
            assertNull(sharing.complete(oldRead, result?.error == 0, result?.text))
            val freshRead = sharing.take()!!
            state.value = RdpClipboardResult(pendingId = 8)
            val freshWait = async(start = CoroutineStart.UNDISPATCHED) { state.awaitClipboardResult(8) }
            state.value = RdpClipboardResult(id = 8, text = "new selection")
            val fresh = freshWait.await()!!
            assertEquals("new selection", sharing.complete(freshRead, fresh.error == 0, fresh.text))
            assertFalse(legacyWait.isCompleted) // The previous production predicate remains stuck on these same events.
            legacyWait.cancel()
        }
    }

    @Test fun replacementRequestUnblocksOldWaitWithoutConsumingItsResult() = runBlocking {
        withTimeout(2000) {
            val state = MutableStateFlow(RdpClipboardResult(pendingId = 7))
            val wait = async(start = CoroutineStart.UNDISPATCHED) { state.awaitClipboardResult(7) }
            state.value = RdpClipboardResult(pendingId = 8, sending = true)
            assertNull(wait.await())
            assertEquals(8, state.value.pendingId)
        }
    }

    @Test fun completedResultsRemainAvailableWhenTheyArriveBeforeTheWait() = runBlocking {
        val result = RdpClipboardResult(id = 8, text = "")
        assertEquals(result, MutableStateFlow(result).awaitClipboardResult(8))
        val failure = RdpClipboardResult(id = 8, error = 5)
        assertEquals(failure, MutableStateFlow(failure).awaitClipboardResult(8))
        assertNull(MutableStateFlow(RdpClipboardResult(id = 9, text = "unrelated")).awaitClipboardResult(8))
    }
}
