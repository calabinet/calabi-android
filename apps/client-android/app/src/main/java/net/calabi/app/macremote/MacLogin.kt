package net.calabi.app.macremote

/** Decisions while a Mac is signed in through its login window (matches desktop session.ts). */
internal object MacLogin {
    const val WAKE_INTERVAL_MS = 1_500L
    const val WAKE_NUDGES = 8

    /**
     * Right after a login macOS counts the session as unlocked while it still shows "logging in".
     * The desktop is ready to be uncovered once the login is done and its first picture is here.
     */
    /** Reports a second apart before a shut lid is told: an external screen may still be waking. */
    const val LID_REPORTS = 3

    /** How often in a row the Mac has said that its lid is shut and no screen is lit. */
    fun lidReports(before: Int, closed: Boolean): Int = if (closed) (before + 1).coerceAtMost(LID_REPORTS) else 0

    fun desktopReady(afterLogin: Boolean, loginDone: Boolean, hasPicture: Boolean): Boolean =
        !afterLogin || (loginDone && hasPicture)

    /** Whether a login window that is still dark gets one more nudge. */
    fun nudge(phase: MacLoginPhase, lit: Boolean, sent: Int): Boolean =
        phase == MacLoginPhase.WAKING && !lit && sent < WAKE_NUDGES

    /** Shift and Control in turn: five Shifts in a row can switch Sticky Keys on. */
    fun nudgeKey(sent: Int): Int = if (sent % 2 == 0) MacRfbClient.KEY_SHIFT_L else MacRfbClient.KEY_CONTROL_L
}
