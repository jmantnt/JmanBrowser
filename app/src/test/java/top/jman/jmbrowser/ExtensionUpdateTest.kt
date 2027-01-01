package top.jman.jmbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExtensionVersionComparatorTest {
    private fun cmp(a: String, b: String) = ExtensionVersionComparator.compare(a, b).let { if (it < 0) -1 else if (it > 0) 1 else 0 }

    @Test fun semanticVersions() {
        assertEquals(-1, cmp("1.62.0", "1.62.1"))
        assertEquals(1, cmp("1.62.1", "1.62.0"))
        assertEquals(0, cmp("1.62.0", "1.62.0"))
        assertEquals(-1, cmp("1.9.0", "1.10.0"))
        assertEquals(1, cmp("2.0", "1.99.99"))
    }

    @Test fun missingPartsAreZero() {
        assertEquals(0, cmp("1.62", "1.62.0"))
        assertEquals(0, cmp("1", "1.0.0"))
        assertEquals(1, cmp("1.62.0.1", "1.62.0"))
        assertEquals(-1, cmp("1.62.0", "1.62.0.1"))
    }

    @Test fun preReleaseSuffixes() {
        assertEquals(-1, cmp("1.62.1b1", "1.62.1"))
        assertEquals(-1, cmp("1.0pre", "1.0"))
        assertEquals(-1, cmp("1.0a", "1.0b"))
        assertEquals(-1, cmp("1.0pre", "1.0pre1"))
        assertEquals(1, cmp("1.0", "1.0rc2"))
        // "+" 等价于下一个版本的 pre
        assertEquals(0, cmp("1.0+", "1.1pre"))
    }

    @Test fun starIsInfinity() {
        assertEquals(1, cmp("*", "999.0"))
    }

    @Test fun downgradeIsNotNewer() {
        assertFalse(ExtensionVersionComparator.isNewer("1.78.2", "1.78.2"))
        assertFalse(ExtensionVersionComparator.isNewer("1.78.1", "1.78.2"))
        assertFalse(ExtensionVersionComparator.isNewer("1.78.2pre", "1.78.2"))
        assertTrue(ExtensionVersionComparator.isNewer("1.78.3", "1.78.2"))
        assertTrue(ExtensionVersionComparator.isNewer("1.78.2.1", "1.78.2"))
        assertFalse(ExtensionVersionComparator.isNewer(null, "1.0"))
    }
}

class SimpleJsonTest {
    @Test fun parsesNestedObjects() {
        val o = SimpleJson.obj(SimpleJson.parse("""{"a":{"b":[1,2.5,"x\u4e2d",true,null]},"n":-12}"""))!!
        val a = SimpleJson.obj(o["a"])!!
        val list = a["b"] as List<*>
        assertEquals("x中", list[2])
        assertEquals(-12L, SimpleJson.long(o, "n"))
    }

    @Test(expected = SimpleJson.ParseException::class)
    fun rejectsTrailingGarbage() {
        SimpleJson.parse("""{"a":1} x""")
    }

    @Test(expected = SimpleJson.ParseException::class)
    fun rejectsUnterminated() {
        SimpleJson.parse("""{"a":""")
    }
}

class AmoMetadataParserTest {
    private val guid = "uBlock0@raymondhill.net"

    private fun payload(
        id: String = guid,
        url: String = "https://addons.mozilla.org/firefox/downloads/file/1/ubo.xpi",
        hash: String? = "sha256:" + "a".repeat(64),
        size: Long = 1234,
        androidMin: String = "128.0",
        androidMax: String = "*",
    ): String {
        val hashField = if (hash == null) "" else "\"hash\": \"$hash\","
        return """
        {"guid":"$id","slug":"ublock-origin","current_version":{"version":"1.79.0",
          "file":{"id":1,$hashField"size":$size,"status":"public","url":"$url"},
          "compatibility":{"firefox":{"min":"128.0","max":"*"},"android":{"min":"$androidMin","max":"$androidMax"}}}}
        """.trimIndent()
    }

    @Test fun parsesValidPayload() {
        val r = AmoMetadataParser.parse(payload(), guid)
        assertTrue(r is AmoMetadataParser.Result.Ok)
        val info = (r as AmoMetadataParser.Result.Ok).info
        assertEquals("1.79.0", info.version)
        assertEquals("a".repeat(64), info.sha256)
        assertEquals(1234L, info.size)
        assertEquals("128.0", info.androidMin)
        assertTrue(AmoMetadataParser.isCompatible(info, "153.0"))
    }

    @Test fun parsesRealShapeWithExtraFields() {
        val body = """{"id":1,"guid":"$guid","current_version":{"id":2,"version":"1.78.2","file":{"id":3,"hash":"sha256:8e2ab7a53250b3543318fe5bf98c5017333296b5d24d6070add67142818d10fe","size":4650809,"url":"https://addons.mozilla.org/firefox/downloads/file/5456990/ublock_origin-1.78.2.xpi","permissions":["tabs","<all_urls>"]},"compatibility":{"android":{"min":"128.0","max":"*"}}}}"""
        val r = AmoMetadataParser.parse(body, guid)
        assertTrue(r is AmoMetadataParser.Result.Ok)
    }

    @Test fun rejectsMissingHash() {
        assertTrue(AmoMetadataParser.parse(payload(hash = null), guid) is AmoMetadataParser.Result.Error)
        assertTrue(AmoMetadataParser.parse(payload(hash = "sha512:" + "a".repeat(64)), guid) is AmoMetadataParser.Result.Error)
        assertTrue(AmoMetadataParser.parse(payload(hash = "sha256:xyz"), guid) is AmoMetadataParser.Result.Error)
    }

    @Test fun rejectsNonHttpsDownloadUrl() {
        assertTrue(AmoMetadataParser.parse(payload(url = "http://addons.mozilla.org/x.xpi"), guid) is AmoMetadataParser.Result.Error)
        assertTrue(AmoMetadataParser.parse(payload(url = "file:///sdcard/x.xpi"), guid) is AmoMetadataParser.Result.Error)
    }

    @Test fun rejectsGuidMismatch() {
        assertTrue(AmoMetadataParser.parse(payload(id = "other@example"), guid) is AmoMetadataParser.Result.Error)
    }

    @Test fun rejectsMalformedJson() {
        assertTrue(AmoMetadataParser.parse("{not json", guid) is AmoMetadataParser.Result.Error)
        assertTrue(AmoMetadataParser.parse("", guid) is AmoMetadataParser.Result.Error)
        assertTrue(AmoMetadataParser.parse("[]", guid) is AmoMetadataParser.Result.Error)
        assertTrue(AmoMetadataParser.parse("""{"guid":"$guid"}""", guid) is AmoMetadataParser.Result.Error)
    }

    @Test fun rejectsOversizedFile() {
        assertTrue(AmoMetadataParser.parse(payload(size = 51L * 1024 * 1024), guid) is AmoMetadataParser.Result.Error)
    }

    @Test fun compatibilityRange() {
        val tooNew = (AmoMetadataParser.parse(payload(androidMin = "160.0"), guid) as AmoMetadataParser.Result.Ok).info
        assertFalse(AmoMetadataParser.isCompatible(tooNew, "153.0"))
        val tooOld = (AmoMetadataParser.parse(payload(androidMax = "140.0"), guid) as AmoMetadataParser.Result.Ok).info
        assertFalse(AmoMetadataParser.isCompatible(tooOld, "153.0"))
    }

    @Test fun metadataUrlEncodesId() {
        assertEquals("https://addons.mozilla.org/api/v5/addons/addon/ublock-origin/", AmoMetadataParser.metadataUrl("ublock-origin"))
        assertTrue(AmoMetadataParser.metadataUrl("{5efceaa7-f3a2-4e59-a54b-85319448e305}").startsWith("https://"))
    }
}

class ExtensionDownloadPolicyTest {
    @Test fun httpsOnly() {
        assertTrue(ExtensionDownloadPolicy.isHttpsUrl("https://addons.mozilla.org/a.xpi"))
        assertTrue(ExtensionDownloadPolicy.isHttpsUrl("HTTPS://addons.mozilla.org/a.xpi"))
        assertFalse(ExtensionDownloadPolicy.isHttpsUrl("http://addons.mozilla.org/a.xpi"))
        assertFalse(ExtensionDownloadPolicy.isHttpsUrl("file:///tmp/a.xpi"))
        assertFalse(ExtensionDownloadPolicy.isHttpsUrl("ftp://example.com/a.xpi"))
        assertFalse(ExtensionDownloadPolicy.isHttpsUrl("javascript:alert(1)"))
        assertFalse(ExtensionDownloadPolicy.isHttpsUrl("https://user@example.com/a.xpi"))
        assertFalse(ExtensionDownloadPolicy.isHttpsUrl(null))
        assertFalse(ExtensionDownloadPolicy.isHttpsUrl(""))
    }

    @Test fun acceptsHttpsRedirect() {
        val r = ExtensionDownloadPolicy.checkRedirect("https://addons.mozilla.org/firefox/downloads/latest/ublock-origin/", "https://addons.mozilla.org/firefox/downloads/file/1/a.xpi", 0)
        assertTrue(r is ExtensionDownloadPolicy.RedirectCheck.Next)
        val rel = ExtensionDownloadPolicy.checkRedirect("https://addons.mozilla.org/a/b", "/firefox/c.xpi", 0)
        assertEquals("https://addons.mozilla.org/firefox/c.xpi", (rel as ExtensionDownloadPolicy.RedirectCheck.Next).url)
    }

    @Test fun rejectsInsecureRedirects() {
        assertTrue(ExtensionDownloadPolicy.checkRedirect("https://a.example/x", "http://a.example/y", 0) is ExtensionDownloadPolicy.RedirectCheck.Reject)
        assertTrue(ExtensionDownloadPolicy.checkRedirect("https://a.example/x", "file:///etc/hosts", 0) is ExtensionDownloadPolicy.RedirectCheck.Reject)
        assertTrue(ExtensionDownloadPolicy.checkRedirect("https://a.example/x", null, 0) is ExtensionDownloadPolicy.RedirectCheck.Reject)
        assertTrue(ExtensionDownloadPolicy.checkRedirect("https://a.example/x", "//evil.example/y", 0) is ExtensionDownloadPolicy.RedirectCheck.Reject ||
            (ExtensionDownloadPolicy.checkRedirect("https://a.example/x", "//evil.example/y", 0) as? ExtensionDownloadPolicy.RedirectCheck.Next)?.url?.startsWith("https://") == true)
    }

    @Test fun limitsRedirectCount() {
        assertTrue(ExtensionDownloadPolicy.checkRedirect("https://a.example/x", "https://a.example/y", 4) is ExtensionDownloadPolicy.RedirectCheck.Next)
        assertTrue(ExtensionDownloadPolicy.checkRedirect("https://a.example/x", "https://a.example/y", 5) is ExtensionDownloadPolicy.RedirectCheck.Reject)
    }
}

class XpiInspectorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun zip(name: String, entries: Map<String, String>): File {
        val f = tmp.newFile(name)
        ZipOutputStream(f.outputStream()).use { z ->
            for ((n, content) in entries) {
                z.putNextEntry(ZipEntry(n))
                z.write(content.toByteArray())
                z.closeEntry()
            }
        }
        return f
    }

    private val manifestBss = """{"manifest_version":2,"name":"Demo","version":"1.2.3","browser_specific_settings":{"gecko":{"id":"demo@example"}}}"""
    private val manifestApps = """{"manifest_version":2,"name":"Legacy","version":"0.1","applications":{"gecko":{"id":"legacy@example"}}}"""

    @Test fun sha256MatchAndMismatch() {
        val f = tmp.newFile("a.bin")
        f.writeText("abc")
        // SHA-256("abc")
        val abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(abc, XpiInspector.sha256Hex(f))
        assertTrue(XpiInspector.sha256Matches(f, abc))
        assertTrue(XpiInspector.sha256Matches(f, "sha256:" + abc.uppercase()))
        assertFalse(XpiInspector.sha256Matches(f, "b".repeat(64)))
        assertFalse(XpiInspector.sha256Matches(f, "not-a-hash"))
    }

    @Test fun readsManifestIdFromBothLocations() {
        val a = XpiInspector.inspect(zip("a.xpi", mapOf("manifest.json" to manifestBss, "bg.js" to "")))
        assertTrue(a is XpiInspector.InspectResult.Ok)
        val ma = (a as XpiInspector.InspectResult.Ok).manifest
        assertEquals("demo@example", ma.id)
        assertEquals("1.2.3", ma.version)
        assertTrue(XpiInspector.idMatches(ma, "demo@example"))

        val b = XpiInspector.inspect(zip("b.xpi", mapOf("manifest.json" to manifestApps)))
        assertEquals("legacy@example", (b as XpiInspector.InspectResult.Ok).manifest.id)
    }

    @Test fun rejectsMismatchedId() {
        val r = XpiInspector.inspect(zip("c.xpi", mapOf("manifest.json" to manifestBss))) as XpiInspector.InspectResult.Ok
        assertFalse(XpiInspector.idMatches(r.manifest, "uBlock0@raymondhill.net"))
        val noId = XpiInspector.parseManifest("""{"name":"x","version":"1"}""")!!
        assertNull(noId.id)
        assertFalse(XpiInspector.idMatches(noId, "x"))
    }

    @Test fun rejectsNonZipAndMissingManifest() {
        val junk = tmp.newFile("junk.xpi")
        junk.writeText("<html>error</html>")
        assertTrue(XpiInspector.inspect(junk) is XpiInspector.InspectResult.Error)
        assertTrue(XpiInspector.inspect(zip("nomanifest.xpi", mapOf("readme.txt" to "x"))) is XpiInspector.InspectResult.Error)
        assertTrue(XpiInspector.inspect(zip("badmanifest.xpi", mapOf("manifest.json" to "{oops"))) is XpiInspector.InspectResult.Error)
    }

    @Test fun rejectsZipSlip() {
        assertFalse(XpiInspector.isSafeEntryName("../evil.js"))
        assertFalse(XpiInspector.isSafeEntryName("a/../../evil.js"))
        assertFalse(XpiInspector.isSafeEntryName("/abs/path.js"))
        assertFalse(XpiInspector.isSafeEntryName("..\\evil.js"))
        assertTrue(XpiInspector.isSafeEntryName("js/app.js"))
        assertTrue(XpiInspector.isSafeEntryName("a..b/file.js"))
        val r = XpiInspector.inspect(zip("slip.xpi", mapOf("manifest.json" to manifestBss, "../outside.js" to "x")))
        assertTrue(r is XpiInspector.InspectResult.Error)
    }

    @Test fun safeFileNames() {
        assertEquals("{5efceaa7-f3a2-4e59-a54b-85319448e305}", XpiInspector.safeFileId("{5efceaa7-f3a2-4e59-a54b-85319448e305}"))
        assertFalse(XpiInspector.safeFileId("../../x").contains("/"))
        assertNotNull(XpiInspector.safeVersionForFile("1.0/../"))
        assertFalse(XpiInspector.safeVersionForFile("1.0/../").contains("/"))
    }
}

class ExtensionUpdateStateStoreTest {
    private fun store() = ExtensionUpdateStateStore(MapKeyValueStore())

    @Test fun recordsRoundTrip() {
        val s = store()
        s.put(ExtensionUpdateStateStore.Record("uBlock0@raymondhill.net", "1.79.0", 100L, ExtensionUpdateStateStore.Source.ONLINE))
        s.put(ExtensionUpdateStateStore.Record("{5efceaa7-f3a2-4e59-a54b-85319448e305}", "1.37.0", 200L, ExtensionUpdateStateStore.Source.LOCAL))
        val r = s.record("uBlock0@raymondhill.net")!!
        assertEquals("1.79.0", r.version)
        assertEquals(ExtensionUpdateStateStore.Source.ONLINE, r.source)
        assertEquals(ExtensionUpdateStateStore.Source.LOCAL, s.record("{5efceaa7-f3a2-4e59-a54b-85319448e305}")!!.source)
        s.remove("uBlock0@raymondhill.net")
        assertNull(s.record("uBlock0@raymondhill.net"))
        assertEquals(1, s.records().size)
    }

    @Test fun availableUpdatesRoundTrip() {
        val s = store()
        s.setAvailableUpdates(mapOf("uBlock0@raymondhill.net" to "1.79.0"))
        assertEquals("1.79.0", s.availableUpdates()["uBlock0@raymondhill.net"])
        s.setAvailableUpdates(emptyMap())
        assertTrue(s.availableUpdates().isEmpty())
    }

    @Test fun startupCheckRateLimit() {
        val s = store()
        val now = 1_000_000_000L
        assertTrue(s.shouldRunStartupCheck(now))
        s.lastCheckAt = now
        assertFalse(s.shouldRunStartupCheck(now + 60_000))
        assertFalse(s.shouldRunStartupCheck(now + ExtensionUpdateStateStore.STARTUP_CHECK_INTERVAL_MS - 1))
        assertTrue(s.shouldRunStartupCheck(now + ExtensionUpdateStateStore.STARTUP_CHECK_INTERVAL_MS))
        assertTrue(s.shouldRunStartupCheck(now - 1))
    }

    private val online = ExtensionUpdateStateStore.Record("id", "1.80.0", 0L, ExtensionUpdateStateStore.Source.ONLINE)

    @Test fun startupUsesBuiltInWhenNothingInstalledOrBuiltInVisible() {
        assertEquals(ExtensionStartupPolicy.Action.USE_BUILT_IN, ExtensionStartupPolicy.decide("1.78.2", null, null))
        assertEquals(ExtensionStartupPolicy.Action.USE_BUILT_IN, ExtensionStartupPolicy.decide("1.78.2", ExtensionStartupPolicy.Installed("1.78.2", true), null))
        // 记录存在但普通扩展已被移除，只剩内置版本
        assertEquals(ExtensionStartupPolicy.Action.USE_BUILT_IN, ExtensionStartupPolicy.decide("1.78.2", ExtensionStartupPolicy.Installed("1.78.2", true), online))
    }

    @Test fun startupKeepsNewerHotUpdatedVersion() {
        assertEquals(
            ExtensionStartupPolicy.Action.KEEP_UPDATED,
            ExtensionStartupPolicy.decide("1.78.2", ExtensionStartupPolicy.Installed("1.80.0", false), online),
        )
    }

    @Test fun startupFallsBackWhenBundledIsNewerOrEqual() {
        assertEquals(
            ExtensionStartupPolicy.Action.RESTORE_BUILT_IN,
            ExtensionStartupPolicy.decide("1.81.0", ExtensionStartupPolicy.Installed("1.80.0", false), online),
        )
        assertEquals(
            ExtensionStartupPolicy.Action.RESTORE_BUILT_IN,
            ExtensionStartupPolicy.decide("1.80.0", ExtensionStartupPolicy.Installed("1.80.0", false), online),
        )
    }

    @Test fun startupFallsBackForUnknownRegularCopy() {
        assertEquals(
            ExtensionStartupPolicy.Action.RESTORE_BUILT_IN,
            ExtensionStartupPolicy.decide("1.78.2", ExtensionStartupPolicy.Installed("1.90.0", false), null),
        )
    }
}
