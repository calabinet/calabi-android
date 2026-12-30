package net.calabi.app.macremote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WinKeysTest {
    @Test fun usagesMatchTheHostTable() {
        assertEquals(0x04, WinKeys.usage(0))   // A
        assertEquals(0x1D, WinKeys.usage(6))   // Z
        assertEquals(0x1E, WinKeys.usage(18))  // 1
        assertEquals(0x27, WinKeys.usage(29))  // 0
        assertEquals(0x28, WinKeys.usage(MacKeyMap.KEY_RETURN))
        assertEquals(0x45, WinKeys.usage(MacKeyMap.KEY_F12))
        assertEquals(0x4C, WinKeys.usage(MacKeyMap.KEY_FORWARD_DELETE))
        assertEquals(0xE0, WinKeys.usage(MacKeyMap.KEY_CONTROL_LEFT))
        assertEquals(0xE3, WinKeys.usage(MacKeyMap.KEY_CMD_LEFT))
        assertNull(WinKeys.usage(MacKeyMap.KEY_FN))
    }

    @Test fun aShortcutAddsOnlyTheModifiersNotHeld() {
        val flags = MacKeyMap.FLAG_CONTROL or MacKeyMap.FLAG_SHIFT
        assertEquals(listOf(MacKeyMap.KEY_CONTROL_LEFT, MacKeyMap.KEY_SHIFT_LEFT), WinKeys.missingModifiers(flags, emptySet()))
        assertEquals(listOf(MacKeyMap.KEY_SHIFT_LEFT), WinKeys.missingModifiers(flags, setOf(MacKeyMap.KEY_CONTROL_RIGHT)))
    }

    @Test fun keyPayload() {
        assertArrayEquals(byteArrayOf(6, 0, 0x2A, 1, 0, 0, 0, 0), MacProtocol.keyHidPayload(0x2A, true))
    }
}
