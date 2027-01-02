package top.jman.jmbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v1.2.4：默认导航页、默认书签与搜索引擎仅使用国内网站。 */
class DomesticDefaultsTest {

    private fun projectFile(relative: String): File =
        listOf(File(relative), File("app/$relative"), File("../app/$relative")).first { it.isFile }

    private val foreign = listOf(
        "youtube", "google", "duckduckgo", "wikipedia", "github", "addons.mozilla", "bing", "必应", "twitter", "reddit", "netflix"
    )

    @Test
    fun homePageListsOnlyDomesticSites() {
        val home = projectFile("src/main/assets/home.html").readText()
        val hrefs = Regex("href=\"([^\"]+)\"").findAll(home).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf(
                "https://www.bilibili.com/",
                "https://v.qq.com/",
                "https://www.iqiyi.com/",
                "https://www.youku.com/",
                "https://www.mgtv.com/",
                "https://www.douyin.com/",
                "https://www.baidu.com/",
                "https://www.zhihu.com/",
            ),
            hrefs,
        )
        for (name in listOf("哔哩哔哩", "腾讯视频", "爱奇艺", "优酷", "芒果TV", "抖音", "百度", "知乎")) {
            assertTrue("home.html missing $name", home.contains(">$name</a>"))
        }
        val lower = home.lowercase()
        for (word in foreign) assertFalse("home.html contains $word", lower.contains(word.lowercase()))
        assertTrue(home.contains("Jman浏览器 1.2.4 ·"))
    }

    @Test
    fun searchEnginesAreDomesticAndDefaultToBaidu() {
        val main = projectFile("src/main/java/top/jman/jmbrowser/MainActivity.kt").readText()
        assertTrue(main.contains("private var searchEngine = \"baidu\""))
        assertTrue(main.contains("prefs.getString(\"search\", \"baidu\")"))
        assertTrue(main.contains("val keys = arrayOf(\"baidu\", \"sogou\", \"so360\")"))
        assertTrue(main.contains("https://www.baidu.com/s?wd=${"$"}q"))
        assertTrue(main.contains("https://www.sogou.com/web?query=${"$"}q"))
        assertTrue(main.contains("https://www.so.com/s?q=${"$"}q"))
        val lower = main.lowercase()
        for (word in listOf("duckduckgo.com", "google.com/search", "bing.com", "duckduckgo\" ->", "\"bing\"")) {
            assertFalse("MainActivity.kt contains $word", lower.contains(word.lowercase()))
        }
    }

    @Test
    fun defaultBookmarksAreDomestic() {
        val main = projectFile("src/main/java/top/jman/jmbrowser/MainActivity.kt").readText()
        val defaults = main.substring(main.indexOf("if (!f.exists()) {")).substringBefore("saveBookmarks()")
        for (url in listOf("https://www.bilibili.com/", "https://v.qq.com/", "https://www.iqiyi.com/", "https://www.youku.com/")) {
            assertTrue("default bookmarks missing $url", defaults.contains(url))
        }
        val lower = defaults.lowercase()
        for (word in foreign) assertFalse("default bookmarks contain $word", lower.contains(word.lowercase()))
    }

    @Test
    fun extensionManagerDoesNotShowForeignSiteNames() {
        val mgr = projectFile("src/main/java/top/jman/jmbrowser/ExtensionUpdateManager.kt").readText()
        val manifest = projectFile("src/main/assets/extensions/youtube-scroll/manifest.json").readText()
        assertTrue(mgr.contains("\"播放器菜单滚动\""))
        assertFalse(mgr.contains("\"YouTube 菜单滚动\""))
        assertFalse(manifest.lowercase().contains("youtube 菜单"))
        val main = projectFile("src/main/java/top/jman/jmbrowser/MainActivity.kt").readText()
        assertFalse(main.contains("网页广告和 YouTube 广告"))
    }
}
