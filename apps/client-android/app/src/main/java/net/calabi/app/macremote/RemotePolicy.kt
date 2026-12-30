package net.calabi.app.macremote

import kotlin.math.abs

/** Decisions of a running remote session that need no Android classes. */
internal object RemotePolicy {
    /** The lowest the hosts take. The frame rate stays: a Mac makes its virtual display again for that. */
    const val BACKGROUND_BITRATE = 200_000

    /**
     * Whether the display already has (about) the size asked for. Another size makes Windows arrange
     * its desktop and taskbar again, so a few pixels are not worth it.
     */
    fun sameDisplay(sent: VirtualRequest?, next: VirtualRequest, adaptive: Boolean, windows: Boolean): Boolean {
        if (sent == null || sent.scale != next.scale || sent.hz != next.hz) return false
        val slack = if (!adaptive) 1 else if (windows) 48 else 16
        return abs(sent.w - next.w) < slack && abs(sent.h - next.h) < slack
    }

    /**
     * What to send for the choices made, or null when nothing is to change. A screen is left alone
     * until something is chosen for it, and put back when both choices are taken back.
     */
    fun physicalRequest(last: PhysicalRequest?, id: Long, choice: ScreenChoice): PhysicalRequest? {
        val next = PhysicalRequest(id, choice.size?.first ?: 0, choice.size?.second ?: 0, choice.scale ?: 0)
        val now = last?.takeIf { it.id == id } ?: PhysicalRequest(id, 0, 0, 0)
        return next.takeIf { it != now }
    }

    /** How long a dropped session is tried for, and how often: a computer being updated is back by then. */
    const val RECONNECT_GIVE_UP_MS = 180_000L
    const val RECONNECT_GAP_MS = 3_000L

    /** The host going away (an update, a network change), as opposed to somebody ending the session. */
    fun interrupted(reason: String, windows: Boolean): Boolean {
        val r = reason.trim().lowercase()
        // The computer may be standing there unlocked: a person has to look.
        if ("unconfirmed" in r) return false
        return r == "controller disconnected" || r == "controller silent for too long" || r == "daemon stopping" ||
            (windows && r.isEmpty()) || (!windows && (r == "the guard failed: terminated_by_signal_15" ||
                r.startsWith("controller connection failed: ")))
    }

    /** Whether a failed connection is worth another try. [again] is true while a session is being brought back. */
    fun retriable(code: String, again: Boolean): Boolean = when (code) {
        "closed", "offline", "timeout" -> true
        "refused", "busy" -> again
        else -> false
    }

    /** Why a session ended, when that is a sentence; a bare code such as "local_exit" is not for people. */
    fun readableReason(reason: String): String? =
        reason.trim().takeIf { it.isNotEmpty() && !it.matches(Regex("[A-Za-z0-9_.:-]+")) }
}
