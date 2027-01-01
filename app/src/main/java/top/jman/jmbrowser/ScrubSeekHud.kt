package top.jman.jmbrowser

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * v1.2.2: pure helpers for the live drag-seek HUD.
 *
 * Two scrub sources feed the same native HUD overlay (drawn above GeckoView, so it stays
 * visible in DOM fullscreen too):
 *  1. The built-in pinch horizontal-seek gesture (video body).
 *  2. Pinch-dragging a webpage video progress bar / slider (reported by the video-gestures
 *     content script as "scrubPreview" / "scrubEnd" native messages). The bottom control strip
 *     of a video is deliberately excluded from the built-in gesture so page controls keep working,
 *     which is why progress-bar drags previously had no live hint.
 */
object ScrubSeekHud {
    const val MSG_PREVIEW = "scrubPreview"
    const val MSG_END = "scrubEnd"
    const val RELEASE_HIDE_DELAY_MS = 520L
    const val CANCEL_HIDE_DELAY_MS = 220L

    data class Preview(val deltaSec: Double, val targetSec: Double, val durationSec: Double)

    /** "+01:25" / "-00:32" / "+1:02:03" */
    fun formatDelta(deltaSec: Double): String {
        val rounded = deltaSec.roundToInt()
        val sign = if (rounded < 0) "-" else "+"
        return sign + VideoGestureStateMachine.formatTimestamp(abs(rounded).toDouble())
    }

    /** "⏩ 快进 +01:25" / "⏪ 后退 -00:32" */
    fun titleForDelta(deltaSec: Double): String {
        val forward = deltaSec.roundToInt() >= 0
        return (if (forward) "⏩ 快进 " else "⏪ 后退 ") + formatDelta(deltaSec)
    }

    /** "14:32 / 48:10"; live streams without a finite duration show only the target. */
    fun subtitleForTarget(targetSec: Double, durationSec: Double): String {
        val target = VideoGestureStateMachine.formatTimestamp(targetSec)
        return if (durationSec.isFinite() && durationSec > 0.0) {
            "$target / ${VideoGestureStateMachine.formatTimestamp(durationSec)}"
        } else {
            target
        }
    }

    fun progressFraction(targetSec: Double, durationSec: Double): Float {
        if (!durationSec.isFinite() || durationSec <= 0.0 || !targetSec.isFinite()) return -1f
        return (targetSec / durationSec).toFloat().coerceIn(0f, 1f)
    }

    private fun finiteOrNull(v: Double?): Double? = if (v != null && v.isFinite()) v else null

    /**
     * Validates a scrub preview reported by the content script. Returns null for malformed data.
     * Target is clamped into [0, duration] when the duration is known.
     */
    fun sanitizePreview(targetSec: Double?, durationSec: Double?, startSec: Double?, deltaSec: Double?): Preview? {
        val rawTarget = finiteOrNull(targetSec) ?: return null
        val duration = finiteOrNull(durationSec)?.takeIf { it > 0.0 } ?: 0.0
        val target = if (duration > 0.0) rawTarget.coerceIn(0.0, duration) else rawTarget.coerceAtLeast(0.0)
        val start = finiteOrNull(startSec)
        val delta = when {
            start != null -> target - start
            else -> finiteOrNull(deltaSec) ?: 0.0
        }
        return Preview(deltaSec = delta, targetSec = target, durationSec = duration)
    }
}
