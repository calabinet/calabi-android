package net.calabi.app

import net.calabi.app.rdp.RdpCaptionButtons
import net.calabi.app.rdp.RdpCaptionRect
import org.junit.Assert.*
import org.junit.Test

class RdpCaptionButtonsTest {
    private val buttons = RdpCaptionButtons(1280, 720,
        RdpCaptionRect(1140, 1, 1187, 36), RdpCaptionRect(1235, 1, 1279, 36), 1000)

    @Test fun onlyMinimizeAndCloseUseMouse() {
        assertTrue(buttons.mouseOnly(1150f, 16f, 1280, 720, 1100))
        assertTrue(buttons.mouseOnly(1250f, 16f, 1280, 720, 1100))
        assertFalse(buttons.mouseOnly(1200f, 16f, 1280, 720, 1100)) // Maximize stays native.
        assertFalse(buttons.mouseOnly(500f, 300f, 1280, 720, 1100)) // App content stays native.
        assertFalse(buttons.mouseOnly(1150f, 36f, 1280, 720, 1100)) // Right/bottom exclusive.
    }
    @Test fun oldOrMismatchedGeometryKeepsNativeTouch() {
        assertFalse(buttons.mouseOnly(1150f, 16f, 1280, 720, 2501))
        assertFalse(buttons.mouseOnly(1150f, 16f, 1280, 720, 999))
        assertFalse(buttons.mouseOnly(1150f, 16f, 1920, 1080, 1100))
        assertFalse(buttons.mouseOnly(1150f, 16f, 720, 1280, 1100))
    }
    @Test fun malformedOrEmptyRectanglesAreNotMouseHotspots() {
        for (bad in listOf(RdpCaptionRect(-1,0,1280,720), RdpCaptionRect(0,0,1281,720), RdpCaptionRect(100,100,50,50), RdpCaptionRect(0,0,0,0))) {
            assertFalse(buttons.copy(minimize = bad, close = bad).mouseOnly(1150f,16f,1280,720,1100))
        }
        assertFalse(buttons.mouseOnly(Float.NaN,16f,1280,720,1100))
    }
}
