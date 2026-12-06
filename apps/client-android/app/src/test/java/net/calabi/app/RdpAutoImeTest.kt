package net.calabi.app

import android.view.InputDevice
import net.calabi.app.rdp.RdpAutoImeController
import net.calabi.app.rdp.RdpAutoImeController.Action
import net.calabi.app.rdp.RdpHardwareKeyboard
import net.calabi.app.rdp.RdpImeFocus
import net.calabi.app.rdp.RdpTouchPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RdpAutoImeTest {
    private fun focusEvent(
        seq: Int,
        pointerInInput: Boolean,
        tapAck: Int = 0,
        caretX: Float = 500f,
        caretY: Float = 170f,
    ) = RdpImeFocus(
        editing = true,
        flags = RdpImeFocus.FLAG_FOCUSED or RdpImeFocus.FLAG_HAS_CARET or RdpImeFocus.FLAG_HAS_BOUNDS or
            (if (pointerInInput) RdpImeFocus.FLAG_POINTER_IN_INPUT else 0),
        tapAck = tapAck,
        seq = seq,
        caretXNorm = (caretX / 1919f * 65535f).toInt(),
        caretYNorm = (caretY / 1079f * 65535f).toInt(),
        leftNorm = (400f / 1919f * 65535f).toInt(),
        topNorm = (120f / 1079f * 65535f).toInt(),
        rightNorm = (1500f / 1919f * 65535f).toInt(),
        bottomNorm = (220f / 1079f * 65535f).toInt(),
    )

    @Test
    fun externalAlphabeticKeyboardFilterRejectsVirtualAndNonAlphabetic() {
        assertTrue(RdpHardwareKeyboard.isExternalAlphabetic(isVirtual = false, isExternal = true, keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC))
        assertFalse(RdpHardwareKeyboard.isExternalAlphabetic(isVirtual = true, isExternal = true, keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC))
        assertFalse(RdpHardwareKeyboard.isExternalAlphabetic(isVirtual = false, isExternal = false, keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC))
        assertFalse(RdpHardwareKeyboard.isExternalAlphabetic(isVirtual = false, isExternal = true, keyboardType = InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC))
        assertFalse(RdpHardwareKeyboard.isExternalAlphabetic(isVirtual = false, isExternal = true, keyboardType = InputDevice.KEYBOARD_TYPE_NONE))
    }

    @Test
    fun passiveFocusOrBrowserSwitchWithPointerOutsideNeverPopsUp() {
        val c = RdpAutoImeController(enabled = true, hardwareKeyboard = false)
        assertEquals(Action.CANCEL_HIDE, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = true), nowMs = 1000L))
        assertFalse(c.autoOpened)

        // User taps taskbar / browser tab -> Windows replies pointerInInput=false -> never opens.
        val tapId = c.onUserTap(nowMs = 2000L)
        assertTrue(tapId > 0)
        assertEquals(Action.CANCEL_HIDE, c.onRemoteFocus(focusEvent(seq = 2, pointerInInput = false, tapAck = 0), nowMs = 2080L))
        assertFalse(c.autoOpened)
    }

    @Test
    fun tappingInputOpensImmediatelyOnMatchingTapAckAndLeavingDebouncesHide() {
        val c = RdpAutoImeController(enabled = true, hardwareKeyboard = false)
        val tapId = c.onUserTap(nowMs = 1000L)
        assertEquals(1, tapId)
        assertEquals(Action.SHOW, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = true, tapAck = tapId), nowMs = 1080L))
        assertTrue(c.autoOpened)
        c.onKeyboardVisibilityChanged(true)

        // Leaving input debounces hide.
        assertEquals(Action.HIDE_DELAYED, c.onRemoteFocus(RdpImeFocus(editing = false, seq = 2), nowMs = 3000L))
        assertEquals(Action.HIDE_NOW, c.onDelayedHideFired())
        c.onKeyboardVisibilityChanged(false)
        assertFalse(c.autoOpened)
    }

    @Test
    fun switchingBetweenInputsWhileOpenCancelsPendingHideWithoutFlicker() {
        val c = RdpAutoImeController(enabled = true, hardwareKeyboard = false)
        val tapId = c.onUserTap(nowMs = 1000L)
        assertEquals(Action.SHOW, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = true, tapAck = tapId), nowMs = 1060L))
        c.onKeyboardVisibilityChanged(true)

        assertEquals(Action.HIDE_DELAYED, c.onRemoteFocus(RdpImeFocus(editing = false, seq = 2), nowMs = 2000L))
        assertEquals(Action.CANCEL_HIDE, c.onRemoteFocus(focusEvent(seq = 3, pointerInInput = true), nowMs = 2100L))
        assertEquals(Action.NONE, c.onDelayedHideFired())
        assertTrue(c.autoOpened)
    }

    @Test
    fun manualDismissReopensOnSameInputTapAckAndIgnoresStaleAck() {
        val c = RdpAutoImeController(enabled = true, hardwareKeyboard = false)
        val tap1 = c.onUserTap(nowMs = 1000L)
        assertEquals(Action.SHOW, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = true, tapAck = tap1), nowMs = 1060L))
        c.onKeyboardVisibilityChanged(true)

        // User hides keyboard manually while still focused on input seq=1.
        c.onKeyboardVisibilityChanged(false)
        // Passive focus updates never pop it back up.
        assertEquals(Action.CANCEL_HIDE, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = true, caretX = 650f), nowMs = 2000L))

        // Tapping outside (taskbar/close) gets pointerInInput=false -> never opens.
        val tap2 = c.onUserTap(nowMs = 2500L)
        assertEquals(Action.CANCEL_HIDE, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = false), nowMs = 2560L))

        // Tapping inside the already-focused input -> Windows echoes tapAck=tap3 with pointerInInput=true -> opens immediately!
        val tap3 = c.onUserTap(nowMs = 3000L)
        assertEquals(3, tap3)
        // Stale ack from tap2 is ignored.
        assertEquals(Action.CANCEL_HIDE, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = true, tapAck = tap2), nowMs = 3020L))
        assertEquals(Action.SHOW, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = true, tapAck = tap3), nowMs = 3060L))
        assertTrue(c.autoOpened)
    }

    @Test
    fun expiredTapArmDoesNotPopupLater() {
        val c = RdpAutoImeController(enabled = true, hardwareKeyboard = false)
        val tapId = c.onUserTap(nowMs = 1000L)
        assertEquals(Action.CANCEL_HIDE, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = true, tapAck = tapId), nowMs = 2500L))
        assertFalse(c.autoOpened)
    }

    @Test
    fun oldFocusHeartbeatCannotOpenKeyboardForFileTap() {
        val c = RdpAutoImeController()
        val tap = c.onUserTap(nowMs = 1000L)
        assertEquals(Action.CANCEL_HIDE, c.onRemoteFocus(focusEvent(seq = 7, pointerInInput = true, tapAck = 0), nowMs = 1020L))
        assertFalse(c.autoOpened)
        assertEquals(Action.NONE, c.onRemoteFocus(RdpImeFocus(editing = false, seq = 8), nowMs = 1080L))
        assertFalse(c.autoOpened)
        val inputTap = c.onUserTap(nowMs = 2000L)
        assertTrue(inputTap != tap)
        assertEquals(Action.SHOW, c.onRemoteFocus(focusEvent(seq = 9, pointerInInput = true, tapAck = inputTap), nowMs = 2080L))
    }

    @Test
    fun focusTargetUsesTapDirectlyWhenTapTriggeredAndCaretOtherwise() {
        val focus = focusEvent(seq = 2, pointerInInput = true)
        val (tx, ty) = focus.resolveTarget(1920, 1080, cursorX = 1234f, cursorY = 890f, preferCursor = true)
        assertEquals(1234f, tx, 0.1f)
        assertEquals(890f, ty, 0.1f)

        val (cx, cy) = focus.resolveTarget(1920, 1080, cursorX = 100f, cursorY = 1060f, preferCursor = false)
        assertEquals(500f, cx, 2f)
        assertEquals(170f, cy, 2f)
    }

    @Test
    fun manuallyOpenedKeyboardIsNotAutoHiddenOnLeave() {
        val c = RdpAutoImeController(enabled = true, hardwareKeyboard = false)
        c.onManualToggle(opening = true)
        c.onKeyboardVisibilityChanged(true)

        assertEquals(Action.CANCEL_HIDE, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = true), nowMs = 1000L))
        assertEquals(Action.NONE, c.onRemoteFocus(RdpImeFocus(editing = false, seq = 2), nowMs = 2000L))
    }

    @Test
    fun hardwareKeyboardSuppressesAutoPopupAndHidesAutoOpenedKeyboard() {
        val c = RdpAutoImeController(enabled = true, hardwareKeyboard = true)
        assertEquals(0, c.onUserTap(nowMs = 1000L))
        assertEquals(Action.CANCEL_HIDE, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = true, tapAck = 1), nowMs = 1100L))

        // Detaching hardware keyboard restores tap-to-open.
        assertEquals(Action.NONE, c.onHardwareKeyboardChanged(false))
        val tapId = c.onUserTap(nowMs = 2000L)
        assertEquals(Action.SHOW, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = true, tapAck = tapId), nowMs = 2060L))
        c.onKeyboardVisibilityChanged(true)

        // Attaching hardware keyboard immediately hides auto-opened soft keyboard.
        assertEquals(Action.HIDE_NOW, c.onHardwareKeyboardChanged(true))
    }

    @Test
    fun disablingToggleSuppressesAndHidesAutoOpenedKeyboard() {
        val c = RdpAutoImeController(enabled = true, hardwareKeyboard = false)
        val tapId = c.onUserTap(nowMs = 1000L)
        assertEquals(Action.SHOW, c.onRemoteFocus(focusEvent(seq = 1, pointerInInput = true, tapAck = tapId), nowMs = 1060L))
        c.onKeyboardVisibilityChanged(true)

        assertEquals(Action.HIDE_NOW, c.onEnabledChanged(false))
        c.onKeyboardVisibilityChanged(false)
        assertEquals(0, c.onUserTap(nowMs = 2000L))
        assertEquals(Action.CANCEL_HIDE, c.onRemoteFocus(focusEvent(seq = 2, pointerInInput = true, tapAck = 1), nowMs = 2100L))
    }

    @Test
    fun secureDesktopFlagDisablesNativeTouchAndClearsArmedTap() {
        val normal = RdpImeFocus(editing = false, flags = 0)
        val secure = RdpImeFocus(editing = false, flags = RdpImeFocus.FLAG_SECURE_DESKTOP, seq = 3)
        assertFalse(normal.secureDesktop)
        assertTrue(secure.secureDesktop)

        assertTrue(RdpTouchPolicy.useNativeTouch(touchReady = true, imeFocus = normal))
        assertFalse(RdpTouchPolicy.useNativeTouch(touchReady = true, imeFocus = secure))
        assertFalse(RdpTouchPolicy.useNativeTouch(touchReady = false, imeFocus = normal))
        assertFalse(RdpTouchPolicy.isSecureDesktop(touchSuspended = false, imeFocus = normal))
        assertTrue(RdpTouchPolicy.isSecureDesktop(touchSuspended = true, imeFocus = normal))
        assertTrue(RdpTouchPolicy.isSecureDesktop(touchSuspended = false, imeFocus = secure))

        // Entering secure desktop clears any pending armed tap so dismissing UAC never pops up IME on the underlying input.
        val c = RdpAutoImeController(enabled = true, hardwareKeyboard = false)
        val tapId = c.onUserTap(nowMs = 1000L)
        assertTrue(tapId > 0)
        assertEquals(Action.NONE, c.onRemoteFocus(secure, nowMs = 1040L))
        assertEquals(Action.CANCEL_HIDE, c.onRemoteFocus(focusEvent(seq = 4, pointerInInput = true, tapAck = tapId), nowMs = 1120L))
        assertFalse(c.autoOpened)
    }
}
