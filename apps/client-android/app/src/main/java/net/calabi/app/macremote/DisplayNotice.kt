package net.calabi.app.macremote

internal data class VirtualRequest(val w: Int, val h: Int, val scale: Int, val hz: Int)

/** What to set on a Windows computer's own screen; 0 is what it had before the session. */
internal data class PhysicalRequest(val id: Long, val w: Int, val h: Int, val scale: Int)

/** What was chosen for the computer's own screen; null leaves it alone. */
internal data class ScreenChoice(val size: Pair<Int, Int>? = null, val scale: Int? = null)

internal data class DisplayNotice(val hz: Int, val actualHz: Int, val scale: Int, val actualScale: Int,
    /** About the computer's own screen, not a made-up one. */
    val own: Boolean = false,
) {
    val warnHz get() = hz > 0 && (actualHz == 0 || actualHz < hz - 1)
    val warnScale get() = scale > 0 && actualScale != scale
}
