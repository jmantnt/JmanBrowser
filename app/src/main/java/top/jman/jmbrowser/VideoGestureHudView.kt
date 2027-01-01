package top.jman.jmbrowser

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/**
 * Sleek frosted-glass floating HUD pill displayed during webpage video
 * gestures (pinch horizontal seek, pinch vertical volume, and fullscreen toggle confirmation).
 */
class VideoGestureHudView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val glassFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glassBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.25f)
        color = Color.argb(110, 225, 240, 255)
    }
    private val topSpecularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.1f)
        color = Color.argb(140, 255, 255, 255)
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(248, 244, 249, 255)
        textSize = dp(20f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 185, 215, 255)
        textSize = dp(14f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(72, 255, 255, 255)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(75, 99, 197, 255)
    }

    private val pillRect = RectF()
    private val trackRect = RectF()
    private val fillRect = RectF()

    private var titleText: String = ""
    private var subText: String = ""
    private var progressFraction: Float = -1f

    private val removeAfterFade = Runnable {
        visibility = GONE
        alpha = 0f
    }
    private val hideRunnable = Runnable {
        animate().cancel()
        animate().alpha(0f).setDuration(160L).start()
        removeCallbacks(removeAfterFade)
        postDelayed(removeAfterFade, 170L)
    }

    init {
        visibility = GONE
        alpha = 0f
        isClickable = false
        isFocusable = false
    }

    fun showSeek(deltaSec: Double, targetSec: Double, durationSec: Double) {
        titleText = ScrubSeekHud.titleForDelta(deltaSec)
        subText = ScrubSeekHud.subtitleForTarget(targetSec, durationSec)
        progressFraction = ScrubSeekHud.progressFraction(targetSec, durationSec)
        showImmediate(autoHideMs = 0L)
    }

    fun showVolume(volumePercent: Int, volumeFraction: Float) {
        val icon = when {
            volumePercent <= 0 -> "🔇"
            volumePercent < 40 -> "🔉"
            else -> "🔊"
        }
        titleText = "$icon 音量 ${volumePercent}%"
        subText = "上下滑动调节音量"
        progressFraction = volumeFraction.coerceIn(0f, 1f)
        showImmediate(autoHideMs = 0L)
    }

    fun showNotice(title: String, subtitle: String = "", durationMs: Long = 1100L) {
        titleText = title
        subText = subtitle
        progressFraction = -1f
        showImmediate(autoHideMs = durationMs)
    }

    fun scheduleHide(delayMs: Long = 650L) {
        removeCallbacks(hideRunnable)
        postDelayed(hideRunnable, delayMs)
    }

    fun hideNow() {
        removeCallbacks(hideRunnable)
        removeCallbacks(removeAfterFade)
        animate().cancel()
        alpha = 0f
        visibility = GONE
    }

    private fun showImmediate(autoHideMs: Long) {
        removeCallbacks(hideRunnable)
        removeCallbacks(removeAfterFade)
        animate().cancel()
        // Show on the first movement without depending on a fade-in animation.
        visibility = VISIBLE
        alpha = 1f
        elevation = dp(24f)
        val container = parent as? android.view.ViewGroup
        if (container != null && container.indexOfChild(this) != container.childCount - 1) {
            bringToFront()
        }
        if (width == 0 || height == 0) requestLayout()
        invalidate()
        postInvalidateOnAnimation()
        if (autoHideMs > 0L) {
            postDelayed(hideRunnable, autoHideMs)
        }
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent?): Boolean = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pillW = dp(272f).coerceAtMost(w - dp(32f))
        val hasBar = progressFraction >= 0f
        val hasSub = subText.isNotEmpty()
        val pillH = when {
            hasBar -> dp(94f)
            hasSub -> dp(78f)
            else -> dp(58f)
        }
        val left = (w - pillW) * 0.5f
        val top = (h - pillH) * 0.42f
        val radius = dp(22f)
        pillRect.set(left, top, left + pillW, top + pillH)

        glassFillPaint.shader = LinearGradient(
            left, top, left, top + pillH,
            intArrayOf(
                Color.argb(226, 26, 38, 62),
                Color.argb(214, 14, 21, 38),
            ),
            null,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRoundRect(pillRect, radius, radius, glassFillPaint)
        canvas.drawRoundRect(pillRect, radius, radius, glassBorderPaint)
        canvas.drawLine(
            left + radius,
            top + dp(1.4f),
            left + pillW - radius,
            top + dp(1.4f),
            topSpecularPaint,
        )

        val cx = left + pillW * 0.5f
        val titleY = top + dp(34f)
        canvas.drawText(titleText, cx, titleY, titlePaint)

        if (hasSub) {
            canvas.drawText(subText, cx, titleY + dp(22f), subPaint)
        }

        if (hasBar) {
            val barMargin = dp(22f)
            val barH = dp(7f)
            val barTop = top + pillH - dp(20f)
            val barW = pillW - barMargin * 2f
            trackRect.set(left + barMargin, barTop, left + barMargin + barW, barTop + barH)
            canvas.drawRoundRect(trackRect, barH * 0.5f, barH * 0.5f, trackPaint)

            val fw = (barW * progressFraction).coerceAtLeast(barH)
            fillRect.set(trackRect.left, trackRect.top, trackRect.left + fw, trackRect.bottom)
            fillPaint.shader = LinearGradient(
                fillRect.left, fillRect.top, fillRect.right, fillRect.top,
                intArrayOf(Color.rgb(235, 246, 255), Color.rgb(99, 197, 255)),
                null,
                Shader.TileMode.CLAMP,
            )
            canvas.drawRoundRect(
                fillRect.left, fillRect.top - dp(2f), fillRect.right, fillRect.bottom + dp(2f),
                barH, barH, glowPaint,
            )
            canvas.drawRoundRect(fillRect, barH * 0.5f, barH * 0.5f, fillPaint)
        }
    }
}
