package net.calabi.app.macremote

import android.view.KeyEvent

/** Android KeyEvent -> macOS ANSI virtual key codes and CGEventFlags (mirrors status/ui/src/lib/macRemote/keys.ts). */
internal object MacKeyMap {
    const val FLAG_CAPS: Long = 0x10000L
    const val FLAG_SHIFT: Long = 0x20000L
    const val FLAG_CONTROL: Long = 0x40000L
    const val FLAG_OPTION: Long = 0x80000L
    const val FLAG_COMMAND: Long = 0x100000L
    const val FLAG_FN: Long = 0x800000L

    const val KEY_RETURN = 36
    const val KEY_TAB = 48
    const val KEY_SPACE = 49
    const val KEY_BACKSPACE = 51
    const val KEY_ESCAPE = 53
    const val KEY_CMD_RIGHT = 54
    const val KEY_CMD_LEFT = 55
    const val KEY_SHIFT_LEFT = 56
    const val KEY_CAPS_LOCK = 57
    const val KEY_OPTION_LEFT = 58
    const val KEY_CONTROL_LEFT = 59
    const val KEY_SHIFT_RIGHT = 60
    const val KEY_OPTION_RIGHT = 61
    const val KEY_CONTROL_RIGHT = 62
    const val KEY_FN = 63
    const val KEY_F1 = 122
    const val KEY_F2 = 120
    const val KEY_F3 = 99
    const val KEY_F4 = 118
    const val KEY_F5 = 96
    const val KEY_F6 = 97
    const val KEY_F7 = 98
    const val KEY_F8 = 100
    const val KEY_F9 = 101
    const val KEY_F10 = 109
    const val KEY_F11 = 103
    const val KEY_F12 = 111
    const val KEY_FORWARD_DELETE = 117
    const val KEY_LEFT = 123
    const val KEY_RIGHT = 124
    const val KEY_DOWN = 125
    const val KEY_UP = 126

    fun keyCode(androidKeyCode: Int, ctrlAsCommand: Boolean = true): Int? {
        if (ctrlAsCommand) {
            when (androidKeyCode) {
                KeyEvent.KEYCODE_CTRL_LEFT -> return KEY_CMD_LEFT
                KeyEvent.KEYCODE_CTRL_RIGHT -> return KEY_CMD_RIGHT
                KeyEvent.KEYCODE_META_LEFT -> return KEY_CONTROL_LEFT
                KeyEvent.KEYCODE_META_RIGHT -> return KEY_CONTROL_RIGHT
            }
        }
        return when (androidKeyCode) {
            KeyEvent.KEYCODE_A -> 0
            KeyEvent.KEYCODE_S -> 1
            KeyEvent.KEYCODE_D -> 2
            KeyEvent.KEYCODE_F -> 3
            KeyEvent.KEYCODE_H -> 4
            KeyEvent.KEYCODE_G -> 5
            KeyEvent.KEYCODE_Z -> 6
            KeyEvent.KEYCODE_X -> 7
            KeyEvent.KEYCODE_C -> 8
            KeyEvent.KEYCODE_V -> 9
            KeyEvent.KEYCODE_B -> 11
            KeyEvent.KEYCODE_Q -> 12
            KeyEvent.KEYCODE_W -> 13
            KeyEvent.KEYCODE_E -> 14
            KeyEvent.KEYCODE_R -> 15
            KeyEvent.KEYCODE_Y -> 16
            KeyEvent.KEYCODE_T -> 17
            KeyEvent.KEYCODE_1 -> 18
            KeyEvent.KEYCODE_2 -> 19
            KeyEvent.KEYCODE_3 -> 20
            KeyEvent.KEYCODE_4 -> 21
            KeyEvent.KEYCODE_6 -> 22
            KeyEvent.KEYCODE_5 -> 23
            KeyEvent.KEYCODE_EQUALS -> 24
            KeyEvent.KEYCODE_9 -> 25
            KeyEvent.KEYCODE_7 -> 26
            KeyEvent.KEYCODE_MINUS -> 27
            KeyEvent.KEYCODE_8 -> 28
            KeyEvent.KEYCODE_0 -> 29
            KeyEvent.KEYCODE_RIGHT_BRACKET -> 30
            KeyEvent.KEYCODE_O -> 31
            KeyEvent.KEYCODE_U -> 32
            KeyEvent.KEYCODE_LEFT_BRACKET -> 33
            KeyEvent.KEYCODE_I -> 34
            KeyEvent.KEYCODE_P -> 35
            KeyEvent.KEYCODE_ENTER -> KEY_RETURN
            KeyEvent.KEYCODE_L -> 37
            KeyEvent.KEYCODE_J -> 38
            KeyEvent.KEYCODE_APOSTROPHE -> 39
            KeyEvent.KEYCODE_K -> 40
            KeyEvent.KEYCODE_SEMICOLON -> 41
            KeyEvent.KEYCODE_BACKSLASH -> 42
            KeyEvent.KEYCODE_COMMA -> 43
            KeyEvent.KEYCODE_SLASH -> 44
            KeyEvent.KEYCODE_N -> 45
            KeyEvent.KEYCODE_M -> 46
            KeyEvent.KEYCODE_PERIOD -> 47
            KeyEvent.KEYCODE_TAB -> KEY_TAB
            KeyEvent.KEYCODE_SPACE -> KEY_SPACE
            KeyEvent.KEYCODE_GRAVE -> 50
            KeyEvent.KEYCODE_DEL -> KEY_BACKSPACE
            KeyEvent.KEYCODE_ESCAPE -> KEY_ESCAPE
            KeyEvent.KEYCODE_META_RIGHT -> KEY_CMD_RIGHT
            KeyEvent.KEYCODE_META_LEFT -> KEY_CMD_LEFT
            KeyEvent.KEYCODE_SHIFT_LEFT -> KEY_SHIFT_LEFT
            KeyEvent.KEYCODE_CAPS_LOCK -> KEY_CAPS_LOCK
            KeyEvent.KEYCODE_ALT_LEFT -> KEY_OPTION_LEFT
            KeyEvent.KEYCODE_CTRL_LEFT -> KEY_CONTROL_LEFT
            KeyEvent.KEYCODE_SHIFT_RIGHT -> KEY_SHIFT_RIGHT
            KeyEvent.KEYCODE_ALT_RIGHT -> KEY_OPTION_RIGHT
            KeyEvent.KEYCODE_CTRL_RIGHT -> KEY_CONTROL_RIGHT
            KeyEvent.KEYCODE_NUMPAD_DOT -> 65
            KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 67
            KeyEvent.KEYCODE_NUMPAD_ADD -> 69
            KeyEvent.KEYCODE_NUMPAD_DIVIDE -> 75
            KeyEvent.KEYCODE_NUMPAD_ENTER -> 76
            KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> 78
            KeyEvent.KEYCODE_NUMPAD_EQUALS -> 81
            KeyEvent.KEYCODE_NUMPAD_0 -> 82
            KeyEvent.KEYCODE_NUMPAD_1 -> 83
            KeyEvent.KEYCODE_NUMPAD_2 -> 84
            KeyEvent.KEYCODE_NUMPAD_3 -> 85
            KeyEvent.KEYCODE_NUMPAD_4 -> 86
            KeyEvent.KEYCODE_NUMPAD_5 -> 87
            KeyEvent.KEYCODE_NUMPAD_6 -> 88
            KeyEvent.KEYCODE_NUMPAD_7 -> 89
            KeyEvent.KEYCODE_NUMPAD_8 -> 91
            KeyEvent.KEYCODE_NUMPAD_9 -> 92
            KeyEvent.KEYCODE_F5 -> 96
            KeyEvent.KEYCODE_F6 -> 97
            KeyEvent.KEYCODE_F7 -> 98
            KeyEvent.KEYCODE_F3 -> 99
            KeyEvent.KEYCODE_F8 -> 100
            KeyEvent.KEYCODE_F9 -> 101
            KeyEvent.KEYCODE_F11 -> 103
            KeyEvent.KEYCODE_F10 -> 109
            KeyEvent.KEYCODE_F12 -> 111
            KeyEvent.KEYCODE_MOVE_HOME -> 115
            KeyEvent.KEYCODE_PAGE_UP -> 116
            KeyEvent.KEYCODE_FORWARD_DEL -> KEY_FORWARD_DELETE
            KeyEvent.KEYCODE_F4 -> 118
            KeyEvent.KEYCODE_MOVE_END -> 119
            KeyEvent.KEYCODE_F2 -> 120
            KeyEvent.KEYCODE_PAGE_DOWN -> 121
            KeyEvent.KEYCODE_F1 -> 122
            KeyEvent.KEYCODE_DPAD_LEFT -> KEY_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> KEY_RIGHT
            KeyEvent.KEYCODE_DPAD_DOWN -> KEY_DOWN
            KeyEvent.KEYCODE_DPAD_UP -> KEY_UP
            else -> null
        }
    }

    fun flags(event: KeyEvent, ctrlAsCommand: Boolean = true): Long {
        var f = 0L
        if (event.isShiftPressed) f = f or FLAG_SHIFT
        if (event.isAltPressed) f = f or FLAG_OPTION
        if (ctrlAsCommand) {
            if (event.isCtrlPressed) f = f or FLAG_COMMAND
            if (event.isMetaPressed) f = f or FLAG_CONTROL
        } else {
            if (event.isCtrlPressed) f = f or FLAG_CONTROL
            if (event.isMetaPressed) f = f or FLAG_COMMAND
        }
        if (event.isCapsLockOn) f = f or FLAG_CAPS
        return f
    }

    val MODIFIER_KEY_CODES = listOf(
        FLAG_COMMAND to KEY_CMD_LEFT,
        FLAG_OPTION to KEY_OPTION_LEFT,
        FLAG_CONTROL to KEY_CONTROL_LEFT,
        FLAG_SHIFT to KEY_SHIFT_LEFT,
        FLAG_FN to KEY_FN,
    )

    fun modifierKeyCode(flag: Long): Int? = when (flag) {
        FLAG_COMMAND -> KEY_CMD_LEFT
        FLAG_OPTION -> KEY_OPTION_LEFT
        FLAG_CONTROL -> KEY_CONTROL_LEFT
        FLAG_SHIFT -> KEY_SHIFT_LEFT
        FLAG_FN -> KEY_FN
        else -> null
    }

    fun isModifier(androidKeyCode: Int): Boolean = when (androidKeyCode) {
        KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT,
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT,
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT,
        KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> true
        else -> false
    }
}
