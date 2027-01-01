package top.jman.jmbrowser

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/** .xpi 文件校验：SHA-256、ZIP 完整性、路径安全与 manifest 扩展 ID。 */
object XpiInspector {

    private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
    private const val MAX_ENTRIES = 20000

    data class ManifestInfo(
        val id: String?,
        val version: String?,
        val name: String?,
        val manifestVersion: Long?,
        val permissions: List<String> = emptyList(),
    )

    sealed class InspectResult {
        data class Ok(val manifest: ManifestInfo) : InspectResult()
        data class Error(val message: String) : InspectResult()
    }

    fun sha256Hex(file: File): String = file.inputStream().use { sha256Hex(it) }

    fun sha256Hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256Matches(file: File, expectedHex: String): Boolean {
        val expected = expectedHex.trim().removePrefix("sha256:").lowercase()
        if (!Regex("[0-9a-f]{64}").matches(expected)) return false
        val actual = sha256Hex(file)
        return MessageDigest.isEqual(actual.toByteArray(Charsets.US_ASCII), expected.toByteArray(Charsets.US_ASCII))
    }

    /** 校验 ZIP 结构并读取 manifest.json。 */
    fun inspect(file: File): InspectResult {
        if (!file.isFile || file.length() == 0L) return InspectResult.Error("扩展文件为空")
        val zip = try {
            ZipFile(file)
        } catch (e: Exception) {
            return InspectResult.Error("文件不是有效的 .xpi 扩展包")
        }
        zip.use { z ->
            var count = 0
            var manifestEntry: java.util.zip.ZipEntry? = null
            val entries = z.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                count++
                if (count > MAX_ENTRIES) return InspectResult.Error("扩展包条目过多，已拒绝")
                if (!isSafeEntryName(e.name)) return InspectResult.Error("扩展包包含不安全的路径，已拒绝")
                if (e.name == "manifest.json") manifestEntry = e
            }
            val me = manifestEntry ?: return InspectResult.Error("扩展包中没有 manifest.json")
            if (me.size > MAX_MANIFEST_BYTES) return InspectResult.Error("manifest.json 过大")
            val text = try {
                z.getInputStream(me).use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_MANIFEST_BYTES) return InspectResult.Error("manifest.json 过大")
                        out.write(buf, 0, n)
                    }
                    out.toString("UTF-8")
                }
            } catch (e: Exception) {
                return InspectResult.Error("扩展包已损坏，无法读取 manifest.json")
            }
            val manifest = parseManifest(text) ?: return InspectResult.Error("manifest.json 无法解析")
            return InspectResult.Ok(manifest)
        }
    }

    fun isSafeEntryName(name: String): Boolean {
        if (name.isEmpty()) return false
        if (name.startsWith("/") || name.startsWith("\\")) return false
        if (name.length >= 2 && name[1] == ':') return false
        val parts = name.split('/', '\\')
        return parts.none { it == ".." }
    }

    fun parseManifest(text: String): ManifestInfo? {
        val root = try {
            SimpleJson.obj(SimpleJson.parse(text))
        } catch (e: Exception) {
            return null
        } ?: return null
        val bss = SimpleJson.obj(root["browser_specific_settings"])
        val apps = SimpleJson.obj(root["applications"])
        val id = SimpleJson.str(SimpleJson.obj(bss?.get("gecko")), "id")
            ?: SimpleJson.str(SimpleJson.obj(apps?.get("gecko")), "id")
        val name = SimpleJson.str(root, "name")
        val perms = LinkedHashSet<String>()
        (root["permissions"] as? List<*>)?.forEach { if (it is String && it.isNotBlank()) perms.add(it) }
        (root["host_permissions"] as? List<*>)?.forEach { if (it is String && it.isNotBlank()) perms.add(it) }
        return ManifestInfo(
            id = id?.trim()?.takeIf { it.isNotEmpty() },
            version = SimpleJson.str(root, "version"),
            name = name,
            manifestVersion = SimpleJson.long(root, "manifest_version"),
            permissions = perms.toList(),
        )
    }

    /** 更新已有扩展时，包内 ID 必须与目标扩展一致。 */
    fun idMatches(manifest: ManifestInfo, expectedId: String): Boolean =
        manifest.id != null && manifest.id == expectedId

    /** 生成可安全用作文件名的扩展 ID。 */
    fun safeFileId(id: String): String {
        val cleaned = id.replace(Regex("[^A-Za-z0-9._@{}-]"), "_")
        return cleaned.take(120).ifEmpty { "extension" }
    }

    fun safeVersionForFile(version: String): String =
        version.replace(Regex("[^A-Za-z0-9._+-]"), "_").take(40).ifEmpty { "0" }
}
