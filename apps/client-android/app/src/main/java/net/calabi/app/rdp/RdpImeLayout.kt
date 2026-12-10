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

    /**
     * Exact bottom padding for the IME helper bar in pixels.
     * Never exceeds the physical overlap between the Compose root view and the visible display frame,
     * preventing double-padding when adjustResize and WindowInsets.safeDrawing both report insets
     * after returning from the background.
     */
    fun effectiveKeyboardBottomPadding(
        insetImePx: Int,
        contentBottom: Int,
        visibleBottom: Int,
        windowTop: Int,
        windowHeight: Int,
    ): Int {
        if (insetImePx > 0) {
            if (windowHeight > 0 && contentBottom > windowTop) {
                val resizedBySystem = (windowTop + windowHeight - contentBottom).coerceAtLeast(0)
                return (insetImePx - resizedBySystem).coerceAtLeast(0)
            }
            return insetImePx
        }
        return legacyBottomPadding(windowTop, windowHeight, contentBottom, visibleBottom)
    }
}
