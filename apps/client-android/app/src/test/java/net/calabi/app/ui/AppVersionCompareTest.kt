package net.calabi.app.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppVersionCompareTest {
    @Test
    fun comparesSemanticVersionsCorrectly() {
        assertTrue(isNewerVersion("3.2.0", "3.2.1"))
        assertTrue(isNewerVersion("3.2.0", "3.3.0"))
        assertTrue(isNewerVersion("3.2.0", "4.0.0"))
        assertTrue(isNewerVersion("3.2.0", "v3.10.0"))
        assertTrue(isNewerVersion("3.2.0-rc.1", "3.2.0"))

        assertFalse(isNewerVersion("3.2.0", "3.2.0"))
        assertFalse(isNewerVersion("3.3.0", "3.2.0"))
        assertFalse(isNewerVersion("3.2.0", "3.2.0-rc.1"))
        assertFalse(isNewerVersion("3.2.0", ""))
        assertFalse(isNewerVersion("dev", "3.2.0"))
        assertFalse(isNewerVersion("3.2.0", "dev"))
    }
}
