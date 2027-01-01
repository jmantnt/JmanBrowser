package top.jman.jmbrowser

import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import org.mozilla.geckoview.GeckoView
import kotlin.math.abs

/**
 * GeckoView subclass optimized for PICO OS 6 2D spatial panel hand interaction:
 * 1. Normalizes PICO eye-gaze + pinch / controller pointer events (mouse, stylus, button press/release,
 *    or standard finger touch) into clean touchscreen streams for GeckoView PanZoomController.
 * 2. Tracks eye-gaze / spatial pointer hover coordinates so video hover state is known before pinch.
 * 3. Integrates [VideoGestureInterceptor] so horizontal/vertical pinch-drags inside active HTML5
 *    <video> elements control seek and volume without ever interfering with normal browsing, scrolling,
 *    links, or short pinch-taps on video controls.
 *
 * Diagnostics: adb logcat -s JMBrowserInput
 */
class PicoGeckoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : GeckoView(context, attrs) {

    interface VideoGestureInterceptor {
        fun onPointerHover(x: Float, y: Float, viewWidth: Int, viewHeight: Int)
        fun onVideoGestureDown(x: Float, y: Float, timeMs: Long, viewWidth: Int, viewHeight: Int): Boolean
        /** Returns true if the gesture has locked (SEEK or VOLUME) and consumes this move. */
        fun onVideoGestureMove(x: Float, y: Float, density: Float): Boolean
        /** Returns true if the gesture consumed the UP (seek commit, volume commit, or double-pinch fullscreen). */
        fun onVideoGestureUp(x: Float, y: Float, timeMs: Long, density: Float): Boolean
        fun onVideoGestureCancel()
    }

    /** Runtime toggle for the PICO spatial pointer compatibility conversion. Default ON. */
    var picoTouchCompatEnabled: Boolean = true

    /** Passive observer used to suppress context menus caused by pinch-dragging videos. */
    var videoInputObserver: ((Int, Float, Float, Boolean) -> Unit)? = null

    /** Optional video gesture interceptor wired by MainActivity. */
    var videoGestureInterceptor: VideoGestureInterceptor? = null

    /** Last known spatial pointer / eye-gaze hover position in view pixels. */
    var lastHoverX: Float = -1f
        private set
    var lastHoverY: Float = -1f
        private set

    private val tag = "JMBrowserInput"
    private var lastMoveLog = 0L
    private var lastHoverLog = 0L

    private var synthSequenceActive = false
    private var synthFromButtons = false
    private var gestureDownTime = 0L
    private var lastGestureTime = 0L
    private var nativeTouchActive = false
    private var buttonEndedAt = -1000L
    private var touchEndedAt = -1000L
    private var downX = 0f
    private var downY = 0f
    private var lastSynthX = 0f
    private var lastSynthY = 0f
    private var secondaryButtonActive = false
    private var videoCandidateActive = false
    private var videoGestureLocked = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val viewDensity = resources.displayMetrics.density

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            resetActiveSequences()
        }
    }

    private fun resetActiveSequences() {
        val shouldCancelGecko = synthSequenceActive && !videoGestureLocked
        if (videoCandidateActive || videoGestureLocked) {
            videoGestureInterceptor?.onVideoGestureCancel()
            videoCandidateActive = false
            videoGestureLocked = false
        }
        if (shouldCancelGecko) {
            val now = maxOf(lastGestureTime, SystemClock.uptimeMillis())
            val cancelEv = MotionEvent.obtain(
                gestureDownTime,
                now,
                MotionEvent.ACTION_CANCEL,
                lastSynthX,
                lastSynthY,
                0,
            )
            cancelEv.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                super.onTouchEvent(cancelEv)
            } finally {
                cancelEv.recycle()
            }
        }
        synthSequenceActive = false
        synthFromButtons = false
        nativeTouchActive = false
        secondaryButtonActive = false
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun actionName(a: Int): String = when (a and MotionEvent.ACTION_MASK) {
        MotionEvent.ACTION_DOWN -> "DOWN"
        MotionEvent.ACTION_UP -> "UP"
        MotionEvent.ACTION_MOVE -> "MOVE"
        MotionEvent.ACTION_CANCEL -> "CANCEL"
        MotionEvent.ACTION_POINTER_DOWN -> "POINTER_DOWN"
        MotionEvent.ACTION_POINTER_UP -> "POINTER_UP"
        MotionEvent.ACTION_HOVER_MOVE -> "HOVER_MOVE"
        MotionEvent.ACTION_HOVER_ENTER -> "HOVER_ENTER"
        MotionEvent.ACTION_HOVER_EXIT -> "HOVER_EXIT"
        MotionEvent.ACTION_SCROLL -> "SCROLL"
        MotionEvent.ACTION_BUTTON_PRESS -> "BUTTON_PRESS"
        MotionEvent.ACTION_BUTTON_RELEASE -> "BUTTON_RELEASE"
        else -> "ACTION_$a"
    }

    private fun toolName(t: Int): String = when (t) {
        MotionEvent.TOOL_TYPE_FINGER -> "FINGER"
        MotionEvent.TOOL_TYPE_STYLUS -> "STYLUS"
        MotionEvent.TOOL_TYPE_MOUSE -> "MOUSE"
        MotionEvent.TOOL_TYPE_ERASER -> "ERASER"
        MotionEvent.TOOL_TYPE_UNKNOWN -> "UNKNOWN"
        else -> "TOOL_$t"
    }

    private fun logEvent(where: String, ev: MotionEvent, extra: String = "") {
        val a = ev.actionMasked
        val now = SystemClock.uptimeMillis()
        if (a == MotionEvent.ACTION_MOVE) {
            if (now - lastMoveLog < 250) return
            lastMoveLog = now
        } else if (a == MotionEvent.ACTION_HOVER_MOVE || a == MotionEvent.ACTION_HOVER_ENTER || a == MotionEvent.ACTION_HOVER_EXIT) {
            if (now - lastHoverLog < 500) return
            lastHoverLog = now
        }
        val tool = if (ev.pointerCount > 0) toolName(ev.getToolType(0)) else "-"
        Log.i(
            tag,
            "$where ${actionName(a)} src=0x${Integer.toHexString(ev.source)} tool=$tool " +
                "btn=0x${Integer.toHexString(ev.buttonState)} actionBtn=0x${Integer.toHexString(ev.actionButton)} " +
                "ptrs=${ev.pointerCount} x=${ev.x.toInt()} y=${ev.y.toInt()} focus=${hasFocus()} " +
                "compat=$picoTouchCompatEnabled $extra"
        )
    }

    private fun isNonStandard(ev: MotionEvent): Boolean {
        val tool = if (ev.pointerCount > 0) ev.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        val touchscreenFinger = ev.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) && tool == MotionEvent.TOOL_TYPE_FINGER
        if (!touchscreenFinger) return true
        if (ev.buttonState != 0) return true
        return false
    }

    private fun ensureFocus(reason: String) {
        if (!hasFocus()) {
            val a = requestFocus()
            val b = requestFocusFromTouch()
            Log.i(tag, "requestFocus($reason) -> $a / fromTouch -> $b now=${hasFocus()}")
        }
    }

    private fun synthesize(ev: MotionEvent, action: Int): MotionEvent {
        val n = ev.pointerCount.coerceAtLeast(1)
        val props = Array(n) { i ->
            MotionEvent.PointerProperties().also {
                if (i < ev.pointerCount) ev.getPointerProperties(i, it) else it.id = 0
                it.toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(n) { i ->
            MotionEvent.PointerCoords().also {
                if (i < ev.pointerCount) ev.getPointerCoords(i, it) else {
                    it.x = ev.x
                    it.y = ev.y
                }
                if (it.pressure <= 0f) it.pressure = 1f
                if (it.size <= 0f) it.size = 1f
            }
        }
        if (action == MotionEvent.ACTION_DOWN) {
            gestureDownTime = ev.eventTime
            lastGestureTime = ev.eventTime
        }
        lastGestureTime = maxOf(lastGestureTime, ev.eventTime)
        return MotionEvent.obtain(
            gestureDownTime,
            lastGestureTime,
            action,
            n,
            props,
            coords,
            ev.metaState,
            0,
            if (ev.xPrecision > 0f) ev.xPrecision else 1f,
            if (ev.yPrecision > 0f) ev.yPrecision else 1f,
            ev.deviceId,
            ev.edgeFlags,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )
    }

    private fun sendSynth(ev: MotionEvent, action: Int): Boolean {
        val s = synthesize(ev, action)
        return try {
            super.onTouchEvent(s)
        } finally {
            s.recycle()
        }
    }

    private fun movedBeyondSlop(ev: MotionEvent) = abs(ev.x - downX) > touchSlop || abs(ev.y - downY) > touchSlop

    private fun begin(ev: MotionEvent, fromButtons: Boolean) {
        ensureFocus(if (fromButtons) "buttonDown" else "touchDown")
        videoInputObserver?.invoke(MotionEvent.ACTION_DOWN, ev.x, ev.y, false)
        synthSequenceActive = true
        synthFromButtons = fromButtons
        downX = ev.x
        downY = ev.y
        lastSynthX = ev.x
        lastSynthY = ev.y
        videoGestureLocked = false
        videoCandidateActive = videoGestureInterceptor?.onVideoGestureDown(
            ev.x, ev.y, ev.eventTime, width, height
        ) == true
        parent?.requestDisallowInterceptTouchEvent(true)
        sendSynth(ev, MotionEvent.ACTION_DOWN)
    }

    private fun handleMoveWithVideoGesture(ev: MotionEvent): Boolean {
        videoInputObserver?.invoke(MotionEvent.ACTION_MOVE, ev.x, ev.y, false)
        lastSynthX = ev.x
        lastSynthY = ev.y
        if (videoCandidateActive) {
            val locked = videoGestureInterceptor?.onVideoGestureMove(ev.x, ev.y, viewDensity) == true
            if (locked) {
                if (!videoGestureLocked) {
                    videoGestureLocked = true
                    // Cancel the in-flight touch inside GeckoView so webpage never scrolls/selects.
                    sendSynth(ev, MotionEvent.ACTION_CANCEL)
                }
                return true
            }
        }
        return sendSynth(ev, MotionEvent.ACTION_MOVE)
    }

    private fun end(ev: MotionEvent, action: Int): Boolean {
        videoInputObserver?.invoke(action, ev.x, ev.y, false)
        val fromButtons = synthFromButtons
        val wasLocked = videoGestureLocked
        var consumedByVideo = false

        if (videoCandidateActive) {
            consumedByVideo = if (action == MotionEvent.ACTION_CANCEL) {
                videoGestureInterceptor?.onVideoGestureCancel()
                false
            } else {
                videoGestureInterceptor?.onVideoGestureUp(ev.x, ev.y, ev.eventTime, viewDensity) == true
            }
        }

        val handled = when {
            wasLocked -> true // GeckoView already received ACTION_CANCEL when gesture locked
            consumedByVideo -> {
                // Double-pinch fullscreen consumed the second tap; cancel GeckoView tap cleanly.
                sendSynth(ev, MotionEvent.ACTION_CANCEL)
                true
            }
            else -> sendSynth(ev, action)
        }

        videoCandidateActive = false
        videoGestureLocked = false
        synthSequenceActive = false
        synthFromButtons = false
        if (fromButtons) buttonEndedAt = SystemClock.uptimeMillis()
        else touchEndedAt = SystemClock.uptimeMillis()
        parent?.requestDisallowInterceptTouchEvent(false)
        return handled
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!picoTouchCompatEnabled) return super.dispatchTouchEvent(ev)
        val a = ev.actionMasked
        logEvent("dispatchTouch", ev, if (isNonStandard(ev)) "[nonstd]" else "[std]")

        if (nativeTouchActive) {
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) nativeTouchActive = false
            return super.dispatchTouchEvent(ev)
        }

        when (a) {
            MotionEvent.ACTION_DOWN -> {
                if (synthSequenceActive && synthFromButtons) {
                    synthFromButtons = false
                    return true
                }
                if (synthSequenceActive) end(ev, MotionEvent.ACTION_CANCEL)
                begin(ev, false)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (synthSequenceActive) return handleMoveWithVideoGesture(ev)
                return super.dispatchTouchEvent(ev)
            }
            MotionEvent.ACTION_UP -> {
                if (!synthSequenceActive) {
                    if (SystemClock.uptimeMillis() - buttonEndedAt < 300) return true
                    Log.i(tag, "  UP without DOWN -> synthesizing tap")
                    begin(ev, false)
                    return end(ev, MotionEvent.ACTION_UP)
                }
                return end(ev, MotionEvent.ACTION_UP)
            }
            MotionEvent.ACTION_CANCEL -> {
                if (!synthSequenceActive) return super.dispatchTouchEvent(ev)
                return end(ev, MotionEvent.ACTION_CANCEL)
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                if (videoGestureLocked) return true
                if (!synthSequenceActive) return super.dispatchTouchEvent(ev)
                if (a == MotionEvent.ACTION_POINTER_DOWN && videoCandidateActive) {
                    // Multi-touch cancels single-hand video gesture candidate.
                    videoGestureInterceptor?.onVideoGestureCancel()
                    videoCandidateActive = false
                }
                return sendSynth(ev, ev.action)
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> return handleButton(ev)
            else -> return super.dispatchTouchEvent(ev)
        }
    }

    private fun handleButton(ev: MotionEvent): Boolean {
        val secondary = ev.actionButton == MotionEvent.BUTTON_SECONDARY
        if (secondary) {
            if (ev.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) {
                videoInputObserver?.invoke(MotionEvent.ACTION_DOWN, ev.x, ev.y, true)
                if (synthSequenceActive) {
                    end(ev, MotionEvent.ACTION_CANCEL)
                }
                secondaryButtonActive = true
                return super.onGenericMotionEvent(ev)
            }
            if (ev.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE) {
                val wasActive = secondaryButtonActive
                secondaryButtonActive = false
                if (wasActive || !synthSequenceActive) {
                    return super.onGenericMotionEvent(ev)
                }
                return true
            }
        }
        if (ev.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) {
            if (synthSequenceActive || nativeTouchActive) return true
            if (SystemClock.uptimeMillis() - touchEndedAt < 50) return true
            begin(ev, true)
            return true
        }
        if (synthSequenceActive && synthFromButtons && !secondary) {
            return end(ev, MotionEvent.ACTION_UP)
        }
        return true
    }

    private fun updateHoverTracking(ev: MotionEvent) {
        if (ev.actionMasked == MotionEvent.ACTION_HOVER_EXIT) {
            lastHoverX = -1f
            lastHoverY = -1f
        } else {
            lastHoverX = ev.x
            lastHoverY = ev.y
        }
        videoGestureInterceptor?.onPointerHover(lastHoverX, lastHoverY, width, height)
    }

    private fun handleActiveHover(ev: MotionEvent): Boolean {
        updateHoverTracking(ev)
        if (synthSequenceActive && synthFromButtons &&
            ev.actionMasked == MotionEvent.ACTION_HOVER_MOVE && ev.buttonState != 0
        ) {
            if (videoGestureLocked || movedBeyondSlop(ev)) {
                handleMoveWithVideoGesture(ev)
            }
        }
        return true
    }

    override fun onHoverEvent(ev: MotionEvent): Boolean {
        if (picoTouchCompatEnabled) {
            if (synthSequenceActive || nativeTouchActive) {
                return handleActiveHover(ev)
            }
            updateHoverTracking(ev)
        }
        return super.onHoverEvent(ev)
    }

    override fun onGenericMotionEvent(ev: MotionEvent): Boolean {
        val a = ev.actionMasked
        if (a == MotionEvent.ACTION_SCROLL) {
            logEvent("genericMotion", ev)
            return super.onGenericMotionEvent(ev)
        }
        if (!picoTouchCompatEnabled) return super.onGenericMotionEvent(ev)

        when (a) {
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                logEvent("genericMotion", ev, "[btn]")
                return handleButton(ev)
            }
            MotionEvent.ACTION_DOWN -> {
                if (!synthSequenceActive) begin(ev, true)
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (synthSequenceActive) {
                    if (synthFromButtons) return end(ev, MotionEvent.ACTION_UP)
                    return true
                }
                return super.onGenericMotionEvent(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                if (synthSequenceActive) return handleMoveWithVideoGesture(ev)
                return super.onGenericMotionEvent(ev)
            }
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_EXIT -> {
                if (synthSequenceActive || nativeTouchActive) return handleActiveHover(ev)
                updateHoverTracking(ev)
                return super.onGenericMotionEvent(ev)
            }
            MotionEvent.ACTION_CANCEL -> {
                if (synthSequenceActive && synthFromButtons) return end(ev, MotionEvent.ACTION_CANCEL)
                if (synthSequenceActive) return true
                return super.onGenericMotionEvent(ev)
            }
            else -> return super.onGenericMotionEvent(ev)
        }
    }
}
