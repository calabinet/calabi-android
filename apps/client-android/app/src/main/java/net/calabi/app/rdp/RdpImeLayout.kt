package net.calabi.app.rdp

/** Screen coordinates throughout; only reserve the overlap not already handled by resize. */
internal object RdpImeLayout {
    fun legacyBottomPadding(windowTop: Int, windowHeight: Int, contentBottom: Int, visibleBottom: Int): Int {
        if (windowHeight <= 0 || visibleBottom <= windowTop) return 0
        val covered = (windowTop + windowHeight - visibleBottom).coerceAtLeast(0)
        // Ignore navigation bars and transient system UI, as in the fullscreen IME fallback.
        if (covered <= windowHeight * 0.15f) return 0
        return (contentBottom - visibleBottom).coerceIn(0, covered)
    }
}
