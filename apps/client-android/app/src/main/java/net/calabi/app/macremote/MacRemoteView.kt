package net.calabi.app.macremote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import net.calabi.app.rdp.RdpPointerMath
import net.calabi.app.rdp.RdpView
import net.calabi.app.rdp.RdpViewport
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Hosts a zero-copy TextureView for MediaCodec output plus a transparent input/cursor overlay
 * sharing one RdpViewport transform, matching Windows RDP touch, trackpad, IME and adaptive sizing.
 */
@SuppressLint("ViewConstructor")
internal class MacRemoteView(
    context: Context,
    private val session: MacSession,
) : FrameLayout(context) {
    val viewport = RdpViewport()
    var interactive = true
    var viewportSyncAllowed = false
    var onZoomChanged: ((Float) -> Unit)? = null
    var onModifiersChanged: ((Long) -> Unit)? = null
    var onPrimaryTap: (() -> Unit)? = null

    var trackpadMode = false
        set(value) {
            if (field != value) {
                overlay.cancelTouch()
                field = value
                if (value) prepareCursor()
                overlay.invalidate()
            }
        }

    var modifiers: Long = 0L
        set(value) {
            if (field != value) {
                field = value
                onModifiersChanged?.invoke(value)
            }
        }

    private var imeVisible = false
    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorReady = false
    private var loginBitmap: android.graphics.Bitmap? = null
    private val loginPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val textureView = TextureView(context)
    private var surface: Surface? = null
    private val transformMatrix = Matrix()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val density = resources.displayMetrics.density

    private val overlay = OverlayView(context)
    val inputView: View get() = overlay

    init {
        setBackgroundColor(Color.BLACK)
        addView(textureView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(overlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                surface?.release()
                val next = Surface(st)
                surface = next
                session.setSurface(next)
                applyViewportTransform()
                post { refreshRemoteViewport() }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                applyViewportTransform()
                post { refreshRemoteViewport() }
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                session.setSurface(null)
                surface?.release()
                surface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
    }

    private fun prepareCursor(): Boolean {
        if (viewport.remoteWidth <= 0 || viewport.remoteHeight <= 0) return false
        if (!cursorReady) {
            cursorX = viewport.remoteWidth / 2f
            cursorY = viewport.remoteHeight / 2f
            cursorReady = true
        } else {
            cursorX = cursorX.coerceIn(0f, (viewport.remoteWidth - 1).coerceAtLeast(0).toFloat())
            cursorY = cursorY.coerceIn(0f, (viewport.remoteHeight - 1).coerceAtLeast(0).toFloat())
        }
        return true
    }

    fun setVideoSize(videoW: Int, videoH: Int) {
        if (videoW <= 0 || videoH <= 0) return
        if (viewport.remoteWidth != videoW || viewport.remoteHeight != videoH) {
            viewport.configure(width, height, videoW, videoH)
            // A new picture size starts from fit-to-view; with the keyboard open that is unreadably small.
            if (prepareCursor() && imeVisible) viewport.beginImeFocus(cursorX, cursorY)
            applyViewportTransform()
            onZoomChanged?.invoke(viewport.zoom)
        }
    }

    fun setLoginBitmap(bitmap: android.graphics.Bitmap?) {
        loginBitmap = bitmap
        textureView.visibility = if (bitmap != null) View.INVISIBLE else View.VISIBLE
        overlay.postInvalidateOnAnimation()
    }

    fun setImeVisible(visible: Boolean) {
        if (imeVisible == visible) return
        imeVisible = visible
        if (visible) {
            session.holdViewport()
            if (prepareCursor()) {
                viewport.beginImeFocus(cursorX, cursorY)
                applyViewportTransform()
                onZoomChanged?.invoke(viewport.zoom)
            }
        } else if (viewport.imeFocused) {
            viewport.endImeFocus()
            applyViewportTransform()
            onZoomChanged?.invoke(viewport.zoom)
        }
        if (!visible) post { refreshRemoteViewport() }
    }

    fun showSoftKeyboard() {
        overlay.requestFocus()
        overlay.post {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(overlay, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun hideSoftKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(overlay.windowToken, 0)
    }

    fun restartInput() {
        if (!overlay.hasFocus()) overlay.requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.restartInput(overlay)
    }

    fun clearInputFocus() {
        overlay.cancelTouch()
        modifiers = 0L
        overlay.clearFocus()
    }

    fun fitScreen() {
        overlay.cancelTouch()
        viewport.reset()
        applyViewportTransform()
        onZoomChanged?.invoke(viewport.zoom)
    }

    /** Captures a clean desktop thumbnail directly from TextureView (excluding floating chrome and virtual cursor). */
    fun captureThumbnail(maxEdge: Int = 640): android.graphics.Bitmap? {
        if (!textureView.isAvailable) return null
        val rw = viewport.remoteWidth
        val rh = viewport.remoteHeight
        if (rw <= 0 || rh <= 0) return null
        val scale = minOf(1f, maxEdge.toFloat() / maxOf(rw, rh).toFloat())
        val tw = (rw * scale).roundToInt().coerceIn(1, maxEdge)
        val th = (rh * scale).roundToInt().coerceIn(1, maxEdge)
        return runCatching { textureView.getBitmap(tw, th) }.getOrNull()
    }

    fun toggleModifier(flag: Long) {
        if (!interactive) return
        val turningOn = (modifiers and flag) == 0L
        val next = if (turningOn) (modifiers or flag) else (modifiers and flag.inv())
        modifiers = next
        MacKeyMap.modifierKeyCode(flag)?.let { code ->
            session.sendKey(code, down = turningOn, flags = next)
        }
    }

    fun releaseModifiers() {
        val prev = modifiers
        if (prev == 0L) return
        modifiers = 0L
        var remaining = prev
        for ((flag, code) in MacKeyMap.MODIFIER_KEY_CODES) {
            if ((remaining and flag) != 0L) {
                remaining = remaining and flag.inv()
                session.sendKey(code, down = false, flags = remaining)
            }
        }
    }

    fun pressMacKey(code: Int) {
        if (!interactive) return
        val flags = modifiers
        session.pressKey(code, flags)
        if (flags != 0L) releaseModifiers()
    }

    fun commandShortcut(code: Int) {
        if (!interactive) return
        if (modifiers != 0L) releaseModifiers()
        session.pressKey(code, session.shortcutFlag)
    }

    fun refreshRemoteViewport() {
        if (width < 320 || height < 200) return
        val insets = ViewCompat.getRootWindowInsets(this)
        val imeInsetVisible = insets?.isVisible(WindowInsetsCompat.Type.ime()) == true
        val imeBottomPx = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
        val statusBarTopPx = insets?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
        if (RdpView.shouldSyncRemoteViewport(viewportSyncAllowed, hasWindowFocus(), imeVisible, imeInsetVisible, imeBottomPx, statusBarTopPx)) {
            session.viewport(width, height)
        } else {
            session.holdViewport()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        overlay.cancelTouch()
        if (viewport.remoteWidth > 0 && viewport.remoteHeight > 0) {
            viewport.configure(w, h, viewport.remoteWidth, viewport.remoteHeight)
            if (imeVisible && prepareCursor()) {
                viewport.beginImeFocus(cursorX, cursorY)
            } else if (!imeVisible && viewport.imeFocused) {
                viewport.endImeFocus()
            }
            applyViewportTransform()
            onZoomChanged?.invoke(viewport.zoom)
        }
        post { refreshRemoteViewport() }
    }

    override fun onDetachedFromWindow() {
        releaseModifiers()
        overlay.cancelTouch()
        session.setSurface(null)
        surface?.release()
        surface = null
        super.onDetachedFromWindow()
    }

    private fun applyViewportTransform() {
        val w = textureView.width
        val h = textureView.height
        val b = viewport.bounds
        if (w <= 0 || h <= 0 || b.width() <= 0f || b.height() <= 0f) return
        transformMatrix.reset()
        transformMatrix.setScale(b.width() / w.toFloat(), b.height() / h.toFloat())
        transformMatrix.postTranslate(b.left, b.top)
        textureView.setTransform(transformMatrix)
        overlay.invalidate()
    }

    private fun normalizedFromRemote(rx: Float, ry: Float): Pair<Float, Float> {
        val rw = viewport.remoteWidth.coerceAtLeast(1)
        val rh = viewport.remoteHeight.coerceAtLeast(1)
        return (rx / rw.toFloat()).coerceIn(0f, 1f) to (ry / rh.toFloat()).coerceIn(0f, 1f)
    }

    private fun normalizedPoint(x: Float, y: Float, clamp: Boolean = true): Pair<Float, Float>? {
        if (trackpadMode) {
            if (!prepareCursor()) return null
            return normalizedFromRemote(cursorX, cursorY)
        }
        val remote = viewport.remote(x, y, clamp) ?: return null
        cursorX = remote.x
        cursorY = remote.y
        cursorReady = true
        return normalizedFromRemote(remote.x, remote.y)
    }

    private inner class OverlayView(context: Context) : View(context) {
        private val edit = SpannableStringBuilder()
        private var startX = 0f
        private var startY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var lastMoveEventAt = 0L
        private var downValid = false
        private var dragging = false
        private var singleScrolling = false
        private var doubleTapDragArmed = false
        private var singleScrollAccX = 0f
        private var singleScrollAccY = 0f
        private var moved = false
        private var multi = false
        private var multiKind = 0 // 0=undecided, 1=scroll, 2=pinch, 3=three-finger pan
        private var lastSpan = 0f
        private var lastCenterX = 0f
        private var lastCenterY = 0f
        private var twoFingerTapCandidate = false
        private var longPressFired = false
        private var lastTapAt = 0L
        private var lastTapX = 0f
        private var lastTapY = 0f
        private var lastMoveSentAt = 0L

        private var feedbackAt = 0L
        private var feedbackX = 0f
        private var feedbackY = 0f
        private var feedbackRight = false
        private val feedbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
        }
        private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
        private val cursorStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = density }
        private val cursorPath = Path()

        private val longPressTask = Runnable {
            if (!downValid || moved || dragging || multi) return@Runnable
            longPressFired = true
            val pt = normalizedPoint(startX, startY, clamp = false) ?: return@Runnable
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            session.sendMove(pt.first, pt.second)
            session.sendButton(pt.first, pt.second, button = 1, down = true, clicks = 1)
            session.sendButton(pt.first, pt.second, button = 1, down = false, clicks = 1)
            val fx = if (trackpadMode) viewport.localX(cursorX) else startX
            val fy = if (trackpadMode) viewport.localY(cursorY) else startY
            showFeedback(fx, fy, right = true)
        }

        init {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        fun cancelTouch() {
            removeCallbacks(longPressTask)
            if (dragging) {
                normalizedPoint(lastX, lastY, clamp = true)?.let {
                    session.sendButton(it.first, it.second, button = 0, down = false, clicks = 1)
                }
            }
            downValid = false
            dragging = false
            singleScrolling = false
            doubleTapDragArmed = false
            singleScrollAccX = 0f
            singleScrollAccY = 0f
            moved = false
            multi = false
            multiKind = 0
            twoFingerTapCandidate = false
            longPressFired = false
        }

        private fun showFeedback(x: Float, y: Float, right: Boolean) {
            feedbackX = x
            feedbackY = y
            feedbackRight = right
            feedbackAt = SystemClock.uptimeMillis()
            postInvalidateOnAnimation()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            loginBitmap?.let { bmp ->
                if (!bmp.isRecycled && viewport.bounds.width() > 0f && viewport.bounds.height() > 0f) {
                    canvas.drawBitmap(bmp, null, viewport.bounds, loginPaint)
                }
            }
            if (trackpadMode && cursorReady && viewport.remoteWidth > 0) {
                val lx = viewport.localX(cursorX)
                val ly = viewport.localY(cursorY)
                val s = 14f * density
                cursorPath.reset()
                cursorPath.moveTo(lx, ly)
                cursorPath.lineTo(lx, ly + s)
                cursorPath.lineTo(lx + s * 0.28f, ly + s * 0.74f)
                cursorPath.lineTo(lx + s * 0.68f, ly + s * 0.70f)
                cursorPath.close()
                canvas.drawPath(cursorPath, cursorFill)
                canvas.drawPath(cursorPath, cursorStroke)
            }
            if (feedbackAt == 0L) return
            val elapsed = SystemClock.uptimeMillis() - feedbackAt
            if (elapsed >= 280L) {
                feedbackAt = 0L
                return
            }
            val progress = elapsed / 280f
            val radius = (10f + progress * 20f) * density
            feedbackPaint.color = if (feedbackRight) Color.argb(((1f - progress) * 220).roundToInt(), 124, 240, 184)
            else Color.argb(((1f - progress) * 180).roundToInt(), 255, 255, 255)
            canvas.drawCircle(feedbackX, feedbackY, radius, feedbackPaint)
            postInvalidateOnAnimation()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!interactive || viewport.remoteWidth <= 0 || viewport.remoteHeight <= 0) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelTouch()
                    requestFocus()
                    startX = event.x
                    startY = event.y
                    lastX = event.x
                    lastY = event.y
                    lastMoveEventAt = event.eventTime
                    val nowDown = SystemClock.uptimeMillis()
                    doubleTapDragArmed = !trackpadMode && lastTapAt != 0L && (nowDown - lastTapAt) <= 300L &&
                        hypot(startX - lastTapX, startY - lastTapY) <= touchSlop * 2f
                    downValid = if (trackpadMode) prepareCursor() else viewport.remote(startX, startY, clamp = false) != null
                    if (downValid) {
                        postDelayed(longPressTask, 450L)
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    removeCallbacks(longPressTask)
                    if (dragging) {
                        normalizedPoint(lastX, lastY, clamp = true)?.let {
                            session.sendButton(it.first, it.second, button = 0, down = false, clicks = 1)
                        }
                        dragging = false
                    }
                    if (event.pointerCount == 2) {
                        multi = true
                        multiKind = 0
                        twoFingerTapCandidate = true
                        lastCenterX = (event.getX(0) + event.getX(1)) / 2f
                        lastCenterY = (event.getY(0) + event.getY(1)) / 2f
                        lastSpan = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
                    } else if (event.pointerCount >= 3) {
                        multi = true
                        multiKind = 3
                        twoFingerTapCandidate = false
                        lastCenterX = (event.getX(0) + event.getX(1) + event.getX(2)) / 3f
                        lastCenterY = (event.getY(0) + event.getY(1) + event.getY(2)) / 3f
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (multi) {
                        if (multiKind == 3 && event.pointerCount >= 3) {
                            val cx = (event.getX(0) + event.getX(1) + event.getX(2)) / 3f
                            val cy = (event.getY(0) + event.getY(1) + event.getY(2)) / 3f
                            viewport.pan(cx - lastCenterX, cy - lastCenterY)
                            applyViewportTransform()
                            lastCenterX = cx
                            lastCenterY = cy
                            return true
                        }
                        if (event.pointerCount >= 2) {
                            val cx = (event.getX(0) + event.getX(1)) / 2f
                            val cy = (event.getY(0) + event.getY(1)) / 2f
                            val span = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
                            val dx = cx - lastCenterX
                            val dy = cy - lastCenterY
                            val dSpan = span - lastSpan
                            if (hypot(dx, dy) > touchSlop || abs(dSpan) > touchSlop) {
                                twoFingerTapCandidate = false
                            }
                            if (multiKind == 0) {
                                multiKind = if (abs(dSpan) > touchSlop * 1.4f) 2 else if (hypot(dx, dy) > touchSlop) 1 else 0
                            }
                            if (multiKind == 2 && lastSpan > 1f) {
                                viewport.scale(span / lastSpan, lastCenterX, lastCenterY, cx, cy)
                                applyViewportTransform()
                                onZoomChanged?.invoke(viewport.zoom)
                            } else if (multiKind == 1) {
                                session.sendScroll(dx.roundToInt(), dy.roundToInt(), pixels = true)
                            }
                            lastCenterX = cx
                            lastCenterY = cy
                            lastSpan = span
                        }
                        return true
                    }
                    if (!downValid || longPressFired) return true
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    val dist = hypot(event.x - startX, event.y - startY)
                    if (!moved && dist > touchSlop) {
                        moved = true
                        removeCallbacks(longPressTask)
                    }
                    if (trackpadMode) {
                        if (moved && prepareCursor()) {
                            val dt = (event.eventTime - lastMoveEventAt).coerceIn(4L, 64L)
                            val gain = RdpPointerMath.trackpadGain(dx, dy, dt, density)
                            val scale = viewport.pixelScale.coerceAtLeast(0.1f)
                            cursorX = (cursorX + dx * gain / scale).coerceIn(0f, (viewport.remoteWidth - 1).coerceAtLeast(0).toFloat())
                            cursorY = (cursorY + dy * gain / scale).coerceIn(0f, (viewport.remoteHeight - 1).coerceAtLeast(0).toFloat())
                            if (viewport.zoom > 1.02f) {
                                viewport.reveal(cursorX, cursorY, 36f * density)
                                applyViewportTransform()
                            } else {
                                invalidate()
                            }
                            val now = SystemClock.uptimeMillis()
                            if (now - lastMoveSentAt >= 12L) {
                                lastMoveSentAt = now
                                val pt = normalizedFromRemote(cursorX, cursorY)
                                session.sendMove(pt.first, pt.second)
                            }
                        }
                    } else if (doubleTapDragArmed) {
                        if (moved && !dragging) {
                            dragging = true
                            normalizedPoint(startX, startY, clamp = true)?.let {
                                session.sendMove(it.first, it.second)
                                session.sendButton(it.first, it.second, button = 0, down = true, clicks = 1)
                            }
                        }
                        if (dragging) {
                            val now = SystemClock.uptimeMillis()
                            if (now - lastMoveSentAt >= 12L) {
                                lastMoveSentAt = now
                                normalizedPoint(event.x, event.y, clamp = true)?.let {
                                    session.sendMove(it.first, it.second)
                                }
                            }
                        }
                    } else if (moved) {
                        // Direct-touch single-finger swipe scrolls the page smoothly (like touch on Windows),
                        // instead of holding left mouse button and selecting text. Double-tap-and-drag selects/drags.
                        if (!singleScrolling) {
                            singleScrolling = true
                            normalizedPoint(startX, startY, clamp = true)?.let {
                                session.sendMove(it.first, it.second)
                            }
                        }
                        singleScrollAccX += dx * 1.4f
                        singleScrollAccY += dy * 1.4f
                        val sx = singleScrollAccX.roundToInt()
                        val sy = singleScrollAccY.roundToInt()
                        if (sx != 0 || sy != 0) {
                            singleScrollAccX -= sx
                            singleScrollAccY -= sy
                            session.sendScroll(sx, sy, pixels = true)
                        }
                    }
                    lastX = event.x
                    lastY = event.y
                    lastMoveEventAt = event.eventTime
                    return true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (multi && twoFingerTapCandidate && event.pointerCount == 2) {
                        twoFingerTapCandidate = false
                        normalizedPoint(lastCenterX, lastCenterY, clamp = false)?.let {
                            session.sendMove(it.first, it.second)
                            session.sendButton(it.first, it.second, button = 1, down = true, clicks = 1)
                            session.sendButton(it.first, it.second, button = 1, down = false, clicks = 1)
                            val fx = if (trackpadMode) viewport.localX(cursorX) else lastCenterX
                            val fy = if (trackpadMode) viewport.localY(cursorY) else lastCenterY
                            showFeedback(fx, fy, right = true)
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(longPressTask)
                    if (multi) {
                        multi = false
                        multiKind = 0
                        return true
                    }
                    if (downValid && !longPressFired) {
                        if (dragging) {
                            normalizedPoint(event.x, event.y, clamp = true)?.let {
                                session.sendMove(it.first, it.second)
                                session.sendButton(it.first, it.second, button = 0, down = false, clicks = 1)
                            }
                        } else if (!moved) {
                            val now = SystemClock.uptimeMillis()
                            val isDouble = lastTapAt != 0L && (now - lastTapAt) <= 300L &&
                                hypot(event.x - lastTapX, event.y - lastTapY) <= touchSlop * 2f
                            val clicks = if (isDouble) 2 else 1
                            lastTapAt = if (isDouble) 0L else now
                            lastTapX = event.x
                            lastTapY = event.y
                            normalizedPoint(event.x, event.y, clamp = false)?.let {
                                session.sendMove(it.first, it.second)
                                session.sendButton(it.first, it.second, button = 0, down = true, clicks = clicks)
                                session.sendButton(it.first, it.second, button = 0, down = false, clicks = clicks)
                                val fx = if (trackpadMode) viewport.localX(cursorX) else event.x
                                val fy = if (trackpadMode) viewport.localY(cursorY) else event.y
                                showFeedback(fx, fy, right = false)
                                onPrimaryTap?.invoke()
                            }
                        }
                    }
                    downValid = false
                    dragging = false
                    singleScrolling = false
                    doubleTapDragArmed = false
                    singleScrollAccX = 0f
                    singleScrollAccY = 0f
                    moved = false
                    longPressFired = false
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelTouch()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onCheckIsTextEditor(): Boolean = true

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
            edit.clear()
            return object : BaseInputConnection(this, true) {
                override fun getEditable(): Editable = edit

                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    val str = text?.toString().orEmpty()
                    if (interactive && str.isNotEmpty()) {
                        val latched = modifiers
                        val single = str.singleOrNull()
                        val shortcutCode = if (latched != 0L && single != null) asciiToMacKeyCode(single) else null
                        if (shortcutCode != null) {
                            session.pressKey(shortcutCode, latched)
                            releaseModifiers()
                        } else {
                            session.sendText(str)
                            if (latched != 0L) releaseModifiers()
                        }
                    }
                    edit.clear()
                    return true
                }

                override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                    if (interactive && beforeLength > 0) {
                        val latched = modifiers
                        repeat(beforeLength.coerceAtMost(8)) {
                            session.pressKey(MacKeyMap.KEY_BACKSPACE, latched)
                        }
                        if (latched != 0L) releaseModifiers()
                    }
                    edit.clear()
                    return true
                }

                override fun sendKeyEvent(event: KeyEvent): Boolean {
                    if (handleKey(event)) return true
                    return super.sendKeyEvent(event)
                }
            }
        }

        override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
            if (event.isCtrlPressed || event.isMetaPressed || event.isAltPressed) {
                if (handleKey(event)) return true
            }
            return super.onKeyPreIme(keyCode, event)
        }

        override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
            if (handleKey(event)) true else super.onKeyDown(keyCode, event)

        override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
            if (handleKey(event)) true else super.onKeyUp(keyCode, event)

        private fun handleKey(event: KeyEvent): Boolean {
            if (!interactive) return false
            if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
            val down = event.action == KeyEvent.ACTION_DOWN
            val flags = MacKeyMap.flags(event, ctrlAsCommand = false) or modifiers
            val hasCommandMod = (flags and (MacKeyMap.FLAG_COMMAND or MacKeyMap.FLAG_CONTROL or MacKeyMap.FLAG_OPTION or MacKeyMap.FLAG_FN)) != 0L
            val unicode = event.unicodeChar
            val isPrintable = unicode in 0x20..0x10ffff && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed && modifiers == 0L
            if (isPrintable && !hasCommandMod) {
                if (down) session.sendText(String(Character.toChars(unicode)))
                return true
            }
            val code = MacKeyMap.keyCode(event.keyCode, ctrlAsCommand = false) ?: return false
            session.sendKey(code, down, flags)
            if (!down && modifiers != 0L && !MacKeyMap.isModifier(event.keyCode)) {
                releaseModifiers()
            }
            return true
        }
    }

    companion object {
        private fun asciiToMacKeyCode(ch: Char): Int? = when (ch.lowercaseChar()) {
            'a' -> 0; 's' -> 1; 'd' -> 2; 'f' -> 3; 'h' -> 4; 'g' -> 5; 'z' -> 6; 'x' -> 7; 'c' -> 8; 'v' -> 9; 'b' -> 11
            'q' -> 12; 'w' -> 13; 'e' -> 14; 'r' -> 15; 'y' -> 16; 't' -> 17
            '1' -> 18; '2' -> 19; '3' -> 20; '4' -> 21; '6' -> 22; '5' -> 23; '=' -> 24; '9' -> 25; '7' -> 26; '-' -> 27; '8' -> 28; '0' -> 29
            ']' -> 30; 'o' -> 31; 'u' -> 32; '[' -> 33; 'i' -> 34; 'p' -> 35
            'l' -> 37; 'j' -> 38; '\'' -> 39; 'k' -> 40; ';' -> 41; '\\' -> 42; ',' -> 43; '/' -> 44; 'n' -> 45; 'm' -> 46; '.' -> 47; '`' -> 50
            else -> null
        }
    }
}
