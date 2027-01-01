package top.jman.jmbrowser

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.Executors

/** Persistent browser downloads. Uses application context so work survives tab changes. */
class BrowserDownloads private constructor(context: Context) {
    companion object {
        private const val TAG = "JMBrowserDownload"
        @Volatile private var instance: BrowserDownloads? = null
        fun get(context: Context): BrowserDownloads =
            instance ?: synchronized(this) {
                instance ?: BrowserDownloads(context.applicationContext).also { instance = it }
            }
    }

    private val ctx = context.applicationContext
    private val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    private val prefs = ctx.getSharedPreferences("jmbrowser_downloads", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val workers = Executors.newCachedThreadPool()
    private val active = java.util.Collections.synchronizedSet(mutableSetOf<Long>())
    private var nextLocalId = -System.currentTimeMillis()

    private fun records(): MutableList<JSONObject> = synchronized(this) {
        val out = mutableListOf<JSONObject>()
        try {
            val a = JSONArray(prefs.getString("items", "[]"))
            for (i in 0 until a.length()) out.add(a.getJSONObject(i))
        } catch (e: Exception) {
            Log.e(TAG, "Unable to read download history", e)
        }
        out
    }

    private fun save(items: List<JSONObject>) = synchronized(this) {
        prefs.edit().putString("items", JSONArray(items).toString()).apply()
    }

    private fun update(id: Long, change: (JSONObject) -> Unit) = synchronized(this) {
        val items = records()
        val item = items.firstOrNull { it.optLong("id") == id } ?: return@synchronized
        change(item)
        save(items)
    }

    private fun message(s: String) {
        main.post { Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show() }
    }

    private fun publicDir() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    @Synchronized
    private fun uniqueName(name: String): String {
        val reserved = records().map { it.optString("filename").lowercase(Locale.ROOT) }.toSet()
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var candidate = name
        var i = 1
        while (candidate.lowercase(Locale.ROOT) in reserved || File(publicDir(), candidate).exists()) {
            candidate = "$stem ($i)$ext"
            i++
        }
        return candidate
    }

    private fun sanitize(value: String?): String {
        if (value == null) return ""
        var s = value.substringAfterLast('/').substringAfterLast('\\')
            .filter { it >= ' ' && it != '\u007f' && it !in "<>:\"|?*" }.trim()
        if (s == "." || s == "..") return ""
        if (s.toByteArray(Charsets.UTF_8).size > 180) {
            val dot = s.lastIndexOf('.')
            val ext = if (dot > 0 && s.length - dot <= 16) s.substring(dot) else ""
            var stem = if (ext.isNotEmpty()) s.substring(0, dot) else s
            while ((stem + ext).toByteArray(Charsets.UTF_8).size > 180 && stem.isNotEmpty()) {
                stem = stem.dropLast(1)
            }
            s = stem + ext
        }
        return s
    }

    private fun dispositionFilename(cd: String?): String? {
        if (cd.isNullOrBlank()) return null
        val parts = mutableListOf<String>()
        val b = StringBuilder()
        var quoted = false
        var escaped = false
        for (c in cd) {
            if (escaped) { b.append(c); escaped = false; continue }
            if (c == '\\' && quoted) { b.append(c); escaped = true; continue }
            if (c == '"') quoted = !quoted
            if (c == ';' && !quoted) {
                parts.add(b.toString()); b.setLength(0)
            } else b.append(c)
        }
        parts.add(b.toString())
        val params = mutableMapOf<String, String>()
        for (p in parts.drop(1)) {
            val eq = p.indexOf('=')
            if (eq <= 0) continue
            val k = p.substring(0, eq).trim().lowercase(Locale.ROOT)
            var v = p.substring(eq + 1).trim()
            if (v.length >= 2 && v.startsWith('"') && v.endsWith('"')) {
                v = v.substring(1, v.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            }
            params[k] = v
        }
        params["filename*"]?.let { v ->
            try {
                val first = v.indexOf('\'')
                val second = if (first >= 0) v.indexOf('\'', first + 1) else -1
                if (second >= 0) {
                    val cs = Charset.forName(v.substring(0, first).ifBlank { "UTF-8" })
                    val decoded = URLDecoder.decode(v.substring(second + 1).replace("+", "%2B"), cs.name())
                    sanitize(decoded).takeIf { it.isNotEmpty() }?.let { return it }
                }
            } catch (_: Exception) {}
        }
        return sanitize(params["filename"]).takeIf { it.isNotEmpty() }
    }

    private fun filename(url: String, cd: String?, mime: String?): String {
        dispositionFilename(cd)?.let { return it }
        val pathName = try {
            val parsed = Uri.parse(url)
            when (parsed.scheme?.lowercase(Locale.ROOT)) {
                "data" -> null
                "blob" -> null
                else -> parsed.lastPathSegment
            }
        } catch (_: Exception) { null }
        val clean = sanitize(pathName)
        if (clean.isNotEmpty()) return clean
        val ext = mime?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        return if (!ext.isNullOrBlank()) "download.$ext" else "download.bin"
    }

    fun start(session: GeckoSession, response: WebResponse, pageUrl: String?) {
        val url = response.uri ?: run {
            close(response.body)
            message("下载失败：缺少文件地址")
            return
        }
        val headers = (response.headers ?: emptyMap()).entries.associate { it.key.lowercase(Locale.ROOT) to it.value }
        val rawMime = headers["content-type"]?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.contains('/') }
        var name = filename(url, headers["content-disposition"], rawMime)
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val inferred = if (extension.isNotEmpty()) MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) else null
        val mime = when {
            extension == "apk" -> "application/vnd.android.package-archive"
            rawMime != null && rawMime != "application/octet-stream" -> rawMime
            inferred != null -> inferred
            else -> rawMime ?: "application/octet-stream"
        }
        if (!name.contains('.')) {
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            if (!ext.isNullOrBlank()) name += ".$ext"
        }

        if (response.statusCode >= 400) {
            close(response.body)
            message("下载失败：服务器返回 HTTP ${response.statusCode}")
            return
        }

        val scheme = Uri.parse(url).scheme?.lowercase(Locale.ROOT)
        val http = scheme == "http" || scheme == "https"
        val requestHeaders = mutableMapOf<String, String>()
        headers["user-agent"]?.takeIf { it.isNotBlank() }?.let { requestHeaders["User-Agent"] = it }
        if (!pageUrl.isNullOrBlank()) {
            val ref = Uri.parse(pageUrl)
            val rs = ref.scheme?.lowercase(Locale.ROOT)
            if ((rs == "http" || rs == "https") && !(rs == "https" && scheme == "http")) {
                val authority = ref.encodedAuthority
                if (!authority.isNullOrBlank()) requestHeaders["Referer"] = "$rs://$authority/"
            }
        }

        // Preserve the original response stream for fallback if the independent request fails.
        try { response.setReadTimeoutMillis(0) } catch (_: Exception) {}

        val item: JSONObject
        synchronized(this) {
            name = uniqueName(name)
            val id = nextLocalId--
            item = JSONObject()
                .put("id", id)
                .put("filename", name)
                .put("url", if (scheme == "data") "data:" else url)
                .put("timestamp", System.currentTimeMillis())
                .put("mime", mime)
                .put("status", "pending")
                .put("size", 0L)
                .put("total", headers["content-length"]?.toLongOrNull() ?: -1L)
            active.add(id)
            val items = records()
            items.add(0, item)
            save(items)
        }
        val id = item.getLong("id")
        Log.i(TAG, "start id=$id filename=$name scheme=$scheme mime=$mime")
        message("开始下载: $name")

        // Save Gecko's original response directly. This preserves the browser session
        // and works even when PICO defers Android DownloadManager jobs.
        // DownloadManager remains available when Gecko does not provide a body.
        if (!http || response.body != null) {
            workers.execute { saveStream(id, name, mime, response.body); active.remove(id) }
            return
        }

        var launched = false
        fun launch(ua: String?) {
            if (launched) return
            launched = true
            if (!ua.isNullOrBlank() && !requestHeaders.containsKey("User-Agent")) requestHeaders["User-Agent"] = ua
            try {
                val request = DownloadManager.Request(Uri.parse(url))
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setTitle(name)
                    .setMimeType(mime)
                    .setVisibleInDownloadsUi(true)
                requestHeaders.forEach { (k, v) -> request.addRequestHeader(k, v) }
                val systemId = dm.enqueue(request)
                update(id) {
                    it.put("systemId", systemId)
                    it.put("status", "system")
                }
                Log.i(TAG, "DownloadManager enqueued id=$id systemId=$systemId")
                workers.execute { monitor(id, systemId, name, mime, headers, response.body) }
            } catch (e: Exception) {
                Log.w(TAG, "DownloadManager failed; saving original response", e)
                workers.execute { saveStream(id, name, mime, response.body); active.remove(id) }
            }
        }

        if (requestHeaders.containsKey("User-Agent")) {
            launch(null)
        } else {
            try {
                session.userAgent.accept(
                    { ua -> main.post { launch(ua) } },
                    { main.post { launch(org.mozilla.geckoview.GeckoSession.getDefaultUserAgent()) } }
                )
                // Don't leave a download indefinitely pending if the session closes.
                main.postDelayed({
                    if (!launched) launch(org.mozilla.geckoview.GeckoSession.getDefaultUserAgent())
                }, 1500)
            } catch (_: Exception) {
                launch(org.mozilla.geckoview.GeckoSession.getDefaultUserAgent())
            }
        }
    }

    private data class SystemState(
        val status: Int, val size: Long, val total: Long,
        val reason: Int, val localUri: String?, val mime: String?
    )

    private fun query(systemId: Long): SystemState? {
        return try {
            dm.query(DownloadManager.Query().setFilterById(systemId))?.use { c ->
                if (!c.moveToFirst()) null else {
                    fun str(col: String): String? {
                        val i = c.getColumnIndex(col)
                        return if (i >= 0 && !c.isNull(i)) c.getString(i) else null
                    }
                    fun lng(col: String): Long = str(col)?.toLongOrNull() ?: -1L
                    SystemState(
                        lng(DownloadManager.COLUMN_STATUS).toInt(),
                        lng(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
                        lng(DownloadManager.COLUMN_TOTAL_SIZE_BYTES),
                        lng(DownloadManager.COLUMN_REASON).toInt(),
                        str(DownloadManager.COLUMN_LOCAL_URI),
                        str(DownloadManager.COLUMN_MEDIA_TYPE)
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Download query failed", e)
            null
        }
    }

    private fun monitor(id: Long, systemId: Long, name: String, mime: String, headers: Map<String, String>, body: InputStream?) {
        try {
            var missing = 0
            var waitingSince = 0L
            while (true) {
                val q = query(systemId)
                if (q == null) {
                    missing++
                    if (missing >= 3) {
                        if (body != null) {
                            saveStream(id, name, mime, body)
                        } else {
                            update(id) { it.put("status", "failed").put("error", "下载记录不可用") }
                        }
                        return
                    }
                } else {
                    missing = 0
                    // PICO may defer system download jobs (for example under thermal restrictions).
                    // Save the response Gecko already received instead of leaving the user waiting.
                    if ((q.status == DownloadManager.STATUS_PENDING || q.status == DownloadManager.STATUS_PAUSED) && body != null) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (waitingSince == 0L) waitingSince = now
                        if (now - waitingSince >= 4000L) {
                            Log.w(TAG, "DownloadManager stalled id=$id status=${q.status}; saving original response")
                            removeSystem(systemId)
                            saveStream(id, name, mime, body)
                            return
                        }
                    } else {
                        waitingSince = 0L
                    }
                    if (q.status == DownloadManager.STATUS_SUCCESSFUL) {
                        val unexpectedHtml = BrowserSecurityHelper.isUnexpectedHtmlDownload(
                            expectedMime = mime,
                            responseContentType = headers["content-type"],
                            fileName = name,
                            downloadedMime = q.mime,
                        )
                        if (unexpectedHtml) {
                            if (body != null) {
                                Log.w(TAG, "DownloadManager returned an HTML page; using original response")
                                removeSystem(systemId)
                                saveStream(id, name, mime, body)
                            } else {
                                Log.w(TAG, "DownloadManager returned an unexpected HTML page; removing bad file")
                                removeSystem(systemId)
                                update(id) { it.put("status", "failed").put("error", "服务器返回了网页而非目标文件（可能需要登录态）") }
                                message("下载失败: $name（返回了网页内容）")
                            }
                            return
                        }
                        val uri = try { dm.getUriForDownloadedFile(systemId) } catch (_: Exception) { null }
                        val actualName = q.localUri?.let { Uri.parse(it).lastPathSegment }
                        update(id) {
                            it.put("status", "done").put("size", q.size).put("total", q.size)
                            if (uri != null) it.put("uri", uri.toString())
                            if (!actualName.isNullOrBlank()) it.put("filename", actualName)
                        }
                        close(body)
                        Log.i(TAG, "completed id=$id filename=${actualName ?: name} size=${q.size}")
                        message("下载完成: ${actualName ?: name}")
                        return
                    }
                    if (q.status == DownloadManager.STATUS_FAILED) {
                        Log.w(TAG, "DownloadManager failed id=$id reason=${q.reason}; trying original response")
                        if (body != null) {
                            removeSystem(systemId)
                            saveStream(id, name, mime, body)
                        } else {
                            update(id) { it.put("status", "failed").put("error", "错误代码 ${q.reason}") }
                            message("下载失败: $name")
                        }
                        return
                    }
                }
                Thread.sleep(1000)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Download monitor failed", e)
            update(id) { it.put("status", "failed").put("error", e.message ?: "未知错误") }
            close(body)
        } finally {
            active.remove(id)
        }
    }

    private fun removeSystem(id: Long) {
        try { dm.remove(id) } catch (_: Exception) {}
    }

    private fun close(input: InputStream?) {
        try { input?.close() } catch (_: Exception) {}
    }

    private fun decodeData(url: String): InputStream {
        val comma = url.indexOf(',')
        if (comma < 0) throw IllegalArgumentException("无效的 data 地址")
        val meta = url.substring(5, comma)
        val data = url.substring(comma + 1)
        val bytes = if (meta.endsWith(";base64", ignoreCase = true)) {
            android.util.Base64.decode(Uri.decode(data), android.util.Base64.DEFAULT)
        } else {
            val out = java.io.ByteArrayOutputStream()
            val raw = data.toByteArray(Charsets.UTF_8)
            var i = 0
            while (i < raw.size) {
                if (raw[i] == '%'.code.toByte() && i + 2 < raw.size) {
                    val hex = String(raw, i + 1, 2, Charsets.US_ASCII).toIntOrNull(16)
                    if (hex != null) { out.write(hex); i += 3; continue }
                }
                out.write(raw[i].toInt()); i++
            }
            out.toByteArray()
        }
        return java.io.ByteArrayInputStream(bytes)
    }

    private fun saveStream(id: Long, name: String, mime: String, original: InputStream?) {
        var mediaUri: Uri? = null
        var file: File? = null
        try {
            val input = original ?: run {
                val url = records().firstOrNull { it.optLong("id") == id }?.optString("url") ?: ""
                throw IllegalStateException("无法读取下载内容") 
            }
            update(id) {
                it.remove("systemId")
                it.put("status", "running").put("size", 0L)
            }
            val resolver = ctx.contentResolver
            val output = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                mediaUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("无法创建下载文件")
                resolver.openOutputStream(mediaUri!!) ?: throw IllegalStateException("无法写入下载文件")
            } else {
                val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                val dir = if (granted) publicDir() else (ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(ctx.filesDir, "downloads"))
                if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("无法创建下载目录")
                var f = File(dir, name)
                if (f.exists()) f = File(dir, "${System.currentTimeMillis()}-$name")
                file = f
                f.outputStream()
            }

            var count = 0L
            var lastUpdate = 0L
            input.use { inp ->
                output.use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buf, 0, n)
                        count += n
                        val now = System.currentTimeMillis()
                        if (now - lastUpdate > 500) {
                            lastUpdate = now
                            val progress = count
                            update(id) { it.put("size", progress) }
                        }
                    }
                    out.flush()
                }
            }
            var actualName = name
            val uri: Uri
            if (mediaUri != null) {
                uri = mediaUri!!
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) actualName = c.getString(0) ?: name
                }
            } else {
                val f = file!!
                actualName = f.name
                uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.downloads", f)
                android.media.MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf(mime), null)
            }
            val savedUri = uri.toString()
            val savedName = actualName
            update(id) {
                it.put("status", "done").put("size", count).put("total", count)
                    .put("uri", savedUri).put("filename", savedName)
            }
            Log.i(TAG, "completed stream id=$id filename=$savedName size=$count")
            message("下载完成: $savedName")
        } catch (e: Exception) {
            Log.e(TAG, "Stream download failed id=$id", e)
            close(original)
            try { mediaUri?.let { ctx.contentResolver.delete(it, null, null) } } catch (_: Exception) {}
            try { file?.delete() } catch (_: Exception) {}
            update(id) { it.put("status", "failed").put("error", e.message ?: "未知错误") }
            message("下载失败: $name")
        }
    }

    // Handle data: URLs without retaining their contents permanently in download history.
    fun startResponse(session: GeckoSession, response: WebResponse, pageUrl: String?) {
        // Gecko normally supplies a body for data URLs; use the data URL itself as a last resort.
        if (response.body == null && response.uri?.startsWith("data:", true) == true) {
            try {
                val stream = decodeData(response.uri)
                val rebuilt = WebResponse.Builder(response.uri)
                    .header("content-type", response.uri.substring(5).substringBefore(',').substringBefore(';').ifBlank { "text/plain" })
                    .body(stream).build()
                start(session, rebuilt, pageUrl)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Unable to decode data URL", e)
            }
        }
        start(session, response, pageUrl)
    }

    private data class Display(val status: String, val size: Long, val total: Long, val done: Boolean)

    private fun display(item: JSONObject): Display {
        val id = item.optLong("id")
        val status = item.optString("status")
        val size = item.optLong("size")
        val total = item.optLong("total", -1)
        if (status == "done") return Display("已完成", size, total, true)
        if (status == "failed") return Display("失败：${item.optString("error", "未知错误")}", size, total, false)
        if (item.has("systemId")) {
            val q = query(item.optLong("systemId"))
            if (q != null) {
                return when (q.status) {
                    DownloadManager.STATUS_SUCCESSFUL -> Display("已完成", q.size, q.total, true)
                    DownloadManager.STATUS_FAILED -> Display("失败：错误代码 ${q.reason}", q.size, q.total, false)
                    DownloadManager.STATUS_PAUSED -> Display("已暂停", q.size, q.total, false)
                    DownloadManager.STATUS_PENDING -> Display("等待下载", q.size, q.total, false)
                    else -> Display("下载中", q.size, q.total, false)
                }
            }
        }
        if (!active.contains(id)) return Display("下载已中断或文件已删除", size, total, false)
        return Display(if (status == "pending") "等待下载" else "下载中", size, total, false)
    }

    private fun formatSize(n: Long): String = android.text.format.Formatter.formatShortFileSize(ctx, n.coerceAtLeast(0))

    fun openFolder(activity: Activity) {
        try {
            activity.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        } catch (_: Exception) {
            try {
                val intent = ctx.packageManager.getLaunchIntentForPackage("com.picoxr.files")
                    ?: throw ActivityNotFoundException()
                activity.startActivity(intent)
            } catch (_: Exception) {
                message("无法打开系统下载目录")
            }
        }
    }

    private fun open(activity: Activity, item: JSONObject) {
        val d = display(item)
        if (!d.done) {
            message(d.status)
            return
        }
        try {
            var uri = if (item.has("systemId")) dm.getUriForDownloadedFile(item.optLong("systemId")) else null
            if (uri == null) uri = item.optString("uri").takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            if (uri == null) throw IllegalStateException("文件不存在")
            try {
                ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.close()
                    ?: throw java.io.FileNotFoundException()
            } catch (e: Exception) {
                message("文件已被删除或无法读取")
                return
            }
            val name = item.optString("filename")
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val mime = if (ext == "apk") "application/vnd.android.package-archive"
                else item.optString("mime", "application/octet-stream")
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                clipData = ClipData.newRawUri(name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                activity.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                try {
                    intent.setDataAndType(uri, "*/*")
                    activity.startActivity(intent)
                } catch (_: Exception) {
                    AlertDialog.Builder(activity)
                        .setTitle("无法直接打开此文件")
                        .setMessage("文件已保存在下载目录：$name")
                        .setPositiveButton("打开下载目录") { _, _ -> openFolder(activity) }
                        .setNegativeButton("关闭", null).show()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to open download", e)
            message("无法打开文件：${e.message ?: "未知错误"}")
        }
    }

    fun show(activity: Activity) {
        fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(activity).apply { addView(container) }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("⬇ 下载")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .setNeutralButton("清除记录", null)
            .setNegativeButton("打开下载目录", null)
            .create()
        var previous = ""
        fun render(force: Boolean = false) {
            val items = records()
            val displays = items.map { display(it) }
            val snapshot = items.joinToString("|") { it.toString() } + displays.joinToString("|")
            if (!force && snapshot == previous) return
            previous = snapshot
            val oldY = scroll.scrollY
            container.removeAllViews()
            container.addView(TextView(activity).apply {
                text = "文件保存在设备的 Download 下载目录，点击已完成的文件即可打开。"
                textSize = 14f
                setTextColor(ContextCompat.getColor(activity, R.color.text_dim))
                setPadding(dp(4), dp(4), dp(4), dp(12))
            })
            if (items.isEmpty()) {
                container.addView(TextView(activity).apply {
                    text = "暂无下载"
                    textSize = 18f
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(24), dp(8), dp(24))
                })
            }
            items.forEachIndexed { index, item ->
                val d = displays[index]
                val size = if (!d.done && d.total > 0) {
                    val percent = (d.size * 100 / d.total).coerceIn(0, 100)
                    "${formatSize(d.size)} / ${formatSize(d.total)} ($percent%)"
                } else formatSize(d.size)
                container.addView(TextView(activity).apply {
                    text = "${item.optString("filename")}\n${d.status} · $size"
                    textSize = 17f
                    maxLines = 3
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    setTextColor(ContextCompat.getColor(activity, R.color.text))
                    setBackgroundResource(R.drawable.bg_button)
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                    minHeight = dp(64)
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(8)
                    }
                    isClickable = true
                    setOnClickListener { open(activity, item) }
                })
            }
            scroll.post { scroll.scrollTo(0, oldY) }
        }
        val ticker = object : Runnable {
            override fun run() {
                if (dialog.isShowing) {
                    render()
                    main.postDelayed(this, 1000)
                }
            }
        }
        dialog.setOnDismissListener { main.removeCallbacks(ticker) }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { openFolder(activity) }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            synchronized(this) {
                val kept = records().filter { active.contains(it.optLong("id")) }
                save(kept)
            }
            render(true)
            message("已清除已结束的下载记录，文件仍保留")
        }
        render(true)
        main.postDelayed(ticker, 1000)
    }
}
