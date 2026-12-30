package net.calabi.app.macremote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayNoticeTest {
    @Test fun absentAndPendingFieldsStaySilent() {
        val old = DisplayNotice(0, 0, 0, 0)
        assertFalse(old.warnHz || old.warnScale)
        val ok = DisplayNotice(120, 119, 150, 150)
        assertFalse(ok.warnHz || ok.warnScale)
    }

    @Test fun aScreenThatReportsNothingIsSilent() {
        val own = DisplayNotice(0, 0, 0, 0, own = true)
        assertFalse(own.warnHz || own.warnScale)
    }

    @Test fun unknownAndMismatchedValuesAreVisible() {
        for (notice in listOf(DisplayNotice(120, 0, 150, 0), DisplayNotice(120, 60, 125, 150))) {
            assertTrue(notice.warnHz && notice.warnScale)
        }
    }
}
