package net.calabi.app.rdp

import android.content.Context
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.view.InputDevice
import kotlin.math.hypot

internal data class RdpImeFocus(
    val editing: Boolean = false,
    val flags: Int = 0,
    val tapAck: Int = 0,
    val seq: Int = 0,
    val caretXNorm: Int = 0,
    val caretYNorm: Int = 0,
    val leftNorm: Int = 0,
    val topNorm: Int = 0,
    val rightNorm: Int = 0,
    val bottomNorm: Int = 0,
) {
    companion object {
        const val FLAG_FOCUSED = 1 shl 0
        const val FLAG_PASSWORD = 1 shl 1
        const val FLAG_HAS_CARET = 1 shl 2
        const val FLAG_HAS_BOUNDS = 1 shl 3
        const val FLAG_POINTER_IN_INPUT = 1 shl 4
        const val FLAG_SECURE_DESKTOP = 1 shl 5
        private const val NORM_MAX = 65535f
    }

    val hasCaretPos: Boolean get() = (flags and FLAG_HAS_CARET) != 0
    val hasBounds: Boolean get() = (flags and FLAG_HAS_BOUNDS) != 0 && rightNorm > leftNorm && bottomNorm > topNorm
    val hasGeometry: Boolean get() = hasCaretPos || hasBounds
    val pointerInInput: Boolean get() = (flags and FLAG_POINTER_IN_INPUT) != 0
    val secureDesktop: Boolean get() = (flags and FLAG_SECURE_DESKTOP) != 0

    private fun scaleX(norm: Int, remoteW: Int): Float =
        (norm.coerceIn(0, 65535) / NORM_MAX) * maxOf(0, remoteW - 1)

    private fun scaleY(norm: Int, remoteH: Int): Float =
        (norm.coerceIn(0, 65535) / NORM_MAX) * maxOf(0, remoteH - 1)

    fun containsTap(remoteX: Float, remoteY: Float, remoteW: Int, remoteH: Int, margin: Float = 36f): Boolean {
        if (!editing || remoteW <= 0 || remoteH <= 0) return false
        if (hasBounds) {
            val l = scaleX(leftNorm, remoteW)
            val t = scaleY(topNorm, remoteH)
            val r = scaleX(rightNorm, remoteW)
            val b = scaleY(bottomNorm, remoteH)
            if (remoteX in (l - margin)..(r + margin) && remoteY in (t - margin)..(b + margin)) {
                return true
            }
        }
        if (hasCaretPos) {
            val cx = scaleX(caretXNorm, remoteW)
            val cy = scaleY(caretYNorm, remoteH)
            if (hypot(remoteX - cx, remoteY - cy) <= maxOf(margin * 2f, 80f)) {
                return true
            }
        }
        return false
    }

    /**
     * Resolve the remote pixel coordinate the viewport should keep visible when
     * the soft keyboard shrinks the display or focus jumps to another input window.
     */
    fun resolveTarget(
        remoteW: Int,
        remoteH: Int,
        cursorX: Float,
        cursorY: Float,
        preferCursor: Boolean = false,
    ): Pair<Float, Float> {
        if (!editing || remoteW <= 0 || remoteH <= 0) return cursorX to cursorY
        if (preferCursor) return cursorX to cursorY
        if (hasCaretPos) {
            return scaleX(caretXNorm, remoteW) to scaleY(caretYNorm, remoteH)
        }
        if (hasBounds) {
            if (containsTap(cursorX, cursorY, remoteW, remoteH, margin = 24f)) {
                return cursorX to cursorY
            }
            val l = scaleX(leftNorm, remoteW)
            val t = scaleY(topNorm, remoteH)
            val r = scaleX(rightNorm, remoteW)
            val b = scaleY(bottomNorm, remoteH)
            val boxW = r - l
            val boxH = b - t
            val tx = l + minOf(boxW * 0.5f, 240f)
            val ty = if (boxH > 160f) t + minOf(boxH * 0.3f, 80f) else (t + b) * 0.5f
            return tx to ty
        }
        return cursorX to cursorY
    }
}

/** Detects attached external alphabetic hardware keyboards (USB / Bluetooth / folio). */
internal object RdpHardwareKeyboard {
    fun isExternalAlphabetic(isVirtual: Boolean, isExternal: Boolean, keyboardType: Int): Boolean =
        !isVirtual && isExternal && keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC

    fun isConnected(context: Context): Boolean {
        val config = context.resources.configuration
        if (config.keyboard == Configuration.KEYBOARD_QWERTY &&
            config.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
        ) {
            return true
        }
        val manager = context.getSystemService(Context.INPUT_SERVICE) as? InputManager ?: return false
        return manager.inputDeviceIds.any { id ->
            val device = manager.getInputDevice(id)
            device != null && isExternalAlphabetic(device.isVirtual, device.isExternal, device.keyboardType)
        }
    }
}

/**
 * Pure state machine governing tap-triggered automatic soft-keyboard show/hide
 * driven by bidirectional `calime` tap verification:
 *
 * - On every primary tap (RDPEI native touch OR mouse/trackpad), allocates a fresh
 *   `tapId` (1..255) and sends `(tapId, normX, normY)` to the Windows host.
 * - Windows hit-tests that exact tap point against the focused editable UIA control
 *   and replies with `editing=true, pointerInInput=true, tapAck=tapId`.
 * - Works identically for RDPEI touch (where Windows GetCursorPos never moves),
 *   Electron/Chromium apps (including Google Antigravity), and already-focused inputs
 *   after manual keyboard dismissal.
 * - Rejects taskbar, browser tab, titlebar, and passive window-switch focus changes.
 */
internal class RdpAutoImeController(
    enabled: Boolean = true,
    hardwareKeyboard: Boolean = false,
) {
    enum class Action { NONE, SHOW, HIDE_DELAYED, HIDE_NOW, CANCEL_HIDE }

    companion object {
        const val HIDE_DEBOUNCE_MS = 300L
        const val TAP_ARM_MS = 800L
    }

    var enabled: Boolean = enabled
        private set
    var hardwareKeyboard: Boolean = hardwareKeyboard
        private set
    var keyboardVisible: Boolean = false
        private set
    var autoOpened: Boolean = false
        private set

    private var lastEditing: Boolean = false
    private var nextTapId: Int = 0
    private var armedTapId: Int = 0
    private var tapAtMs: Long = 0L

    fun onRemoteFocus(
        focus: RdpImeFocus,
        nowMs: Long = 0L,
    ): Action {
        lastEditing = focus.editing
        if (focus.secureDesktop) {
            armedTapId = 0
        }
        if (focus.editing) {
            if (!enabled || hardwareKeyboard || keyboardVisible) {
                armedTapId = 0
                return Action.CANCEL_HIDE
            }
            if (armedTapId != 0) {
                val fresh = nowMs == 0L || (nowMs - tapAtMs) in 0L..TAP_ARM_MS
                if (!fresh) {
                    armedTapId = 0
                    return Action.CANCEL_HIDE
                }
                // Caption geometry heartbeats also carry the previous focus. An
                // unacknowledged snapshot cannot authorize this new tap.
                val ackMatches = focus.tapAck == armedTapId
                if (focus.pointerInInput && ackMatches) {
                    armedTapId = 0
                    autoOpened = true
                    return Action.SHOW
                }
            }
            return Action.CANCEL_HIDE
        }
        if (autoOpened && keyboardVisible) {
            return Action.HIDE_DELAYED
        }
        autoOpened = false
        return Action.NONE
    }

    /**
     * Arms a fresh tap verification ID (1..255) to send to the Windows host.
     * Returns 0 when auto-keyboard should not trigger (disabled, hardware keyboard, or already visible).
     */
    fun onUserTap(nowMs: Long = 0L): Int {
        if (!enabled || hardwareKeyboard || keyboardVisible) {
            armedTapId = 0
            return 0
        }
        nextTapId = (nextTapId % 255) + 1
        armedTapId = nextTapId
        tapAtMs = nowMs
        return armedTapId
    }

    fun onKeyboardVisibilityChanged(visible: Boolean) {
        if (keyboardVisible && !visible) {
            autoOpened = false
            armedTapId = 0
        }
        keyboardVisible = visible
    }

    fun onManualToggle(opening: Boolean) {
        autoOpened = false
        armedTapId = 0
    }

    fun onHardwareKeyboardChanged(connected: Boolean): Action {
        hardwareKeyboard = connected
        if (connected) {
            armedTapId = 0
            if (autoOpened && keyboardVisible) {
                autoOpened = false
                return Action.HIDE_NOW
            }
        }
        return Action.NONE
    }

    fun onEnabledChanged(nextEnabled: Boolean): Action {
        enabled = nextEnabled
        if (!nextEnabled) {
            armedTapId = 0
            if (autoOpened && keyboardVisible) {
                autoOpened = false
                return Action.HIDE_NOW
            }
        }
        return Action.NONE
    }

    fun onDelayedHideFired(): Action {
        if (!lastEditing && autoOpened && keyboardVisible) {
            autoOpened = false
            return Action.HIDE_NOW
        }
        return Action.NONE
    }

    fun reset() {
        autoOpened = false
        lastEditing = false
        armedTapId = 0
        tapAtMs = 0L
    }
}

internal object RdpTouchPolicy {
    fun useNativeTouch(touchReady: Boolean, imeFocus: RdpImeFocus): Boolean =
        touchReady && !imeFocus.secureDesktop

    fun isSecureDesktop(touchSuspended: Boolean, imeFocus: RdpImeFocus): Boolean =
        touchSuspended || imeFocus.secureDesktop
}
