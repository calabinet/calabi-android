package net.calabi.app

import net.calabi.app.rdp.RdpClipboardSharing
import net.calabi.app.rdp.RdpRemoteClipboard
import org.junit.Assert.*
import org.junit.Test

class RdpClipboardSharingTest {
    @Test fun nativeCopyKeepsFilesAndImagesOnComputerWithoutPullingOldText() {
        val sync = RdpClipboardSharing()
        val old = RdpRemoteClipboard(1, true)
        sync.resume("phone", old)
        val staleRead = sync.take()!!
        sync.beginRemoteCopy("phone", old)
        assertNull(sync.complete(staleRead, true, "old selection"))
        sync.pause()
        sync.resume("phone", old.copy(refresh = 1))
        assertNull(sync.take()) // Waiting for Ctrl+C, not rereading the previous selection.
        assertNull(sync.preparePaste("phone", old.copy(refresh = 1)))
        val file = RdpRemoteClipboard(2, false)
        sync.remoteChanged(file)
        assertTrue(sync.remoteOwner)
        assertNull(sync.take()) // Copying files does not download them.
        assertNull(sync.preparePaste("phone", file))
        sync.pause()
        sync.resume("phone", file)
        assertNull(sync.preparePaste("phone", file)) // Old phone text must not overwrite the file.
    }

    @Test fun nativeCopyWorksWithoutFormatNotificationsAndNewPhoneCopyStillWins() {
        val sync = RdpClipboardSharing()
        val unknown = RdpRemoteClipboard()
        sync.beginRemoteCopy("old phone", unknown)
        assertNull(sync.preparePaste("old phone", unknown))
        val paste = sync.preparePaste("new phone", unknown)!!
        assertEquals("new phone", paste.text)
        sync.pause() // UI pauses sharing while the manual publish runs.
        assertTrue(sync.finishPaste(paste, "new phone", unknown))
        assertNull(sync.preparePaste("new phone", unknown)) // Already published; native paste.
    }

    @Test fun completedRemoteCopyTextStillSharesToPhoneWithoutEcho() {
        val sync = RdpClipboardSharing()
        val before = RdpRemoteClipboard(1, true)
        sync.beginRemoteCopy("phone", before)
        sync.resume("phone", RdpRemoteClipboard(2, true))
        val read = sync.take()!!
        assertEquals("selection", sync.complete(read, true, "selection"))
        assertNull(sync.preparePaste("selection", RdpRemoteClipboard(2, true)))
        assertTrue(sync.remoteOwner)
    }

    @Test fun unchangedOrNonTextPhoneClipboardUsesNativePaste() {
        val sync = RdpClipboardSharing()
        val remote = RdpRemoteClipboard()
        assertNull(sync.preparePaste(null, remote))
        val paste = sync.preparePaste("phone copy", remote)!!
        assertTrue(sync.finishPaste(paste, "phone copy", remote))
        assertNull(sync.preparePaste("phone copy", remote))
        sync.manualOffer() // An explicitly published image must survive subsequent paste.
        assertNull(sync.preparePaste("phone copy", remote))
        assertNull(sync.preparePaste(null, remote))
    }

    @Test fun pasteSendFailureCanRetryAndLaterCopiesCancelThePaste() {
        val sync = RdpClipboardSharing()
        val remote = RdpRemoteClipboard(1, false)
        sync.resume("old", remote)
        val first = sync.preparePaste("new phone", remote)!!
        sync.pause()
        // No success acknowledgement: retry the same phone contents.
        assertEquals(first, sync.preparePaste("new phone", remote))
        assertFalse(sync.finishPaste(first, "newer phone", remote))
        assertEquals("newer phone", sync.preparePaste("newer phone", remote)!!.text)
        assertFalse(sync.finishPaste(first, "newer phone", RdpRemoteClipboard(2, false)))
        assertNull(sync.preparePaste("newer phone", RdpRemoteClipboard(2, false)))
    }

    @Test fun wireRetryDoesNotImpersonateANewCopyOrOverwritePendingPhoneText() {
        val sync = RdpClipboardSharing()
        val before = RdpRemoteClipboard(1, true)
        sync.resume("old", before)
        sync.take()
        val retry = before.copy(refresh = 1)
        sync.remoteChanged(retry)
        assertEquals(before.revision, retry.revision)
        assertNotNull(sync.take())
        sync.phoneChanged("new phone")
        sync.remoteChanged(retry.copy(refresh = 2))
        assertEquals("new phone", sync.take()!!.text)
        assertFalse(sync.remoteOwner)
    }
    @Test fun explicitCopyToPhoneDoesNotEchoTheCopiedSelectionBack() {
        val sync = RdpClipboardSharing()
        sync.resume("old", RdpRemoteClipboard(1, true))
        sync.pause()
        sync.acceptCopiedText("selected remote text")
        sync.phoneChanged("selected remote text")
        assertTrue(sync.remoteOwner)
        assertNull(sync.take())
        sync.resume("selected remote text", RdpRemoteClipboard(1, true))
        assertNull(sync.take()!!.text)
    }
    @Test fun initialRemoteTextWinsWithoutPublishingStalePhoneText() {
        val sync = RdpClipboardSharing()
        sync.resume("old phone", RdpRemoteClipboard(1, true))
        val pull = sync.take()!!
        assertNull(pull.text)
        assertEquals("new PC", sync.complete(pull, true, "new PC"))
        sync.phoneChanged("new PC")
        assertNull(sync.take()) // Android's notification for our write must not echo.
        assertTrue(sync.remoteOwner)
        sync.remoteChanged(RdpRemoteClipboard(2, true))
        assertNull(sync.complete(sync.take()!!, true, "new PC")) // No redundant phone write.
    }

    @Test fun phoneCopyPublishesWithoutRequestingPasteOrPullingItBack() {
        val sync = RdpClipboardSharing()
        sync.resume("old", RdpRemoteClipboard())
        assertNull(sync.take())
        sync.phoneChanged("copied")
        val send = sync.take()!!
        assertEquals("copied", send.text)
        assertNull(sync.complete(send, true, null))
        assertFalse(sync.remoteOwner)
        sync.phoneChanged("copied")
        assertNull(sync.take())
        sync.pause()
        sync.resume("copied", RdpRemoteClipboard())
        assertNull(sync.take())
    }

    @Test fun newerLocalCopyRejectsInFlightComputerText() {
        val sync = RdpClipboardSharing()
        sync.resume("old", RdpRemoteClipboard(1, true))
        val oldPull = sync.take()!!
        sync.phoneChanged("phone wins")
        assertNull(sync.complete(oldPull, true, "stale PC"))
        assertEquals("phone wins", sync.take()!!.text)
    }

    @Test fun newerRemoteCopyRejectsInFlightComputerText() {
        val sync = RdpClipboardSharing()
        sync.resume("old", RdpRemoteClipboard(1, true))
        val oldPull = sync.take()!!
        sync.remoteChanged(RdpRemoteClipboard(2, true))
        assertNull(sync.complete(oldPull, true, "stale PC"))
        val freshPull = sync.take()!!
        assertEquals("latest PC", sync.complete(freshPull, true, "latest PC"))
    }

    @Test fun remoteFileOrImageKeepsRemotePasteAndDoesNotReplacePhoneText() {
        val sync = RdpClipboardSharing()
        sync.resume("keep phone", RdpRemoteClipboard(1, true))
        val oldPull = sync.take()!!
        sync.remoteChanged(RdpRemoteClipboard(2, false))
        assertTrue(sync.remoteOwner)
        assertNull(sync.take())
        assertNull(sync.complete(oldPull, true, "stale text"))
        sync.pause()
        sync.resume("keep phone", RdpRemoteClipboard(2, false))
        assertNull(sync.take())
    }

    @Test fun copyWhileAwayWinsOnResumeAndPauseRejectsLateReads() {
        val sync = RdpClipboardSharing()
        sync.resume("old phone", RdpRemoteClipboard(1, true))
        val pull = sync.take()!!
        sync.pause()
        assertNull(sync.complete(pull, true, "late PC"))
        sync.resume("copied in another app", RdpRemoteClipboard(2, true))
        assertEquals("copied in another app", sync.take()!!.text)
        assertFalse(sync.remoteOwner)
    }

    @Test fun interruptedSendRetriesOnResumeButManualImageDoesNotResendOldText() {
        val sync = RdpClipboardSharing()
        sync.resume("old", RdpRemoteClipboard())
        sync.phoneChanged("phone")
        sync.take()!!
        sync.pause()
        sync.resume("phone", RdpRemoteClipboard())
        assertEquals("phone", sync.take()!!.text)
        sync.manualOffer()
        sync.pause()
        sync.resume("phone", RdpRemoteClipboard())
        assertNull(sync.take())
    }

    @Test fun failedReadDoesNotErasePhoneAndRemoteTextRefreshesOnReturn() {
        val sync = RdpClipboardSharing()
        sync.resume("keep", RdpRemoteClipboard(1, true))
        assertNull(sync.complete(sync.take()!!, false, null))
        sync.pause()
        sync.resume("keep", RdpRemoteClipboard(1, true))
        assertNotNull(sync.take())
    }
}
