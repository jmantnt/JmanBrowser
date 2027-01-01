package top.jman.jmbrowser

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Pure state machine for PICO 2D spatial panel HTML5 <video> pinch-drag gestures:
 * - Pinch + drag horizontally inside video: right = seek forward, left = seek backward
 * - Pinch + drag vertically inside video: up = volume up, down = volume down
 * - Short pinch-tap (< deadzone): passes straight through to webpage (play/pause, controls)
 * - Double-pinch inside video (optional backup when OS gates 26-joint fist tracking): toggle fullscreen
 * - Outside active <video> bounds: 100% pass-through (zero interference with normal browsing/scrolling)
 */
class VideoGestureStateMachine(
    private val config: Config = Config(),
) {
    data class Config(
        val deadzoneDp: Float = 20f,
        val axisLockRatio: Float = 1.25f,
        val seekDpPerSecondFine: Float = 9f,
        val seekFineRangeDp: Float = 120f,
        val seekDpPerSecondFast: Float = 4.5f,
        val volumeFullSpanDp: Float = 260f,
        val doublePinchMaxIntervalMs: Long = 580L,
        val doublePinchMaxDistanceDp: Float = 72f,
    )

    data class VideoBounds(
        val left: Float = 0f,
        val top: Float = 0f,
        val right: Float = 0f,
        val bottom: Float = 0f,
        val currentTimeSec: Double = 0.0,
        val durationSec: Double = 0.0,
        val isFullscreen: Boolean = false,
        val paused: Boolean = true,
        val muted: Boolean = false,
        val hasActiveVideo: Boolean = false,
    ) {
        fun containsNormalized(nx: Float, ny: Float): Boolean {
            if (!hasActiveVideo) return false
            if (right <= left || bottom <= top) return false
            return nx in left..right && ny in top..bottom
        }
    }

    enum class Mode { IDLE, PASSTHROUGH, CANDIDATE, SEEKING, VOLUME }

    enum class DownDecision { OUTSIDE_VIDEO, CANDIDATE }

    sealed class MoveUpdate {
        data object None : MoveUpdate()
        data class SeekPreview(
            val deltaSec: Double,
            val targetSec: Double,
            val durationSec: Double,
            val justLocked: Boolean,
        ) : MoveUpdate()

        data class VolumePreview(
            val volumeFraction: Float,
            val volumePercent: Int,
            val increasing: Boolean,
            val justLocked: Boolean,
        ) : MoveUpdate()
    }

    sealed class UpResult {
        data object None : UpResult()
        data object PassThroughTap : UpResult()
        data object DoublePinchFullscreen : UpResult()
        data class CommitSeek(val targetSec: Double, val deltaSec: Double, val durationSec: Double) : UpResult()
        data class CommitVolume(val volumeFraction: Float, val volumePercent: Int) : UpResult()
    }

    var enabled: Boolean = true
    var doublePinchFullscreenEnabled: Boolean = true

    var bounds: VideoBounds = VideoBounds()
        private set

    var mode: Mode = Mode.IDLE
        private set

    private var downX = 0f
    private var downY = 0f
    private var startTimeSec = 0.0
    private var startVolumeFraction = 0.5f
    private var lastTargetSec = 0.0
    private var lastDeltaSec = 0.0
    private var lastVolumeFraction = 0.5f

    private var lastTapTimeMs = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    fun updateBounds(newBounds: VideoBounds) {
        bounds = newBounds
    }

    fun isPointInsideVideo(x: Float, y: Float, viewWidth: Int, viewHeight: Int): Boolean {
        if (!enabled || !bounds.hasActiveVideo || viewWidth <= 0 || viewHeight <= 0) return false
        val nx = x / viewWidth.toFloat()
        val ny = y / viewHeight.toFloat()
        return bounds.containsNormalized(nx, ny)
    }

    fun onDown(
        x: Float,
        y: Float,
        timeMs: Long,
        viewWidth: Int,
        viewHeight: Int,
        currentVolumeFraction: Float,
    ): DownDecision {
        if (!isPointInsideVideo(x, y, viewWidth, viewHeight)) {
            mode = Mode.PASSTHROUGH
            return DownDecision.OUTSIDE_VIDEO
        }
        downX = x
        downY = y
        startTimeSec = bounds.currentTimeSec.coerceAtLeast(0.0)
        startVolumeFraction = currentVolumeFraction.coerceIn(0f, 1f)
        lastTargetSec = startTimeSec
        lastDeltaSec = 0.0
        lastVolumeFraction = startVolumeFraction
        mode = Mode.CANDIDATE
        return DownDecision.CANDIDATE
    }

    fun onMove(x: Float, y: Float, density: Float): MoveUpdate {
        if (mode == Mode.IDLE || mode == Mode.PASSTHROUGH) return MoveUpdate.None
        val safeDensity = density.coerceAtLeast(0.5f)
        val deadzonePx = config.deadzoneDp * safeDensity
        val dx = x - downX
        val dy = y - downY
        val absDx = abs(dx)
        val absDy = abs(dy)
        val dist = hypot(dx, dy)

        var justLocked = false
        if (mode == Mode.CANDIDATE) {
            if (dist < deadzonePx) return MoveUpdate.None
            mode = when {
                absDx > absDy * config.axisLockRatio -> Mode.SEEKING
                absDy > absDx * config.axisLockRatio -> Mode.VOLUME
                dist >= deadzonePx * 1.6f -> if (absDx >= absDy) Mode.SEEKING else Mode.VOLUME
                else -> return MoveUpdate.None
            }
            justLocked = true
            lastTapTimeMs = 0L
        }

        return when (mode) {
            Mode.SEEKING -> {
                val effectiveDx = dx - sign(dx) * (deadzonePx * 0.5f)
                val dpX = effectiveDx / safeDensity
                val rawDeltaSec = computeSeekDeltaSeconds(dpX)
                val duration = bounds.durationSec
                val target = if (duration > 0.0) {
                    (startTimeSec + rawDeltaSec).coerceIn(0.0, duration)
                } else {
                    (startTimeSec + rawDeltaSec).coerceAtLeast(0.0)
                }
                val clampedDelta = target - startTimeSec
                lastTargetSec = target
                lastDeltaSec = clampedDelta
                MoveUpdate.SeekPreview(
                    deltaSec = clampedDelta,
                    targetSec = target,
                    durationSec = duration,
                    justLocked = justLocked,
                )
            }
            Mode.VOLUME -> {
                val effectiveDy = dy - sign(dy) * (deadzonePx * 0.5f)
                val dpUp = -effectiveDy / safeDensity
                val targetVol = (startVolumeFraction + dpUp / config.volumeFullSpanDp).coerceIn(0f, 1f)
                lastVolumeFraction = targetVol
                MoveUpdate.VolumePreview(
                    volumeFraction = targetVol,
                    volumePercent = (targetVol * 100f).roundToInt().coerceIn(0, 100),
                    increasing = dpUp > 0f,
                    justLocked = justLocked,
                )
            }
            else -> MoveUpdate.None
        }
    }

    fun onUp(x: Float, y: Float, timeMs: Long, density: Float): UpResult {
        val currentMode = mode
        mode = Mode.IDLE
        return when (currentMode) {
            Mode.SEEKING -> UpResult.CommitSeek(
                targetSec = lastTargetSec,
                deltaSec = lastDeltaSec,
                durationSec = bounds.durationSec,
            )
            Mode.VOLUME -> UpResult.CommitVolume(
                volumeFraction = lastVolumeFraction,
                volumePercent = (lastVolumeFraction * 100f).roundToInt().coerceIn(0, 100),
            )
            Mode.CANDIDATE -> {
                if (doublePinchFullscreenEnabled) {
                    val safeDensity = density.coerceAtLeast(0.5f)
                    val dt = timeMs - lastTapTimeMs
                    val dist = hypot(x - lastTapX, y - lastTapY)
                    if (lastTapTimeMs > 0L && dt in 1..config.doublePinchMaxIntervalMs &&
                        dist <= config.doublePinchMaxDistanceDp * safeDensity
                    ) {
                        lastTapTimeMs = 0L
                        return UpResult.DoublePinchFullscreen
                    }
                    lastTapTimeMs = timeMs
                    lastTapX = x
                    lastTapY = y
                }
                UpResult.PassThroughTap
            }
            else -> UpResult.None
        }
    }

    fun onCancel() {
        mode = Mode.IDLE
        lastTapTimeMs = 0L
    }

    private fun computeSeekDeltaSeconds(dpX: Float): Double {
        val absDp = abs(dpX)
        val seconds = if (absDp <= config.seekFineRangeDp) {
            absDp / config.seekDpPerSecondFine
        } else {
            (config.seekFineRangeDp / config.seekDpPerSecondFine) +
                ((absDp - config.seekFineRangeDp) / config.seekDpPerSecondFast)
        }
        return if (dpX >= 0f) seconds.toDouble() else -seconds.toDouble()
    }

    companion object {
        fun formatTimestamp(seconds: Double): String {
            val total = seconds.coerceAtLeast(0.0).roundToInt()
            val h = total / 3600
            val m = (total % 3600) / 60
            val s = total % 60
            return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
        }
    }
}
