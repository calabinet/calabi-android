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
}
