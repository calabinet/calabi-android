package net.calabi.app.macremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MacLoginTest {
    @Test fun desktopIsUncoveredOnlyWithTheLoginDoneAndAPicture() {
        assertFalse(MacLogin.desktopReady(afterLogin = true, loginDone = true, hasPicture = false))
        assertFalse(MacLogin.desktopReady(afterLogin = true, loginDone = false, hasPicture = true))
        assertTrue(MacLogin.desktopReady(afterLogin = true, loginDone = true, hasPicture = true))
        // Not through the login window: nothing more to wait for.
        assertTrue(MacLogin.desktopReady(afterLogin = false, loginDone = false, hasPicture = false))
    }

    @Test fun aShutLidIsToldOnlyWhenItStaysShut() {
        var n = 0
        repeat(2) { n = MacLogin.lidReports(n, true) }
        assertTrue(n < MacLogin.LID_REPORTS)
        repeat(5) { n = MacLogin.lidReports(n, true) }
        assertEquals(MacLogin.LID_REPORTS, n)
        assertEquals(0, MacLogin.lidReports(n, false))
    }

    @Test fun onlyADarkLoginWindowIsNudgedAndNotForever() {
        assertTrue(MacLogin.nudge(MacLoginPhase.WAKING, lit = false, sent = 0))
        assertFalse(MacLogin.nudge(MacLoginPhase.WAKING, lit = true, sent = 0))
        assertFalse(MacLogin.nudge(MacLoginPhase.TYPING, lit = false, sent = 0))
        assertFalse(MacLogin.nudge(MacLoginPhase.MANUAL, lit = false, sent = 0))
        val sent = generateSequence(0) { it + 1 }.first { !MacLogin.nudge(MacLoginPhase.WAKING, false, it) }
        assertEquals(8, sent)
        for (i in 1 until sent) assertFalse(MacLogin.nudgeKey(i) == MacLogin.nudgeKey(i - 1))
    }
}
