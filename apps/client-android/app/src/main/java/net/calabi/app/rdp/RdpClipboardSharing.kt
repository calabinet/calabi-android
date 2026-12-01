package net.calabi.app.rdp

internal data class RdpRemoteClipboard(val revision: Long = 0, val hasText: Boolean = false, val refresh: Long = 0)

/** Main-thread policy. Non-text copies change ownership but never clear the other clipboard. */
internal class RdpClipboardSharing {
    data class Action(val version: Long, val text: String? = null)
    data class Paste(val text: String, val remoteRevision: Long)
    var remoteOwner = false
        private set
    private var initialized = false
    private var phone: String? = null
    private var remoteRevision = 0L
    private var remoteRefresh = 0L
    private var version = 0L
    private var phoneNeedsSend = false
    private var pending: Action? = null
    private var copyRevision: Long? = null


    fun resume(currentPhone: String?, remote: RdpRemoteClipboard) {
        if (initialized && currentPhone != phone) {
            // A copy made while away from RDP takes precedence on returning.
            remoteRevision = remote.revision
            remoteRefresh = remote.refresh
            phoneChanged(currentPhone)
        } else {
            initialized = true
            phone = currentPhone
            if (remote.revision != remoteRevision || remote.refresh != remoteRefresh) remoteChanged(remote)
            else if (remoteOwner && remote.hasText && copyRevision == null) pending = Action(++version)
            else if (phoneNeedsSend && phone != null) pending = Action(++version, phone)
        }
    }

    fun phoneChanged(text: String?) {
        if (initialized && text == phone) return // Includes our own setPrimaryClip notification.
        initialized = true
        phone = text
        copyRevision = null
        remoteOwner = false
        phoneNeedsSend = text != null
        ++version
        pending = text?.let { Action(version, it) }
    }

    fun remoteChanged(remote: RdpRemoteClipboard) {
        if (remote.revision == remoteRevision && remote.refresh == remoteRefresh) return
        val retryOnly = remote.revision == remoteRevision
        remoteRefresh = remote.refresh
        if (retryOnly && copyRevision != null) return
        if (retryOnly && !remoteOwner) return
        remoteRevision = remote.revision
        copyRevision = null
        remoteOwner = true
        phoneNeedsSend = false
        ++version
        pending = if (remote.hasText) Action(version) else null
    }

    fun take(): Action? = pending.also { pending = null }

    /** Returns text to publish locally only if neither side has copied anything newer. */
    fun complete(action: Action, success: Boolean, text: String?): String? {
        if (action.version != version || !success) return null
        if (action.text != null) {
            phoneNeedsSend = false
            return null
        }
        if (text == null) return null
        if (phone == text) return null
        phone = text
        return text
    }

    fun pause() { ++version; pending = null }

    // Ctrl+C owns the remote clipboard immediately. Do not re-offer old phone
    // text or pull the old selection while Windows is producing the new formats.
    fun beginRemoteCopy(currentPhone: String?, remote: RdpRemoteClipboard) {
        initialized = true; phone = currentPhone
        remoteRevision = remote.revision; remoteRefresh = remote.refresh
        copyRevision = remote.revision
        remoteOwner = true; phoneNeedsSend = false
        pause()
    }

    // Native Ctrl+V is the default, including files, images and local image offers.
    // Only a genuinely new phone text copy still awaiting publication needs a send.
    fun preparePaste(currentPhone: String?, remote: RdpRemoteClipboard): Paste? {
        resume(currentPhone, remote)
        return if (!remoteOwner && phoneNeedsSend) phone?.let { Paste(it, remote.revision) } else null
    }

    // A phone send can finish after another remote/local copy. Never paste it then.
    fun finishPaste(paste: Paste, currentPhone: String?, remote: RdpRemoteClipboard): Boolean {
        resume(currentPhone, remote)
        if (remoteOwner || paste.remoteRevision != remote.revision || paste.text != currentPhone) return false
        phoneNeedsSend = false
        pause()
        return true
    }

    fun manualOffer() { copyRevision = null; remoteOwner = false; phoneNeedsSend = false; ++version; pending = null }

    fun acceptCopiedText(text: String) {
        initialized = true; phone = text; remoteOwner = true; phoneNeedsSend = false
        ++version; pending = null
    }
}
