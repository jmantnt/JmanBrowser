package top.jman.jmbrowser

import java.net.URI

/** 解析扩展商店（AMO API v5）返回的扩展元数据。 */
object AmoMetadataParser {

    const val API_BASE = "https://addons.mozilla.org/api/v5/addons/addon/"

    data class AmoAddonInfo(
        val guid: String,
        val slug: String?,
        val version: String,
        val fileUrl: String,
        val sha256: String,
        val size: Long,
        val androidMin: String?,
        val androidMax: String?,
        val fileStatus: String?,
    )

    sealed class Result {
        data class Ok(val info: AmoAddonInfo) : Result()
        data class Error(val message: String) : Result()
    }

    fun metadataUrl(idOrSlug: String): String =
        API_BASE + java.net.URLEncoder.encode(idOrSlug, "UTF-8").replace("+", "%20") + "/"

    fun parse(body: String, expectedGuid: String): Result {
        val root = try {
            SimpleJson.obj(SimpleJson.parse(body))
        } catch (e: Exception) {
            return Result.Error("扩展商店返回的数据无法解析")
        } ?: return Result.Error("扩展商店返回的数据格式不正确")

        val guid = SimpleJson.str(root, "guid") ?: return Result.Error("扩展商店数据缺少扩展 ID")
        if (guid != expectedGuid) return Result.Error("扩展商店返回的扩展 ID 与目标不一致")

        val cv = SimpleJson.obj(root["current_version"]) ?: return Result.Error("扩展商店数据缺少当前版本信息")
        val version = SimpleJson.str(cv, "version")?.trim().orEmpty()
        if (version.isEmpty()) return Result.Error("扩展商店数据缺少版本号")

        val file = SimpleJson.obj(cv["file"]) ?: return Result.Error("扩展商店数据缺少下载文件信息")
        val url = SimpleJson.str(file, "url")?.trim().orEmpty()
        if (url.isEmpty()) return Result.Error("扩展商店数据缺少下载地址")
        if (!ExtensionDownloadPolicy.isHttpsUrl(url)) return Result.Error("下载地址不是 HTTPS，已拒绝")

        val hash = SimpleJson.str(file, "hash")?.trim().orEmpty()
        if (hash.isEmpty()) return Result.Error("扩展商店数据缺少校验值，已拒绝")
        if (!hash.startsWith("sha256:", ignoreCase = true)) return Result.Error("扩展商店校验值不是 SHA-256，已拒绝")
        val sha = hash.substring("sha256:".length).lowercase()
        if (!Regex("[0-9a-f]{64}").matches(sha)) return Result.Error("扩展商店校验值格式不正确，已拒绝")

        val size = SimpleJson.long(file, "size") ?: -1L
        if (size > ExtensionDownloadPolicy.MAX_BYTES) return Result.Error("扩展文件超过 50 MB，已拒绝")

        val compat = SimpleJson.obj(cv["compatibility"])
        val android = SimpleJson.obj(compat?.get("android")) ?: SimpleJson.obj(compat?.get("firefox"))

        return Result.Ok(
            AmoAddonInfo(
                guid = guid,
                slug = SimpleJson.str(root, "slug"),
                version = version,
                fileUrl = url,
                sha256 = sha,
                size = size,
                androidMin = SimpleJson.str(android, "min"),
                androidMax = SimpleJson.str(android, "max"),
                fileStatus = SimpleJson.str(file, "status"),
            )
        )
    }

    /** 判断该版本是否兼容当前 GeckoView 版本。 */
    fun isCompatible(info: AmoAddonInfo, geckoVersion: String): Boolean {
        val min = info.androidMin
        val max = info.androidMax
        if (!min.isNullOrBlank() && ExtensionVersionComparator.compare(geckoVersion, min) < 0) return false
        if (!max.isNullOrBlank() && max != "*" && ExtensionVersionComparator.compare(geckoVersion, max) > 0) return false
        return true
    }
}

/** 下载安全策略：仅允许 HTTPS，手动处理重定向。 */
object ExtensionDownloadPolicy {
    const val MAX_BYTES: Long = 50L * 1024 * 1024
    const val MAX_REDIRECTS = 5

    fun isHttpsUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val u = URI(url.trim())
            u.scheme?.equals("https", ignoreCase = true) == true && !u.host.isNullOrBlank() && u.rawUserInfo == null
        } catch (e: Exception) {
            false
        }
    }

    sealed class RedirectCheck {
        data class Next(val url: String) : RedirectCheck()
        data class Reject(val reason: String) : RedirectCheck()
    }

    /**
     * 校验一次重定向。
     * @param currentUrl 当前请求地址
     * @param location Location 响应头
     * @param redirectsSoFar 已经跟随的重定向次数
     */
    fun checkRedirect(currentUrl: String, location: String?, redirectsSoFar: Int): RedirectCheck {
        if (location.isNullOrBlank()) return RedirectCheck.Reject("重定向缺少目标地址")
        if (redirectsSoFar >= MAX_REDIRECTS) return RedirectCheck.Reject("重定向次数过多")
        val next = try {
            URI(currentUrl).resolve(location.trim()).toString()
        } catch (e: Exception) {
            return RedirectCheck.Reject("重定向地址无效")
        }
        if (!isHttpsUrl(next)) return RedirectCheck.Reject("重定向到非 HTTPS 地址，已拒绝")
        return RedirectCheck.Next(next)
    }
}
