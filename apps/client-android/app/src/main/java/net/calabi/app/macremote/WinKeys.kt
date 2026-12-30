package net.calabi.app.macremote

/**
 * The session's screens describe keys with the macOS virtual key codes of [MacKeyMap]. A Windows
 * computer takes USB HID usages instead, so they
 * are translated just before sending. Its host injects the one key it is given: modifiers are keys
 * of their own, sent down before and up after.
 */
internal object WinKeys {
    private val USAGES: Map<Int, Int> = buildMap {
        // Letters.
        val letters = intArrayOf(0, 11, 8, 2, 14, 3, 5, 4, 34, 38, 40, 37, 46, 45, 31, 35, 12, 15, 1, 17, 32, 9, 13, 7, 16, 6)
        letters.forEachIndexed { i, code -> put(code, 0x04 + i) }
        // 1..9, 0.
        val digits = intArrayOf(18, 19, 20, 21, 23, 22, 26, 28, 25, 29)
        digits.forEachIndexed { i, code -> put(code, 0x1E + i) }
        put(MacKeyMap.KEY_RETURN, 0x28); put(MacKeyMap.KEY_ESCAPE, 0x29); put(MacKeyMap.KEY_BACKSPACE, 0x2A)
        put(MacKeyMap.KEY_TAB, 0x2B); put(MacKeyMap.KEY_SPACE, 0x2C)
        put(27, 0x2D); put(24, 0x2E); put(33, 0x2F); put(30, 0x30); put(42, 0x31)
        put(41, 0x33); put(39, 0x34); put(50, 0x35); put(43, 0x36); put(47, 0x37); put(44, 0x38)
        put(MacKeyMap.KEY_CAPS_LOCK, 0x39)
        val function = intArrayOf(122, 120, 99, 118, 96, 97, 98, 100, 101, 109, 103, 111)
        function.forEachIndexed { i, code -> put(code, 0x3A + i) }
        put(115, 0x4A); put(116, 0x4B); put(MacKeyMap.KEY_FORWARD_DELETE, 0x4C); put(119, 0x4D); put(121, 0x4E)
        put(MacKeyMap.KEY_RIGHT, 0x4F); put(MacKeyMap.KEY_LEFT, 0x50); put(MacKeyMap.KEY_DOWN, 0x51); put(MacKeyMap.KEY_UP, 0x52)
        // Keypad.
        put(75, 0x54); put(67, 0x55); put(78, 0x56); put(69, 0x57); put(76, 0x58)
        val pad = intArrayOf(83, 84, 85, 86, 87, 88, 89, 91, 92, 82)
        pad.forEachIndexed { i, code -> put(code, 0x59 + i) }
        put(65, 0x63); put(81, 0x67)
        // Modifiers. Command is the Windows key, Option is Alt.
        put(MacKeyMap.KEY_CONTROL_LEFT, 0xE0); put(MacKeyMap.KEY_SHIFT_LEFT, 0xE1)
        put(MacKeyMap.KEY_OPTION_LEFT, 0xE2); put(MacKeyMap.KEY_CMD_LEFT, 0xE3)
        put(MacKeyMap.KEY_CONTROL_RIGHT, 0xE4); put(MacKeyMap.KEY_SHIFT_RIGHT, 0xE5)
        put(MacKeyMap.KEY_OPTION_RIGHT, 0xE6); put(MacKeyMap.KEY_CMD_RIGHT, 0xE7)
    }

    /** The HID usage for a key code of [MacKeyMap]; null when Windows has no such key (Fn). */
    fun usage(keyCode: Int): Int? = USAGES[keyCode]

    /** Modifier flags and the left and right keys that hold each. */
    private val HELD_BY = listOf(
        MacKeyMap.FLAG_CONTROL to listOf(MacKeyMap.KEY_CONTROL_LEFT, MacKeyMap.KEY_CONTROL_RIGHT),
        MacKeyMap.FLAG_OPTION to listOf(MacKeyMap.KEY_OPTION_LEFT, MacKeyMap.KEY_OPTION_RIGHT),
        MacKeyMap.FLAG_SHIFT to listOf(MacKeyMap.KEY_SHIFT_LEFT, MacKeyMap.KEY_SHIFT_RIGHT),
        MacKeyMap.FLAG_COMMAND to listOf(MacKeyMap.KEY_CMD_LEFT, MacKeyMap.KEY_CMD_RIGHT),
    )

    /** The modifier keys a press with [flags] has to hold itself, given the keys already [down]. */
    fun missingModifiers(flags: Long, down: Set<Int>): List<Int> =
        HELD_BY.filter { (flag, keys) -> flags and flag != 0L && keys.none { it in down } }.map { it.second.first() }
}
