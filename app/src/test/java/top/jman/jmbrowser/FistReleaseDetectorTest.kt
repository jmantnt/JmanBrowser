package top.jman.jmbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FistReleaseDetectorTest {

    private fun closedSample(t: Long, onVideo: Boolean = true) =
        FistReleaseDetector.HandCurlSample(
            timestampMs = t,
            thumbCurl = 0.70f,
            indexCurl = 0.88f,
            middleCurl = 0.90f,
            ringCurl = 0.85f,
            pinkyCurl = 0.82f,
            gazeOnVideo = onVideo,
        )

    private fun openSample(t: Long, onVideo: Boolean = true) =
        FistReleaseDetector.HandCurlSample(
            timestampMs = t,
            thumbCurl = 0.10f,
            indexCurl = 0.12f,
            middleCurl = 0.10f,
            ringCurl = 0.15f,
            pinkyCurl = 0.18f,
            gazeOnVideo = onVideo,
        )

    @Test
    fun fistCloseThenOpenWhileLookingAtVideoTriggersOnce() {
        val d = FistReleaseDetector()
        assertEquals(FistReleaseDetector.Event.NONE, d.update(closedSample(1000L)))
        assertEquals(FistReleaseDetector.State.CLOSING, d.state)
        assertEquals(FistReleaseDetector.Event.NONE, d.update(closedSample(1100L)))
        assertEquals(FistReleaseDetector.State.FIST_CLOSED, d.state)
        assertEquals(FistReleaseDetector.Event.FIST_RELEASE_TOGGLE, d.update(openSample(1350L)))
        assertEquals(FistReleaseDetector.State.COOLDOWN, d.state)
        // Immediate repeat during cooldown must not trigger.
        assertEquals(FistReleaseDetector.Event.NONE, d.update(closedSample(1500L)))
        assertEquals(FistReleaseDetector.Event.NONE, d.update(openSample(1700L)))
    }

    @Test
    fun gazeNotOnVideoDoesNotTrigger() {
        val d = FistReleaseDetector()
        assertEquals(FistReleaseDetector.Event.NONE, d.update(closedSample(1000L, onVideo = false)))
        assertEquals(FistReleaseDetector.Event.NONE, d.update(closedSample(1120L, onVideo = false)))
        assertEquals(FistReleaseDetector.Event.NONE, d.update(openSample(1350L, onVideo = false)))
        assertEquals(FistReleaseDetector.State.IDLE, d.state)
    }

    @Test
    fun fistHeldTooLongExpiresWithoutTrigger() {
        val d = FistReleaseDetector()
        d.update(closedSample(1000L))
        d.update(closedSample(1100L))
        assertEquals(FistReleaseDetector.State.FIST_CLOSED, d.state)
        assertEquals(FistReleaseDetector.Event.NONE, d.update(openSample(3000L)))
        assertEquals(FistReleaseDetector.State.IDLE, d.state)
    }

    @Test
    fun cooldownAllowsSecondTriggerAfterWindow() {
        val d = FistReleaseDetector()
        d.update(closedSample(1000L))
        d.update(closedSample(1100L))
        assertEquals(FistReleaseDetector.Event.FIST_RELEASE_TOGGLE, d.update(openSample(1300L)))
        // After 900ms cooldown (>= 2200ms)
        d.update(closedSample(2300L))
        d.update(closedSample(2400L))
        assertEquals(FistReleaseDetector.Event.FIST_RELEASE_TOGGLE, d.update(openSample(2600L)))
    }

    @Test
    fun computeCurlFromJointsDistinguishesExtendedAndCurled() {
        val wrist = FistReleaseDetector.Vec3(0f, 0f, 0f)
        val mcp = FistReleaseDetector.Vec3(0f, 0.08f, 0f)
        val extendedTip = FistReleaseDetector.Vec3(0f, 0.16f, 0f)
        val curledTip = FistReleaseDetector.Vec3(0f, 0.085f, 0.01f)
        val extCurl = FistReleaseDetector.computeCurlFromJoints(wrist, mcp, extendedTip)
        val closedCurl = FistReleaseDetector.computeCurlFromJoints(wrist, mcp, curledTip)
        assertTrue(extCurl < 0.15f)
        assertTrue(closedCurl > 0.85f)
    }
}
