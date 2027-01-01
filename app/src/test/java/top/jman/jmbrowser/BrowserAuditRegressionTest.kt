package top.jman.jmbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** v1.2.1 审查修复专项回归测试。 */
class BrowserAuditRegressionTest {

    // ---- B4: 外部 Intent URL 校验与 intent: 净化 ----

    @Test
    fun externalIntentUrlAllowsOnlyHttpAndHttps() {
        assertTrue(BrowserSecurityHelper.isAllowedExternalIntentUrl("https://example.com/path?a=1"))
        assertTrue(BrowserSecurityHelper.isAllowedExternalIntentUrl("HTTP://example.com"))
        assertFalse(BrowserSecurityHelper.isAllowedExternalIntentUrl(null))
        assertFalse(BrowserSecurityHelper.isAllowedExternalIntentUrl(""))
        assertFalse(BrowserSecurityHelper.isAllowedExternalIntentUrl("https://"))
        assertFalse(BrowserSecurityHelper.isAllowedExternalIntentUrl("javascript:alert(1)"))
        assertFalse(BrowserSecurityHelper.isAllowedExternalIntentUrl("file:///etc/passwd"))
        assertFalse(BrowserSecurityHelper.isAllowedExternalIntentUrl("content://com.example/secret"))
        assertFalse(BrowserSecurityHelper.isAllowedExternalIntentUrl("about:config"))
        assertFalse(BrowserSecurityHelper.isAllowedExternalIntentUrl("resource://android/assets/home.html"))
    }

    @Test
    fun inspectIntentUriDetectsUnsafePartsAndExtractsSafeFallback() {
        val uri = "intent://video/123#Intent;scheme=bilibili;package=tv.danmaku.bili;component=tv.danmaku.bili/.Main;S.browser_fallback_url=https%3A%2F%2Fwww.bilibili.com%2Fvideo%2F123;end"
        val info = BrowserSecurityHelper.inspectIntentUriString(uri)
        assertEquals("bilibili", info.scheme)
        assertEquals("tv.danmaku.bili", info.targetPackage)
        assertEquals("https://www.bilibili.com/video/123", info.fallbackHttpUrl)
        assertTrue(info.hasUnsafeComponentOrSelector)
        assertFalse(info.hasUnsafeDataScheme)
    }

    @Test
    fun inspectIntentUriRejectsUnsafeFallbackAndFileScheme() {
        val badFallback = "intent://open#Intent;scheme=demo;S.browser_fallback_url=javascript%3Aalert(1);end"
        assertNull(BrowserSecurityHelper.inspectIntentUriString(badFallback).fallbackHttpUrl)

        val fileIntent = "intent:///sdcard/a.txt#Intent;scheme=file;end"
        assertTrue(BrowserSecurityHelper.inspectIntentUriString(fileIntent).hasUnsafeDataScheme)

        val contentScheme = "content://media/external/file/1"
        assertTrue(BrowserSecurityHelper.inspectIntentUriString(contentScheme).hasUnsafeDataScheme)
    }

    @Test
    fun describeExternalTargetPrefersAppLabelThenPackageThenScheme() {
        assertEquals("外部应用「哔哩哔哩」", BrowserSecurityHelper.describeExternalTarget("bilibili", "tv.danmaku.bili", "哔哩哔哩"))
        assertEquals("外部应用（tv.danmaku.bili）", BrowserSecurityHelper.describeExternalTarget("bilibili", "tv.danmaku.bili", null))
        assertEquals("外部链接（mailto://）", BrowserSecurityHelper.describeExternalTarget("mailto", null, null))
    }

    // ---- C10: 网页弹窗域名提取 ----

    @Test
    fun extractHostForPromptFormatsOriginSafely() {
        assertEquals("www.example.com", BrowserSecurityHelper.extractHostForPrompt("https://www.example.com/a/b"))
        assertEquals("192.0.2.10:8096", BrowserSecurityHelper.extractHostForPrompt("http://192.0.2.10:8096/web"))
        assertEquals("当前网页", BrowserSecurityHelper.extractHostForPrompt(MainActivity.HOME_URL))
        assertEquals("当前网页", BrowserSecurityHelper.extractHostForPrompt("about:blank"))
        assertEquals("当前网页", BrowserSecurityHelper.extractHostForPrompt(null))
    }

    // ---- C6: 内置扩展统一版本比较与刷新判定 ----

    @Test
    fun shouldRefreshBuiltInTriggersOnlyWhenBundledIsNewer() {
        assertTrue(ExtensionStartupPolicy.shouldRefreshBuiltIn("1.1.3", "1.1.2"))
        assertTrue(ExtensionStartupPolicy.shouldRefreshBuiltIn("1.65.0", "1.64.0"))
        assertFalse(ExtensionStartupPolicy.shouldRefreshBuiltIn("1.1.3", "1.1.3"))
        assertFalse(ExtensionStartupPolicy.shouldRefreshBuiltIn("1.1.2", "1.1.3"))
        assertFalse(ExtensionStartupPolicy.shouldRefreshBuiltIn("1.1.3", null))
    }

    // ---- D5: VideoGestureStateMachine.onCancel() 清除 lastTapTimeMs ----

    @Test
    fun cancelClearsLastTapTimeSoSubsequentTapIsNotDoublePinch() {
        val sm = VideoGestureStateMachine()
        sm.enabled = true
        sm.doublePinchFullscreenEnabled = true
        sm.updateBounds(VideoGestureStateMachine.VideoBounds(0f, 0f, 1f, 1f, 10.0, 100.0, false, false, false, true))

        assertEquals(VideoGestureStateMachine.DownDecision.CANDIDATE, sm.onDown(200f, 200f, 1000L, 1000, 1000, 0.5f))
        assertEquals(VideoGestureStateMachine.UpResult.PassThroughTap, sm.onUp(200f, 200f, 1050L, 1f))

        // Cancel (e.g. tab switch / blur) must clear lastTapTimeMs
        sm.onCancel()

        assertEquals(VideoGestureStateMachine.DownDecision.CANDIDATE, sm.onDown(200f, 200f, 1200L, 1000, 1000, 0.5f))
        assertEquals(VideoGestureStateMachine.UpResult.PassThroughTap, sm.onUp(200f, 200f, 1240L, 1f))
    }

    // ---- D11: 本地 .xpi 清单权限解析 ----

    @Test
    fun xpiManifestExtractsPermissionsAndHostPermissionsForConfirmation() {
        val json = """
            {
              "manifest_version": 3,
              "name": "Demo Ext",
              "version": "2.0.1",
              "browser_specific_settings": { "gecko": { "id": "demo@example.com" } },
              "permissions": ["tabs", "storage", "tabs"],
              "host_permissions": ["https://example.com/*"]
            }
        """.trimIndent()
        val m = XpiInspector.parseManifest(json)
        assertNotNull(m)
        assertEquals("demo@example.com", m!!.id)
        assertEquals("Demo Ext", m.name)
        assertEquals("2.0.1", m.version)
        assertEquals(listOf("tabs", "storage", "https://example.com/*"), m.permissions)
    }

    // ---- C14: 书签导入 10 MB 大小上限 ----

    @Test
    fun bookmarkImportEnforcesSizeLimit() {
        assertTrue(BrowserSecurityHelper.isBookmarkSizeAllowed(0))
        assertTrue(BrowserSecurityHelper.isBookmarkSizeAllowed(BrowserSecurityHelper.MAX_BOOKMARK_IMPORT_BYTES))
        assertFalse(BrowserSecurityHelper.isBookmarkSizeAllowed(BrowserSecurityHelper.MAX_BOOKMARK_IMPORT_BYTES + 1))

        val small = "hello bookmarks".toByteArray(Charsets.UTF_8)
        assertEquals("hello bookmarks", BrowserSecurityHelper.readLimitedUtf8(ByteArrayInputStream(small), 100))
        assertNull(BrowserSecurityHelper.readLimitedUtf8(ByteArrayInputStream(small), 5))
    }

    // ---- C12: 回退下载异常 HTML 检测 ----

    @Test
    fun unexpectedHtmlDownloadDetectionWorks() {
        assertTrue(BrowserSecurityHelper.isUnexpectedHtmlDownload("application/vnd.android.package-archive", "application/octet-stream", "app.apk", "text/html; charset=utf-8"))
        assertTrue(BrowserSecurityHelper.isUnexpectedHtmlDownload("application/pdf", null, "doc.pdf", "text/html"))
        assertFalse(BrowserSecurityHelper.isUnexpectedHtmlDownload("text/html", "text/html", "page.html", "text/html"))
        assertFalse(BrowserSecurityHelper.isUnexpectedHtmlDownload("application/octet-stream", null, "saved.htm", "text/html"))
        assertFalse(BrowserSecurityHelper.isUnexpectedHtmlDownload("application/pdf", "application/pdf", "doc.pdf", "application/pdf"))
    }
}
