package top.jman.jmbrowser

import kotlin.math.sqrt

/**
 * 5-finger Fist-Close -> Fist-Open (握拳松开) state machine for toggling video fullscreen.
 *
 * Designed to consume 26-joint hand-tracking frames from PICO Spatial SDK (HandTrackingProvider)
 * or OpenXR (XR_EXT_hand_tracking) whenever 26-joint hand tracking is available.
 *
 * Note on PICO OS 6:
 * Official PICO Spatial SDK annotates HandTrackingProvider & HandTrackingData with
 * @RequiredFullSpace, so 2D Home Space panels (pvr.app.type=2d) do not receive 26-joint frames
 * unless elevated to Full Space. This detector remains ready for any live 26-joint feed and is
 * fully unit-tested.
 */
class FistReleaseDetector(
    private val config: Config = Config(),
) {
    data class Config(
        val fingerClosedCurlMin: Float = 0.72f,
        val thumbClosedCurlMin: Float = 0.55f,
        val minClosedHoldMs: Long = 80L,
        val fingerOpenCurlMax: Float = 0.35f,
        val avgOpenCurlMax: Float = 0.30f,
        val minReleaseWindowMs: Long = 120L,
        val maxReleaseWindowMs: Long = 1400L,
        val cooldownMs: Long = 900L,
    )

    data class Vec3(val x: Float, val y: Float, val z: Float)

    data class HandCurlSample(
        val timestampMs: Long,
        val thumbCurl: Float,
        val indexCurl: Float,
        val middleCurl: Float,
        val ringCurl: Float,
        val pinkyCurl: Float,
        val gazeOnVideo: Boolean,
        val tracked: Boolean = true,
    )

    enum class State { IDLE, CLOSING, FIST_CLOSED, COOLDOWN }

    enum class Event { NONE, FIST_RELEASE_TOGGLE }

    var state: State = State.IDLE
        private set

    private var closingStartedAtMs = 0L
    private var fistConfirmedAtMs = 0L
    private var lastTriggerAtMs = -10_000L

    fun reset() {
        state = State.IDLE
        closingStartedAtMs = 0L
        fistConfirmedAtMs = 0L
    }

    fun update(sample: HandCurlSample): Event {
        val now = sample.timestampMs
        if (!sample.tracked) {
            if (state != State.COOLDOWN) state = State.IDLE
            return Event.NONE
        }

        if (state == State.COOLDOWN) {
            if (now - lastTriggerAtMs >= config.cooldownMs) {
                state = State.IDLE
            } else {
                return Event.NONE
            }
        }

        val closed = isFistClosed(sample)
        val open = isHandOpen(sample)

        when (state) {
            State.IDLE -> {
                if (closed && sample.gazeOnVideo) {
                    closingStartedAtMs = now
                    state = State.CLOSING
                }
            }
            State.CLOSING -> {
                if (!sample.gazeOnVideo || !closed) {
                    state = State.IDLE
                } else if (now - closingStartedAtMs >= config.minClosedHoldMs) {
                    fistConfirmedAtMs = now
                    state = State.FIST_CLOSED
                }
            }
            State.FIST_CLOSED -> {
                val elapsed = now - fistConfirmedAtMs
                if (elapsed > config.maxReleaseWindowMs) {
                    state = State.IDLE
                } else if (open && elapsed >= config.minReleaseWindowMs) {
                    if (sample.gazeOnVideo) {
                        lastTriggerAtMs = now
                        state = State.COOLDOWN
                        return Event.FIST_RELEASE_TOGGLE
                    } else {
                        state = State.IDLE
                    }
                }
            }
            State.COOLDOWN -> Unit
        }
        return Event.NONE
    }

    private fun isFistClosed(s: HandCurlSample): Boolean {
        return s.thumbCurl >= config.thumbClosedCurlMin &&
            s.indexCurl >= config.fingerClosedCurlMin &&
            s.middleCurl >= config.fingerClosedCurlMin &&
            s.ringCurl >= config.fingerClosedCurlMin &&
            s.pinkyCurl >= config.fingerClosedCurlMin
    }

    private fun isHandOpen(s: HandCurlSample): Boolean {
        val four = listOf(s.indexCurl, s.middleCurl, s.ringCurl, s.pinkyCurl)
        val openCount = four.count { it <= config.fingerOpenCurlMax }
        val avg = (s.thumbCurl + s.indexCurl + s.middleCurl + s.ringCurl + s.pinkyCurl) / 5f
        return openCount >= 4 && avg <= config.avgOpenCurlMax
    }

    companion object {
        fun computeCurlFromJoints(wrist: Vec3, mcp: Vec3, tip: Vec3): Float {
            val dWristMcp = dist(wrist, mcp).coerceAtLeast(1e-4f)
            val dWristTip = dist(wrist, tip)
            val ratio = dWristTip / dWristMcp
            return ((1.95f - ratio) / (1.95f - 1.05f)).coerceIn(0f, 1f)
        }

        private fun dist(a: Vec3, b: Vec3): Float {
            val dx = a.x - b.x
            val dy = a.y - b.y
            val dz = a.z - b.z
            return sqrt(dx * dx + dy * dy + dz * dz)
        }
    }
}
