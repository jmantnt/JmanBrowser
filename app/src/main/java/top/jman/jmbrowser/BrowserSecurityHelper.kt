package top.jman.jmbrowser

import android.content.Intent
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale

/**
 * 浏览器安全与边界辅助：外部 Intent URL 校验、intent: 净化、网页弹窗域名提取、书签大小限制、下载异常 HTML 判定。
 */
object BrowserSecurityHelper {

    const val MAX_BOOKMARK_IMPORT_BYTES: Long = 10L * 1024 * 1024

    /** 冷启动或 onNewIntent 收到的外部 URL 仅允许 http:// 或 https://。 */
    fun isAllowedExternalIntentUrl(raw: String?): Boolean {
        val s = raw?.trim() ?: return false
        if (s.isEmpty()) return false
        val lower = s.lowercase(Locale.ROOT)
        val rest = when {
            lower.startsWith("http://") -> s.substring(7)
            lower.startsWith("https://") -> s.substring(8)
            else -> return false
        }
        val host = rest.substringBefore('/').substringBefore('?').substringBefore('#').trim()
        return host.isNotEmpty()
    }

    /** 校验并净化网页触发的外部 Scheme / intent: 链接，返回安全的 Intent 与可选回退 URL。 */
    data class SafeExternalLaunch(
        val intent: Intent,
        val scheme: String,
        val targetPackage: String?,
        val fallbackHttpUrl: String?,
    )

    fun parseSafeExternalLaunch(uri: String): SafeExternalLaunch? {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("file:") || lower.startsWith("content:") ||
            lower.startsWith("javascript:") || lower.startsWith("data:") ||
            lower.startsWith("android-app:")
        ) {
            return null
        }
        return if (lower.startsWith("intent:")) {
            val parsed = try {
                Intent.parseUri(trimmed, Intent.URI_INTENT_SCHEME)
            } catch (_: Exception) {
                return null
            }
            val fallback = parsed.getStringExtra("browser_fallback_url")
                ?.takeIf { isAllowedExternalIntentUrl(it) }
            val dataUri = parsed.data
            val dataScheme = dataUri?.scheme?.lowercase(Locale.ROOT)
            if (dataScheme == "file" || dataScheme == "content" || dataScheme == "javascript") {
                return null
            }
            val safe = Intent(parsed.action?.takeIf { it == Intent.ACTION_VIEW } ?: Intent.ACTION_VIEW)
            if (dataUri != null) safe.data = dataUri
            parsed.`package`?.takeIf { it.isNotBlank() }?.let { safe.`package` = it }
            safe.addCategory(Intent.CATEGORY_BROWSABLE)
            safe.component = null
            safe.selector = null
            safe.clipData = null
            safe.sourceBounds = null
            val grantMask = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            safe.flags = safe.flags and grantMask.inv()
            SafeExternalLaunch(
                intent = safe,
                scheme = dataScheme ?: "intent",
                targetPackage = safe.`package`,
                fallbackHttpUrl = fallback,
            )
        } else {
            val parsedUri = try {
                Uri.parse(trimmed)
            } catch (_: Exception) {
                return null
            }
            val scheme = parsedUri.scheme?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
            if (scheme == "file" || scheme == "content" || scheme == "javascript" || scheme == "data") return null
            val safe = Intent(Intent.ACTION_VIEW, parsedUri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                component = null
                selector = null
            }
            SafeExternalLaunch(
                intent = safe,
                scheme = scheme,
                targetPackage = null,
                fallbackHttpUrl = null,
            )
        }
    }

    /** 纯字符串解析 intent: URI 的关键字段（用于 JVM 单元测试与展示描述）。 */
    data class IntentUriSummary(
        val scheme: String?,
        val targetPackage: String?,
        val fallbackHttpUrl: String?,
        val hasUnsafeComponentOrSelector: Boolean,
        val hasUnsafeDataScheme: Boolean,
    )

    fun inspectIntentUriString(uri: String): IntentUriSummary {
        val trimmed = uri.trim()
        val lower = trimmed.lowercase(Locale.ROOT)
        if (!lower.startsWith("intent:")) {
            val scheme = trimmed.substringBefore(':', "").lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
            val unsafe = scheme in setOf("file", "content", "javascript", "data", "android-app")
            return IntentUriSummary(scheme, null, null, false, unsafe)
        }
        val fragIdx = trimmed.indexOf("#Intent;")
        val body = if (fragIdx >= 0) trimmed.substring(7, fragIdx) else trimmed.substring(7)
        val params = if (fragIdx >= 0) trimmed.substring(fragIdx + 8).split(';') else emptyList()
        var scheme: String? = null
        var pkg: String? = null
        var fallback: String? = null
        var hasUnsafeComp = false
        for (p in params) {
            when {
                p.startsWith("scheme=") -> scheme = p.removePrefix("scheme=").lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
                p.startsWith("package=") -> pkg = p.removePrefix("package=").takeIf { it.isNotEmpty() }
                p.startsWith("S.browser_fallback_url=") -> {
                    val decoded = try {
                        java.net.URLDecoder.decode(p.removePrefix("S.browser_fallback_url="), "UTF-8")
                    } catch (_: Exception) {
                        p.removePrefix("S.browser_fallback_url=")
                    }
                    if (isAllowedExternalIntentUrl(decoded)) fallback = decoded
                }
                p.startsWith("component=") || p.startsWith("SEL") -> hasUnsafeComp = true
            }
        }
        val effectiveScheme = scheme ?: body.substringBefore(':', "").lowercase(Locale.ROOT).takeIf { body.contains(':') && it.isNotEmpty() }
        val unsafeData = effectiveScheme in setOf("file", "content", "javascript", "data")
        return IntentUriSummary(effectiveScheme ?: "intent", pkg, fallback, hasUnsafeComp, unsafeData)
    }

    fun describeExternalTarget(scheme: String, targetPackage: String?, resolvedAppLabel: String?): String = when {
        !resolvedAppLabel.isNullOrBlank() -> "外部应用「$resolvedAppLabel」"
        !targetPackage.isNullOrBlank() -> "外部应用（$targetPackage）"
        else -> "外部链接（$scheme://）"
    }

    /** 从网页 URL 提取简洁域名用于弹窗标题，防止网页伪造系统对话框。 */
    fun extractHostForPrompt(url: String?): String {
        val s = url?.trim().orEmpty()
        if (s.isEmpty() || s == MainActivity.HOME_URL || s == "about:blank") return "当前网页"
        return try {
            val u = java.net.URI(s)
            val host = u.host?.takeIf { it.isNotBlank() }
            if (host != null) {
                if (u.port > 0) "$host:${u.port}" else host
            } else {
                u.scheme?.takeIf { it.isNotBlank() } ?: "当前网页"
            }
        } catch (_: Exception) {
            "当前网页"
        }
    }

    fun isBookmarkSizeAllowed(bytes: Long): Boolean = bytes in 0L..MAX_BOOKMARK_IMPORT_BYTES

    /** 以严格字节上限读取 UTF-8 文本；超出上限返回 null。 */
    fun readLimitedUtf8(input: InputStream, maxBytes: Long = MAX_BOOKMARK_IMPORT_BYTES): String? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /** 判断 DownloadManager 回退下载是否意外返回了 HTML 登录/错误页。 */
    fun isUnexpectedHtmlDownload(
        expectedMime: String?,
        responseContentType: String?,
        fileName: String,
        downloadedMime: String?,
    ): Boolean {
        val dl = downloadedMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return false
        if (dl != "text/html") return false
        val orig = responseContentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        val exp = expectedMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        val lowerName = fileName.lowercase(Locale.ROOT)
        val expectsHtml = orig == "text/html" || exp == "text/html" ||
            lowerName.endsWith(".html") || lowerName.endsWith(".htm")
        return !expectsHtml
    }
}
