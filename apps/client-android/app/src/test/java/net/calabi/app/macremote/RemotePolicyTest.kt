package net.calabi.app.macremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePolicyTest {
    @Test fun aPhysicalScreenIsLeftAloneUntilSomethingIsChosenThenPutBack() {
        assertNull(RemotePolicy.physicalRequest(null, 1, ScreenChoice()))
        val first = RemotePolicy.physicalRequest(null, 1, ScreenChoice(1280 to 720))
        assertEquals(PhysicalRequest(1, 1280, 720, 0), first)
        assertNull(RemotePolicy.physicalRequest(first, 1, ScreenChoice(1280 to 720)))
        assertEquals(PhysicalRequest(1, 0, 0, 0), RemotePolicy.physicalRequest(first, 1, ScreenChoice()))
        assertNull(RemotePolicy.physicalRequest(first, 2, ScreenChoice()))
    }

    @Test fun onlyADropIsBroughtBack() {
        for (reason in listOf("controller disconnected", "controller silent for too long", "daemon stopping")) {
            assertTrue(RemotePolicy.interrupted(reason, windows = true) && RemotePolicy.interrupted(reason, windows = false))
        }
        for (reason in listOf("remote control disabled", "privacy protection lost", "controller disconnected (privacy lock UNCONFIRMED)")) {
            assertFalse(RemotePolicy.interrupted(reason, windows = true))
        }
        assertTrue(RemotePolicy.retriable("timeout", again = false))
        assertFalse(RemotePolicy.retriable("refused", again = false))
        assertTrue(RemotePolicy.retriable("refused", again = true))
        assertFalse(RemotePolicy.retriable("login_failed", again = true))
    }

    private val sent = VirtualRequest(2400, 1080, 150, 60)

    @Test fun aFewPixelsDoNotChangeTheWindowsDisplay() {
        assertTrue(RemotePolicy.sameDisplay(sent, sent.copy(w = 2440), adaptive = true, windows = true))
        assertFalse(RemotePolicy.sameDisplay(sent, sent.copy(w = 2440), adaptive = true, windows = false))
        assertFalse(RemotePolicy.sameDisplay(sent, sent.copy(w = 2448), adaptive = true, windows = true))
        assertFalse(RemotePolicy.sameDisplay(sent, sent.copy(w = 1080, h = 2400), adaptive = true, windows = true))
    }

    @Test fun aChosenSizeScaleOrRateIsAlwaysAChange() {
        assertFalse(RemotePolicy.sameDisplay(null, sent, adaptive = true, windows = true))
        assertTrue(RemotePolicy.sameDisplay(sent, sent.copy(), adaptive = false, windows = true))
        assertFalse(RemotePolicy.sameDisplay(sent, sent.copy(w = 2402), adaptive = false, windows = true))
        assertFalse(RemotePolicy.sameDisplay(sent, sent.copy(scale = 125), adaptive = true, windows = true))
        assertFalse(RemotePolicy.sameDisplay(sent, sent.copy(hz = 120), adaptive = true, windows = true))
    }

    @Test fun peopleDoNotSeeCodes() {
        for (code in listOf("", " ", "background_timeout", "terminated_by_signal_15")) assertNull(RemotePolicy.readableReason(code))
        assertEquals("The Mac was locked", RemotePolicy.readableReason("The Mac was locked"))
        assertEquals("电脑已锁定，请重新连接", RemotePolicy.readableReason("电脑已锁定，请重新连接"))
    }
}
