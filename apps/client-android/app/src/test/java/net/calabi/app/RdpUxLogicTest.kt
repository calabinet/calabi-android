package net.calabi.app

import net.calabi.app.rdp.RdpErrors
import net.calabi.app.rdp.RdpPointerMath
import net.calabi.app.rdp.RdpQuality
import net.calabi.app.rdp.RdpScale
import net.calabi.app.rdp.RdpView
import net.calabi.app.rdp.RdpViewportMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RdpUxLogicTest {
    @Test fun scaleResolvesComfortablyForPhoneDensities() {
        assertEquals(100, RdpScale.AUTO.resolve(3.0f, RdpQuality.ECONOMY, 2340))
        assertEquals(100, RdpScale.AUTO.resolve(3.0f, RdpQuality.BALANCED))
        assertEquals(150, RdpScale.AUTO.resolve(3.0f, RdpQuality.DETAIL))
        assertEquals(150, RdpScale.AUTO.resolve(3.0f, RdpQuality.ADAPTIVE, 2340, 1080))
        assertEquals(150, RdpScale.AUTO.resolve(3.0f, RdpQuality.ADAPTIVE, 2253, 1044))
        assertEquals(125, RdpScale.AUTO.resolve(2.0f, RdpQuality.ADAPTIVE, 1600, 900))
        assertEquals(175, RdpScale.clampDesktopScale(175))
        assertEquals(100, RdpScale.clampDesktopScale(50))
        assertEquals(500, RdpScale.clampDesktopScale(900))
        assertEquals(150, RdpScale.SCALE_150.resolve(1.0f, RdpQuality.ECONOMY, 800))
    }

    @Test fun autoScaleLeavesSpaceForDesktopWindowsAcrossRotation() {
        // 1080p+ landscape gets 150% (matching Windows 1080p default), while narrow portrait stays 100%.
        assertEquals(150, RdpScale.AUTO.resolve(3.0f, RdpQuality.ADAPTIVE, 2640, 1200))
        assertEquals(100, RdpScale.AUTO.resolve(3.0f, RdpQuality.ADAPTIVE, 1200, 2640))
        assertEquals(150, RdpScale.AUTO.resolve(3.0f, RdpQuality.ADAPTIVE, 3840, 2160))
        assertEquals(100, RdpScale.AUTO.resolve(3.0f, RdpQuality.ADAPTIVE, 1280, 720))
        // Explicit user choices are never overridden by the automatic policy.
        assertEquals(200, RdpScale.SCALE_200.resolve(3.0f, RdpQuality.ADAPTIVE, 1280, 720))
        for ((w, h) in listOf(2640 to 1200, 2340 to 1080, 2253 to 1044, 1920 to 1080, 1200 to 2640)) {
            val scale = RdpScale.AUTO.resolve(3f, RdpQuality.ADAPTIVE, w, h)
            assertTrue(w * 100 / scale >= 1024 && h * 100 / scale >= 680)
        }
    }

    @Test fun deviceScaleFactorMapsToValidRdpValues() {
        assertEquals(100, RdpScale.deviceScaleFactor(100))
        assertEquals(140, RdpScale.deviceScaleFactor(125))
        assertEquals(140, RdpScale.deviceScaleFactor(150))
        assertEquals(180, RdpScale.deviceScaleFactor(175))
        assertEquals(180, RdpScale.deviceScaleFactor(200))
    }

    @Test fun trackpadAccelerationSlowsPrecisionAndBoostsFlicks() {
        val slow = RdpPointerMath.trackpadGain(1f, 0f, 16L, 3.0f)
        val medium = RdpPointerMath.trackpadGain(24f, 0f, 16L, 3.0f)
        val fast = RdpPointerMath.trackpadGain(120f, 0f, 16L, 3.0f)
        assertTrue("Expected slow gain < 1.0, got $slow", slow in 0.65f..0.95f)
        assertTrue("Expected medium gain > slow, got $medium vs $slow", medium > slow)
        assertTrue("Expected fast gain > 1.8 and <= 2.4, got $fast", fast > 1.8f && fast <= 2.4f)
    }

    @Test fun flingDecayIsMonotonicAndBounded() {
        val step16 = RdpPointerMath.flingDecay(16L)
        val step32 = RdpPointerMath.flingDecay(32L)
        assertTrue(step16 in 0.85f..0.98f)
        assertTrue(step32 < step16 && step32 > 0.7f)
    }

    @Test fun imeTargetZoomPreservesReadableScaleWhenHeightShrinks() {
        // 1920x1080 remote on 2340x1080 landscape -> fit=1.0; IME shrinks height to 420 -> fit=420/1080=0.3889.
        val zoom = RdpViewportMath.imeTargetZoom(
            previousPixelScale = 1.0f,
            currentFit = 420f / 1080f,
            currentZoom = 1.0f,
            originalSize = false,
        )
        assertEquals(1080f / 420f, zoom, 0.01f)
        assertEquals(1.0f, (420f / 1080f) * zoom, 0.01f)
        // Original 1:1 mode keeps its current zoom unchanged.
        assertEquals(1.0f, RdpViewportMath.imeTargetZoom(1.0f, 1.0f, 1.0f, originalSize = true), 0.001f)
    }

    @Test fun imeTargetZoomShrinksBackSmoothlyAsKeyboardCloses() {
        // As the keyboard animates down (height: 420 -> 700 -> 1000 -> 1080), anchoring against preImeZoom=1.0
        // keeps pixelScale constant at 1.0 instead of inflating with the previous 2.57x IME zoom.
        for (h in listOf(420, 700, 1000, 1080)) {
            val fit = h / 1080f
            val zoom = RdpViewportMath.imeTargetZoom(
                previousPixelScale = 1.0f,
                currentFit = fit,
                currentZoom = 1.0f,
                originalSize = false,
            )
            assertEquals("height=$h should keep pixelScale=1.0", 1.0f, fit * zoom, 0.01f)
        }
    }

    @Test fun focusPanKeepsTargetAtDesiredAnchorWithinBounds() {
        // Remote height 1080 at scale 1.0 inside 420px IME-shrunk view -> maxPan = (1080 - 420)/2 = 330.
        val panNearBottom = RdpViewportMath.focusPan(
            remoteCoord = 950f,
            remoteLength = 1080,
            viewLength = 420,
            pixelScale = 1.0f,
            anchorFraction = 0.62f,
        )
        assertEquals(-330f, panNearBottom, 0.01f)
        val panMiddle = RdpViewportMath.focusPan(
            remoteCoord = 540f,
            remoteLength = 1080,
            viewLength = 420,
            pixelScale = 1.0f,
            anchorFraction = 0.5f,
        )
        assertEquals(0f, panMiddle, 0.01f)
    }

    @Test fun directReconnectSkipsAuthAndRestrictedErrorsOnly() {
        assertFalse(RdpErrors.canDirectReconnect(2, "RDP 0x00020009"))
        assertFalse(RdpErrors.canDirectReconnect(2, "RDP 0x00020014"))
        assertFalse(RdpErrors.canDirectReconnect(2, "RDP 0x0002000a"))
        assertFalse(RdpErrors.canDirectReconnect(2, "RDP 0x00020016"))
        assertTrue(RdpErrors.canDirectReconnect(2, "RDP 0x0002000c"))
        assertTrue(RdpErrors.canDirectReconnect(9, ""))
        assertTrue(RdpErrors.canDirectReconnect(10, ""))
        assertTrue(RdpErrors.canDirectReconnect(5, ""))
        assertTrue(RdpErrors.canDirectReconnect(3, ""))
    }

    @Test fun adaptiveViewportSkipsTransientImeAndStatusBarAnimations() {
        assertTrue(RdpView.shouldSyncRemoteViewport(true, true, false, false, 0, 0))
        // Returning from portrait image/file picker before window focus or orientation settles.
        assertFalse(RdpView.shouldSyncRemoteViewport(false, true, false, false, 0, 0))
        assertFalse(RdpView.shouldSyncRemoteViewport(true, false, false, false, 0, 0))
        // Closing keyboard on Android 11+: isVisible is already false while imeBottom is animating down.
        assertFalse(RdpView.shouldSyncRemoteViewport(true, true, false, false, 306, 0))
        assertFalse(RdpView.shouldSyncRemoteViewport(true, true, true, false, 0, 0))
        assertFalse(RdpView.shouldSyncRemoteViewport(true, true, false, true, 0, 0))
        // Returning from image picker / background while status bar is still animating out.
        assertFalse(RdpView.shouldSyncRemoteViewport(true, true, false, false, 0, 123))
    }
}
