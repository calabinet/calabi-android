package net.calabi.app

import net.calabi.app.rdp.RdpImeLayout
import org.junit.Assert.assertEquals
import org.junit.Test

class RdpImeLayoutTest {
    @Test fun fullscreenKeyboardReservesOnlyTheActualOverlap() {
        assertEquals(470, RdpImeLayout.legacyBottomPadding(0, 1080, 1080, 610))
        // On return from the background, Android may already have resized the content.
        assertEquals(0, RdpImeLayout.legacyBottomPadding(0, 1080, 610, 610))
        assertEquals(120, RdpImeLayout.legacyBottomPadding(0, 1080, 730, 610))
        // Closing the keyboard restores the full content without leftover padding.
        assertEquals(0, RdpImeLayout.legacyBottomPadding(0, 1080, 1080, 1080))
    }

    @Test fun screenOriginAndSystemBarsDoNotBecomeKeyboardPadding() {
        assertEquals(470, RdpImeLayout.legacyBottomPadding(80, 1080, 1160, 690))
        assertEquals(0, RdpImeLayout.legacyBottomPadding(80, 1080, 1160, 1110))
        assertEquals(0, RdpImeLayout.legacyBottomPadding(80, 0, 1160, 690))
        assertEquals(0, RdpImeLayout.legacyBottomPadding(80, 1080, 1160, 0))
        assertEquals(0, RdpImeLayout.legacyBottomPadding(0, 610, 610, 610))
    }

    @Test fun effectiveKeyboardBottomPaddingCapsAtPhysicalOverlap() {
        // After waking from background, adjustResize may already shrink contentBottom to 960 while
        // WindowInsets.ime still reports the full 470px keyboard height -> cap at 960 - 610 = 350px.
        assertEquals(350, RdpImeLayout.effectiveKeyboardBottomPadding(470, 960, 610, 0, 1080))
        // When adjustResize already shrank contentBottom all the way to visibleBottom (610), add 0px.
        assertEquals(0, RdpImeLayout.effectiveKeyboardBottomPadding(470, 610, 610, 0, 1080))
        // Normal edge-to-edge (no resize): full 470px inset applies; mid-animation smaller inset wins.
        assertEquals(470, RdpImeLayout.effectiveKeyboardBottomPadding(470, 1080, 610, 0, 1080))
        assertEquals(200, RdpImeLayout.effectiveKeyboardBottomPadding(200, 1080, 610, 0, 1080))
        // Android 10 fullscreen fallback (insetImePx == 0) uses legacy overlap.
        assertEquals(470, RdpImeLayout.effectiveKeyboardBottomPadding(0, 1080, 610, 0, 1080))
        assertEquals(0, RdpImeLayout.effectiveKeyboardBottomPadding(0, 610, 610, 0, 1080))
    }
}
