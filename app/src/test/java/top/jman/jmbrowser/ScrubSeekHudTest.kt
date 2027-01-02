package top.jman.jmbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v1.2.2：拖拽进度实时提示（进度条拖拽 HUD）专项测试。 */
class ScrubSeekHudTest {

    @Test
    fun deltaUsesClockFormatWithSign() {
        assertEquals("+01:25", ScrubSeekHud.formatDelta(85.0))
        assertEquals("-00:32", ScrubSeekHud.formatDelta(-32.0))
        assertEquals("+00:00", ScrubSeekHud.formatDelta(0.0))
        assertEquals("+00:00", ScrubSeekHud.formatDelta(-0.3))
        assertEquals("+1:02:03", ScrubSeekHud.formatDelta(3723.0))
        assertEquals("-1:00:00", ScrubSeekHud.formatDelta(-3600.0))
    }

    @Test
    fun titleShowsDirectionAndClockDelta() {
        assertEquals("⏩ 快进 +01:25", ScrubSeekHud.titleForDelta(85.0))
        assertEquals("⏪ 后退 -00:32", ScrubSeekHud.titleForDelta(-32.0))
        assertEquals("⏩ 快进 +00:00", ScrubSeekHud.titleForDelta(0.2))
    }

    @Test
    fun subtitleShowsTargetOverDurationIncludingHours() {
        assertEquals("14:32 / 48:10", ScrubSeekHud.subtitleForTarget(872.0, 2890.0))
        assertEquals("1:02:03 / 2:00:00", ScrubSeekHud.subtitleForTarget(3723.0, 7200.0))
        assertEquals("00:10", ScrubSeekHud.subtitleForTarget(10.0, 0.0))
        assertEquals("00:10", ScrubSeekHud.subtitleForTarget(10.0, Double.POSITIVE_INFINITY))
    }

    @Test
    fun progressFractionIsClampedAndNegativeWhenUnknown() {
        assertEquals(0.5f, ScrubSeekHud.progressFraction(50.0, 100.0), 1e-6f)
        assertEquals(1f, ScrubSeekHud.progressFraction(150.0, 100.0), 1e-6f)
        assertEquals(0f, ScrubSeekHud.progressFraction(-5.0, 100.0), 1e-6f)
        assertEquals(-1f, ScrubSeekHud.progressFraction(5.0, 0.0), 1e-6f)
        assertEquals(-1f, ScrubSeekHud.progressFraction(5.0, Double.NaN), 1e-6f)
    }

    @Test
    fun sanitizePreviewClampsTargetAndComputesDeltaFromStart() {
        val p = ScrubSeekHud.sanitizePreview(targetSec = 150.0, durationSec = 100.0, startSec = 20.0, deltaSec = null)
        assertNotNull(p)
        assertEquals(100.0, p!!.targetSec, 1e-9)
        assertEquals(80.0, p.deltaSec, 1e-9)
        assertEquals(100.0, p.durationSec, 1e-9)

        val back = ScrubSeekHud.sanitizePreview(-10.0, 100.0, 30.0, null)!!
        assertEquals(0.0, back.targetSec, 1e-9)
        assertEquals(-30.0, back.deltaSec, 1e-9)
    }

    @Test
    fun sanitizePreviewRejectsMalformedAndHandlesLiveStreams() {
        assertNull(ScrubSeekHud.sanitizePreview(null, 100.0, 0.0, null))
        assertNull(ScrubSeekHud.sanitizePreview(Double.NaN, 100.0, 0.0, null))
        val live = ScrubSeekHud.sanitizePreview(42.0, Double.POSITIVE_INFINITY, null, -3.0)!!
        assertEquals(0.0, live.durationSec, 1e-9)
        assertEquals(-3.0, live.deltaSec, 1e-9)
        val noStart = ScrubSeekHud.sanitizePreview(42.0, 100.0, Double.NaN, null)!!
        assertEquals(0.0, noStart.deltaSec, 1e-9)
    }

    @Test
    fun releaseHideDelayIsBetween450And600Ms() {
        assertTrue(ScrubSeekHud.RELEASE_HIDE_DELAY_MS in 450L..600L)
    }

    private fun projectFile(rel: String): File {
        val candidates = listOf(File(rel), File("app/$rel"), File("../app/$rel"))
        return candidates.firstOrNull { it.isFile } ?: error("missing $rel from " + File(".").absolutePath)
    }

    @Test
    fun contentScriptObservesProgressBarDragsPassivelyAndReportsLive() {
        val js = projectFile("src/main/assets/extensions/video-gestures/content.js").readText()
        for (needle in listOf(
            "\"pointerdown\", onScrubDown", "\"pointermove\", onScrubMove", "\"touchmove\", onScrubMove",
            "\"mousemove\", onScrubMove", "\"pointerup\"", "\"touchend\"", "\"pointercancel\"",
            "scrubPreview", "scrubEnd", "composedPath", ".ytp-progress-bar", ".bpx-player-progress",
            "[role='slider']", "input[type='range']", "capture: true, passive: true",
        )) {
            assertTrue("content.js missing $needle", js.contains(needle))
        }
        val scrubPart = js.substring(js.indexOf("v1.2.2: live drag-seek HUD"))
        assertFalse("scrub observer must not call preventDefault", scrubPart.contains("preventDefault("))
        assertFalse("scrub observer must not call stopPropagation", scrubPart.contains("stopPropagation("))
    }

    @Test
    fun versionsAreBumpedForV124() {
        val manifest = projectFile("src/main/assets/extensions/video-gestures/manifest.json").readText()
        assertTrue(manifest.contains("\"version\": \"1.2.4\""))
        val gradle = listOf(File("build.gradle.kts"), File("app/build.gradle.kts")).first { it.isFile }.readText()
        assertTrue(gradle.contains("versionName = \"1.2.4\""))
        assertTrue(gradle.contains("versionCode = 10"))
    }

    @Test
    fun nativeHudIsOverlayAboveGeckoAndHandlesScrubMessages() {
        val layout = projectFile("src/main/res/layout/activity_main.xml").readText()
        val geckoContainer = layout.indexOf("@+id/webContainer")
        val hud = layout.indexOf("@+id/videoGestureHud")
        assertTrue(geckoContainer in 0 until hud)
        val main = projectFile("src/main/java/top/jman/jmbrowser/MainActivity.kt").readText()
        assertTrue(main.contains("ScrubSeekHud.MSG_PREVIEW"))
        assertTrue(main.contains("handleScrubHudMessage"))
    }
    @Test
    fun homeAndAboutShowCurrentVersionWithoutStaleHardcodedVersion() {
        val home = projectFile("src/main/assets/home.html").readText()
        val main = projectFile("src/main/java/top/jman/jmbrowser/MainActivity.kt").readText()
        assertFalse("home.html still shows 1.2.1", home.contains("1.2.1"))
        assertFalse("home.html still shows 1.2.2", home.contains("1.2.2"))
        assertFalse("MainActivity.kt still shows 1.2.1", main.contains("1.2.1"))
        val gradle = listOf(File("build.gradle.kts"), File("app/build.gradle.kts")).first { it.isFile }.readText()
        val version = Regex("versionName\\s*=\\s*\"([^\"]+)\"").find(gradle)!!.groupValues[1]
        assertTrue(home.contains("Jman浏览器 $version ·"))
        val about = main.substring(main.indexOf("private fun showAbout()"))
            .substringBefore("private fun showVideoGesturesDialog()")
        assertTrue(about.contains("packageManager.getPackageInfo(packageName, 0).versionName"))
    }

    @Test
    fun liveSeekHudIsRenderedInsidePageAndRoutesIframes() {
        val main = projectFile("src/main/java/top/jman/jmbrowser/MainActivity.kt").readText()
        val js = projectFile("src/main/assets/extensions/video-gestures/content.js").readText()
        val manifest = projectFile("src/main/assets/extensions/video-gestures/manifest.json").readText()
        assertTrue(main.contains("showLiveSeekHud(tab, update.deltaSec"))
        assertTrue(main.contains(".put(\"cmd\", \"seekHud\")"))
        assertTrue(main.contains("port.sender?.isTopLevel"))
        assertTrue(js.contains("case \"seekHud\":"))
        assertTrue(js.contains("document.fullscreenElement"))
        assertTrue(js.contains("showPopover"))
        assertTrue(js.contains("\"pointer-events\": \"none\""))
        assertTrue(js.contains(".player-controls-progress-bar"))
        assertTrue(js.contains("kind: \"generic\""))
        assertTrue(manifest.contains("\"all_frames\": true"))
    }

    @Test
    fun videoDragSuppressesAccidentalContextMenusInPageAndNative() {
        val main = projectFile("src/main/java/top/jman/jmbrowser/MainActivity.kt").readText()
        val js = projectFile("src/main/assets/extensions/video-gestures/content.js").readText()
        assertTrue(js.contains("window.addEventListener(\"contextmenu\", guardContextMenu, true)"))
        val guard = js.substring(js.indexOf("function guardContextMenu(ev)"), js.indexOf("const guardOpts"))
        assertTrue(guard.contains("ev.preventDefault()"))
        assertTrue(guard.contains("ev.stopImmediatePropagation()"))
        assertTrue(guard.contains("guardPress.secondary"))
        val native = main.substring(main.indexOf("override fun onContextMenu"))
            .substringBefore("override fun onExternalResponse")
        assertTrue(native.indexOf("videoContextActive") in 0 until native.indexOf("val link = element.linkUri"))
    }

}
