package top.jman.jmbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoGestureStateMachineTest {

    private fun activeBounds(currentSec: Double = 100.0, durationSec: Double = 600.0) =
        VideoGestureStateMachine.VideoBounds(
            left = 0.1f,
            top = 0.1f,
            right = 0.9f,
            bottom = 0.8f,
            currentTimeSec = currentSec,
            durationSec = durationSec,
            hasActiveVideo = true,
        )

    @Test
    fun outsideVideoPassesThroughUntouched() {
        val sm = VideoGestureStateMachine()
        sm.updateBounds(activeBounds())
        val down = sm.onDown(20f, 950f, 1000L, 1000, 1000, 0.5f)
        assertEquals(VideoGestureStateMachine.DownDecision.OUTSIDE_VIDEO, down)
        assertEquals(VideoGestureStateMachine.MoveUpdate.None, sm.onMove(300f, 950f, 2f))
        assertEquals(VideoGestureStateMachine.UpResult.None, sm.onUp(300f, 950f, 1100L, 2f))
    }

    @Test
    fun shortTapInsideVideoPassesThrough() {
        val sm = VideoGestureStateMachine()
        sm.updateBounds(activeBounds())
        assertEquals(
            VideoGestureStateMachine.DownDecision.CANDIDATE,
            sm.onDown(500f, 400f, 1000L, 1000, 1000, 0.5f)
        )
        assertEquals(VideoGestureStateMachine.MoveUpdate.None, sm.onMove(510f, 404f, 2f))
        assertEquals(VideoGestureStateMachine.UpResult.PassThroughTap, sm.onUp(510f, 404f, 1080L, 2f))
    }

    @Test
    fun doublePinchInsideVideoTriggersFullscreen() {
        val sm = VideoGestureStateMachine()
        sm.updateBounds(activeBounds())
        sm.onDown(500f, 400f, 1000L, 1000, 1000, 0.5f)
        assertEquals(VideoGestureStateMachine.UpResult.PassThroughTap, sm.onUp(500f, 400f, 1060L, 2f))

        sm.onDown(508f, 405f, 1200L, 1000, 1000, 0.5f)
        assertEquals(
            VideoGestureStateMachine.UpResult.DoublePinchFullscreen,
            sm.onUp(508f, 405f, 1260L, 2f)
        )
    }

    private fun twoTaps(intervalMs: Long, dxDp: Float): VideoGestureStateMachine.UpResult {
        val sm = VideoGestureStateMachine()
        sm.updateBounds(activeBounds())
        sm.onDown(400f, 400f, 1000L, 1000, 1000, 0.5f)
        assertEquals(VideoGestureStateMachine.UpResult.PassThroughTap, sm.onUp(400f, 400f, 1060L, 2f))
        val x = 400f + dxDp * 2f
        val up2 = 1060L + intervalMs
        sm.onDown(x, 400f, up2 - 40L, 1000, 1000, 0.5f)
        return sm.onUp(x, 400f, up2, 2f)
    }

    @Test
    fun relaxedDoublePinchAcceptsSlowerTapsAndEyeGazeJitter() {
        assertEquals(VideoGestureStateMachine.UpResult.DoublePinchFullscreen, twoTaps(500L, 60f))
        assertEquals(VideoGestureStateMachine.UpResult.DoublePinchFullscreen, twoTaps(580L, 72f))
    }

    @Test
    fun doublePinchBeyondRelaxedLimitsPassesThrough() {
        assertEquals(VideoGestureStateMachine.UpResult.PassThroughTap, twoTaps(581L, 10f))
        assertEquals(VideoGestureStateMachine.UpResult.PassThroughTap, twoTaps(300L, 73f))
    }

    @Test
    fun doublePinchFullscreenWorksAgainToExitFullscreen() {
        val sm = VideoGestureStateMachine()
        sm.updateBounds(activeBounds().copy(isFullscreen = true))
        for (start in listOf(1000L, 3000L)) {
            sm.onDown(500f, 400f, start, 1000, 1000, 0.5f)
            assertEquals(VideoGestureStateMachine.UpResult.PassThroughTap, sm.onUp(500f, 400f, start + 50L, 2f))
            sm.onDown(560f, 420f, start + 400L, 1000, 1000, 0.5f)
            assertEquals(
                VideoGestureStateMachine.UpResult.DoublePinchFullscreen,
                sm.onUp(560f, 420f, start + 450L, 2f)
            )
        }
    }

    @Test
    fun horizontalDragRightSeeksForwardAndClamps() {
        val sm = VideoGestureStateMachine()
        sm.updateBounds(activeBounds(currentSec = 590.0, durationSec = 600.0))
        sm.onDown(400f, 400f, 1000L, 1000, 1000, 0.5f)
        val move = sm.onMove(580f, 406f, 2f)
        assertTrue(move is VideoGestureStateMachine.MoveUpdate.SeekPreview)
        val seek = move as VideoGestureStateMachine.MoveUpdate.SeekPreview
        assertTrue(seek.deltaSec > 0.0)
        assertTrue(seek.targetSec <= 600.0)
        assertTrue(seek.justLocked)

        val move2 = sm.onMove(700f, 406f, 2f) as VideoGestureStateMachine.MoveUpdate.SeekPreview
        assertEquals(600.0, move2.targetSec, 1e-3)
        val up = sm.onUp(700f, 406f, 1300L, 2f)
        assertTrue(up is VideoGestureStateMachine.UpResult.CommitSeek)
        assertEquals(600.0, (up as VideoGestureStateMachine.UpResult.CommitSeek).targetSec, 1e-3)
    }

    @Test
    fun horizontalDragLeftSeeksBackwardAndClampsAtZero() {
        val sm = VideoGestureStateMachine()
        sm.updateBounds(activeBounds(currentSec = 5.0, durationSec = 600.0))
        sm.onDown(600f, 400f, 1000L, 1000, 1000, 0.5f)
        val move = sm.onMove(400f, 405f, 2f) as VideoGestureStateMachine.MoveUpdate.SeekPreview
        assertTrue(move.deltaSec < 0.0)
        assertEquals(0.0, move.targetSec, 1e-3)
    }

    @Test
    fun verticalDragUpIncreasesVolumeAndDownDecreasesVolume() {
        val sm = VideoGestureStateMachine()
        sm.updateBounds(activeBounds())
        sm.onDown(500f, 500f, 1000L, 1000, 1000, 0.5f)

        val upMove = sm.onMove(504f, 340f, 2f) as VideoGestureStateMachine.MoveUpdate.VolumePreview
        assertTrue(upMove.increasing)
        assertTrue(upMove.volumeFraction > 0.5f)

        val downMove = sm.onMove(504f, 700f, 2f) as VideoGestureStateMachine.MoveUpdate.VolumePreview
        assertFalse(downMove.increasing)
        assertTrue(downMove.volumeFraction < 0.5f)

        val commit = sm.onUp(504f, 700f, 1400L, 2f) as VideoGestureStateMachine.UpResult.CommitVolume
        assertEquals(downMove.volumePercent, commit.volumePercent)
    }

    @Test
    fun disabledStateMachineNeverIntercepts() {
        val sm = VideoGestureStateMachine()
        sm.enabled = false
        sm.updateBounds(activeBounds())
        assertEquals(
            VideoGestureStateMachine.DownDecision.OUTSIDE_VIDEO,
            sm.onDown(500f, 400f, 1000L, 1000, 1000, 0.5f)
        )
    }

    @Test
    fun formatTimestampFormatsMinutesAndHours() {
        assertEquals("00:05", VideoGestureStateMachine.formatTimestamp(5.0))
        assertEquals("12:34", VideoGestureStateMachine.formatTimestamp(754.0))
        assertEquals("1:05:09", VideoGestureStateMachine.formatTimestamp(3909.0))
    }
}
