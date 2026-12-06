package net.calabi.app

import net.calabi.app.ui.formatTransferTime
import net.calabi.app.ui.isFileReconnectState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class FileAvailabilityTest {
    @Test fun freshOfflineInstallIsAnEmptyState() {
        assertTrue(isFileReconnectState(false, "connect to the mesh first", false))
        assertFalse(isFileReconnectState(true, "connect to the mesh first", false))
        assertFalse(isFileReconnectState(false, "connect to the mesh first", true))
    }

    @Test fun existingOfflineHistoryRemainsAvailableWithoutAWarning() {
        assertTrue(isFileReconnectState(false,
            "Reconnect to send or receive files. Local records and completed files remain available.", true))
    }

    @Test fun genuineFailuresAreNeverHiddenByAnEmptyList() {
        for (error in listOf("permission denied", "invalid private file history", "no space left on device",
                "file transfer is disabled in this build", "connection refused", "")) {
            assertFalse(error, isFileReconnectState(false, error, false))
        }
    }

    @Test fun transferTimestampFormatsSameAndDifferentYearsInViewerZone() {
        val zone = TimeZone.getTimeZone("Asia/Shanghai")
        val ts = Calendar.getInstance(zone).apply { set(2026, Calendar.DECEMBER, 1, 14, 9, 0) }.timeInMillis
        val sameYear = Calendar.getInstance(zone).apply { set(2026, Calendar.DECEMBER, 2, 10, 0, 0) }.timeInMillis
        val nextYear = Calendar.getInstance(zone).apply { set(2027, Calendar.JANUARY, 2, 10, 0, 0) }.timeInMillis
        assertEquals("", formatTransferTime(0L, sameYear, zone))
        assertEquals("12-01 14:09", formatTransferTime(ts, sameYear, zone))
        assertEquals("2026-12-01 14:09", formatTransferTime(ts, nextYear, zone))
    }
}
