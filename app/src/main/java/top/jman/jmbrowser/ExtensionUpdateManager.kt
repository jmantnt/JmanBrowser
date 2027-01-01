package top.jman.jmbrowser

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 扩展管理与更新：
 * - 跟踪 4 个内置扩展，区分可在线更新的第三方扩展与随 APK 发布的自研扩展；
 * - 通过扩展商店（AMO API v5）查询新版本，下载后进行 HTTPS、SHA-256、ZIP 与扩展 ID 校验；
 * - 校验通过后以普通扩展方式安装（普通扩展优先于同 ID 的内置扩展），并记录状态；
 * - 支持本地导入 .xpi、启用/停用、恢复内置版本。
 *
 * GeckoView 的扩展接口必须在主线程调用；网络与文件校验在后台线程执行。
 */
class ExtensionUpdateManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "JMBrowserExt"
        const val GECKO_VERSION = "153.0"
        private const val CONNECT_TIMEOUT_MS = 15000
        private const val READ_TIMEOUT_MS = 30000

        @Volatile private var instance: ExtensionUpdateManager? = null
        fun get(context: Context): ExtensionUpdateManager =
            instance ?: synchronized(this) {
                instance ?: ExtensionUpdateManager(context.applicationContext).also { instance = it }
            }
    }

    enum class Kind { AMO, SELF_BUILT }

    data class Bundled(
        val id: String,
        val name: String,
        val assetDir: String,
        val bundledVersion: String,
        val kind: Kind,
        val amoSlug: String?,
    ) {
        val uri: String get() = "resource://android/assets/extensions/$assetDir/"
    }

    val bundled: List<Bundled> = listOf(
        Bundled("uBlock0@raymondhill.net", "uBlock Origin", "ublock0", assetVersion("ublock0"), Kind.AMO, "ublock-origin"),
        Bundled("{5efceaa7-f3a2-4e59-a54b-85319448e305}", "沉浸式翻译", "immersive-translate", assetVersion("immersive-translate"), Kind.AMO, "immersive-translate"),
        Bundled("youtube-scroll@jmbrowser.example", "YouTube 菜单滚动", "youtube-scroll", assetVersion("youtube-scroll"), Kind.SELF_BUILT, null),
        Bundled("video-gestures@jmbrowser.example", "视频手势桥接", "video-gestures", assetVersion("video-gestures"), Kind.SELF_BUILT, null),
    )

    private fun assetVersion(dir: String): String = try {
        context.assets.open("extensions/$dir/manifest.json").use { input ->
            XpiInspector.parseManifest(input.readBytes().toString(Charsets.UTF_8))?.version ?: "0"
        }
    } catch (e: Exception) {
        Log.w(TAG, "Unable to read bundled version for $dir", e)
        "0"
    }

    fun bundledById(id: String): Bundled? = bundled.firstOrNull { it.id == id }

    private val prefs: SharedPreferences = context.getSharedPreferences(ExtensionUpdateStateStore.PREFS_NAME, Context.MODE_PRIVATE)
    val store = ExtensionUpdateStateStore(object : KeyValueStore {
        override fun getString(key: String): String? = prefs.getString(key, null)
        override fun putString(key: String, value: String?) { prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply() }
        override fun getLong(key: String, default: Long): Long = prefs.getLong(key, default)
        override fun putLong(key: String, value: Long) { prefs.edit().putLong(key, value).apply() }
    })

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "JMBrowserExtUpdate").apply { isDaemon = true } }
    private val cacheDir: File get() = File(context.filesDir, "extensions_cache").apply { mkdirs() }

    /** 当前已安装（可见）的扩展快照，按 ID 索引。仅主线程写入。 */
    @Volatile
    var installed: Map<String, WebExtension> = emptyMap()
        private set

    /** 最近一次检查得到的可用更新：扩展 ID -> 商店版本。 */
    var availableUpdates: Map<String, String> = store.availableUpdates()
        private set

    var checking = false
        private set
    var lastCheckMessage: String? = null
        private set

    /** 某个扩展被更新、导入、恢复内置或启停后回调（主线程），参数为扩展 ID。 */
    private var callbackOwner: Any? = null
    var onExtensionChanged: ((String) -> Unit)? = null
        private set

    fun setOnExtensionChanged(owner: Any, callback: ((String) -> Unit)?) {
        callbackOwner = owner
        onExtensionChanged = callback
    }

    fun clearOnExtensionChanged(owner: Any) {
        if (callbackOwner === owner) {
            callbackOwner = null
            onExtensionChanged = null
        }
    }

    private val listeners = mutableListOf<() -> Unit>()
    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun notifyChanged() { listeners.toList().forEach { it() } }

    /** 正在执行更新/安装的扩展 ID -> 进度描述。 */
    val busy: MutableMap<String, String> = HashMap()
    var importing = false
        private set

    private lateinit var controller: WebExtensionController
    private val expectedPromptIds = HashMap<String, Int>()

    /** 由 MainActivity 在运行时创建后调用，设置安装确认代理。 */
    fun attach(controller: WebExtensionController) {
        this.controller = controller
        controller.promptDelegate = object : WebExtensionController.PromptDelegate {
            override fun onInstallPromptRequest(
                extension: WebExtension,
                permissions: Array<String>,
                origins: Array<String>,
                dataCollectionPermissions: Array<String>,
            ): GeckoResult<WebExtension.PermissionPromptResponse>? {
                // 只允许本应用扩展管理当前正在安装的目标扩展 ID；其他来源一律拒绝。
                val allow = (expectedPromptIds[extension.id] ?: 0) > 0
                Log.i(TAG, "Install prompt for ${extension.id}: allow=$allow")
                return GeckoResult.fromValue(WebExtension.PermissionPromptResponse(allow, allow, false))
            }

            override fun onUpdatePrompt(
                extension: WebExtension,
                newPermissions: Array<String>,
                newOrigins: Array<String>,
                newDataCollectionPermissions: Array<String>,
            ): GeckoResult<AllowOrDeny>? {
                val allow = (expectedPromptIds[extension.id] ?: 0) > 0
                Log.i(TAG, "Update prompt for ${extension.id}: allow=$allow")
                return GeckoResult.fromValue(if (allow) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
            }
        }
    }

    private fun acquireExpectedPrompt(id: String?) {
        if (id == null) return
        expectedPromptIds[id] = (expectedPromptIds[id] ?: 0) + 1
    }

    private fun releaseExpectedPrompt(id: String?) {
        if (id == null) return
        val next = (expectedPromptIds[id] ?: 0) - 1
        if (next <= 0) expectedPromptIds.remove(id) else expectedPromptIds[id] = next
    }

    // ------------------------------------------------------------ listing

    fun refreshInstalled(done: (() -> Unit)? = null) {
        if (!::controller.isInitialized) { done?.invoke(); return }
        controller.list().accept({ list ->
            main.post {
                installed = (list ?: emptyList()).associateBy { it.id }
                done?.invoke()
                notifyChanged()
            }
        }, { err ->
            Log.w(TAG, "list extensions failed", err)
            main.post { done?.invoke() }
        })
    }

    // ------------------------------------------------------------ startup

    /**
     * 启动时在 ensureBuiltIn 之前调用。
     * 回调参数 useBuiltIn=true 表示应照常 ensureBuiltIn；false 表示保留已热更新的普通扩展。
     * 回调始终在主线程执行。
     */
    fun prepareStartup(b: Bundled, done: (useBuiltIn: Boolean, kept: WebExtension?) -> Unit) {
        controller.list().accept({ list ->
            main.post {
                val all = list ?: emptyList()
                installed = all.associateBy { it.id }
                val ext = installed[b.id]
                val record = store.record(b.id)
                val action = ExtensionStartupPolicy.decide(
                    b.bundledVersion,
                    ext?.let { ExtensionStartupPolicy.Installed(it.metaData.version ?: "0", it.isBuiltIn) },
                    record,
                )
                Log.i(TAG, "startup ${b.id}: installed=${ext?.metaData?.version} builtIn=${ext?.isBuiltIn} bundled=${b.bundledVersion} record=${record?.version} -> $action")
                when (action) {
                    ExtensionStartupPolicy.Action.USE_BUILT_IN -> {
                        if (record != null && (ext == null || ext.isBuiltIn)) store.remove(b.id)
                        done(true, null)
                    }
                    ExtensionStartupPolicy.Action.KEEP_UPDATED -> done(false, ext)
                    ExtensionStartupPolicy.Action.RESTORE_BUILT_IN -> {
                        if (ext == null) { done(true, null); return@post }
                        controller.uninstall(ext).accept({
                            main.post {
                                store.remove(b.id)
                                Log.i(TAG, "startup ${b.id}: removed outdated regular copy, restoring built-in")
                                done(true, null)
                            }
                        }, { err ->
                            Log.w(TAG, "startup ${b.id}: unable to remove regular copy", err)
                            main.post { done(true, null) }
                        })
                    }
                }
            }
        }, { err ->
            Log.w(TAG, "startup list failed for ${b.id}", err)
            main.post { done(true, null) }
        })
    }

    /**
     * 统一加载或刷新内置扩展（适用于全部 4 个内置扩展）：
     * 若已安装的内置版本低于 APK 内置版本，用 installBuiltIn 强制刷新，同时保留用户停用状态。
     */
    fun ensureOrRefreshBuiltIn(
        b: Bundled,
        onReady: (WebExtension?) -> Unit,
        onError: (Throwable?) -> Unit,
    ) {
        controller.ensureBuiltIn(b.uri, b.id).accept({ ext ->
            val installedVer = ext?.metaData?.version
            if (ext != null && ExtensionStartupPolicy.shouldRefreshBuiltIn(b.bundledVersion, installedVer)) {
                val wasDisabled = !ext.metaData.enabled
                Log.i(TAG, "built-in ${b.id} installed=$installedVer < bundled=${b.bundledVersion} -> installBuiltIn")
                controller.installBuiltIn(b.uri).accept({ refreshed ->
                    val target = refreshed ?: ext
                    if (wasDisabled && target.metaData.enabled) {
                        controller.disable(target, WebExtensionController.EnableSource.APP).accept(
                            { disabled -> main.post { onReady(disabled ?: target) } },
                            { main.post { onReady(target) } },
                        )
                    } else {
                        main.post { onReady(target) }
                    }
                }, { err ->
                    Log.w(TAG, "built-in ${b.id} installBuiltIn refresh failed, keeping $installedVer", err)
                    main.post { onReady(ext) }
                })
            } else {
                main.post { onReady(ext) }
            }
        }, { err ->
            Log.w(TAG, "built-in ${b.id} ensureBuiltIn failed, falling back to installBuiltIn", err)
            controller.installBuiltIn(b.uri).accept(
                { ext -> main.post { onReady(ext) } },
                { err2 -> main.post { onError(err2) } },
            )
        })
    }

    // ------------------------------------------------------------ update check

    class CheckOutcome(val id: String, val name: String, val currentVersion: String?, val remote: AmoMetadataParser.AmoAddonInfo?, val updateAvailable: Boolean, val error: String?)

    fun shouldRunStartupCheck(): Boolean = store.shouldRunStartupCheck(System.currentTimeMillis())

    /** 查询所有可在线更新扩展的最新版本。 */
    fun checkForUpdates(manual: Boolean, done: ((List<CheckOutcome>, String?) -> Unit)? = null) {
        if (checking) { done?.invoke(emptyList(), "正在检查更新，请稍候"); return }
        checking = true
        notifyChanged()
        refreshInstalled {
            val snapshot = installed
            io.execute {
                val outcomes = ArrayList<CheckOutcome>()
                var networkError: String? = null
                for (b in bundled.filter { it.kind == Kind.AMO }) {
                    val current = snapshot[b.id]?.metaData?.version ?: b.bundledVersion
                    try {
                        val body = httpsGetText(AmoMetadataParser.metadataUrl(b.amoSlug ?: b.id))
                        when (val r = AmoMetadataParser.parse(body, b.id)) {
                            is AmoMetadataParser.Result.Error -> outcomes.add(CheckOutcome(b.id, b.name, current, null, false, r.message))
                            is AmoMetadataParser.Result.Ok -> {
                                val newer = ExtensionVersionComparator.isNewer(r.info.version, current)
                                val compatible = AmoMetadataParser.isCompatible(r.info, GECKO_VERSION)
                                val err = if (newer && !compatible) "新版本 ${r.info.version} 与当前浏览器内核不兼容" else null
                                outcomes.add(CheckOutcome(b.id, b.name, current, r.info, newer && compatible, err))
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "update check failed for ${b.id}", e)
                        val msg = friendlyNetworkError(e)
                        networkError = msg
                        outcomes.add(CheckOutcome(b.id, b.name, current, null, false, msg))
                    }
                }
                main.post {
                    checking = false
                    val anySuccess = outcomes.any { it.remote != null }
                    if (anySuccess) {
                        store.lastCheckAt = System.currentTimeMillis()
                        val updates = outcomes.filter { it.updateAvailable && it.remote != null }.associate { it.id to it.remote!!.version }
                        // 查询失败的扩展保留之前已知的可用更新
                        val merged = HashMap(availableUpdates.filterKeys { id -> outcomes.none { it.id == id && it.remote != null } })
                        merged.putAll(updates)
                        availableUpdates = merged.filter { (id, v) ->
                            val cur = installed[id]?.metaData?.version ?: bundledById(id)?.bundledVersion
                            cur != null && ExtensionVersionComparator.isNewer(v, cur)
                        }
                        store.setAvailableUpdates(availableUpdates)
                    }
                    lastCheckMessage = when {
                        !anySuccess -> networkError ?: outcomes.firstOrNull()?.error ?: "检查更新失败"
                        availableUpdates.isNotEmpty() -> "发现 ${availableUpdates.size} 个扩展可更新"
                        else -> "所有扩展均为最新版本"
                    }
                    Log.i(TAG, "update check (manual=$manual): $lastCheckMessage")
                    notifyChanged()
                    done?.invoke(outcomes, if (anySuccess) null else lastCheckMessage)
                }
            }
        }
    }

    // ------------------------------------------------------------ update install

    class OperationResult(val success: Boolean, val message: String, val extension: WebExtension? = null, val alreadyUpToDate: Boolean = false)

    private class UpdateException(message: String) : Exception(message)

    /** 下载并安装指定扩展的最新版本。 */
    fun updateExtension(id: String, progress: (String) -> Unit, done: (OperationResult) -> Unit) {
        val b = bundledById(id)
        if (b == null || b.kind != Kind.AMO) { done(OperationResult(false, "该扩展不支持在线更新")); return }
        if (busy.containsKey(id)) { done(OperationResult(false, "该扩展正在更新中")); return }
        busy[id] = "正在获取版本信息…"
        progress(busy[id]!!)
        notifyChanged()
        io.execute {
            var tmp: File? = null
            try {
                val body = httpsGetText(AmoMetadataParser.metadataUrl(b.amoSlug ?: b.id))
                val info = when (val r = AmoMetadataParser.parse(body, b.id)) {
                    is AmoMetadataParser.Result.Error -> throw UpdateException(r.message)
                    is AmoMetadataParser.Result.Ok -> r.info
                }
                val current = installedOnMain(id)?.metaData?.version ?: b.bundledVersion
                if (!ExtensionVersionComparator.isNewer(info.version, current)) {
                    main.post {
                        busy.remove(id)
                        availableUpdates = availableUpdates - id
                        store.setAvailableUpdates(availableUpdates)
                        notifyChanged()
                        done(OperationResult(false, "已是最新版本（v$current）", alreadyUpToDate = true))
                    }
                    return@execute
                }
                if (!AmoMetadataParser.isCompatible(info, GECKO_VERSION)) {
                    throw UpdateException("新版本 ${info.version} 与当前浏览器内核不兼容")
                }
                postProgress(id, "正在下载 ${info.version}…", progress)
                tmp = File(cacheDir, "download-${System.nanoTime()}.tmp")
                httpsDownload(info.fileUrl, tmp!!)
                postProgress(id, "正在校验…", progress)
                if (!XpiInspector.sha256Matches(tmp!!, info.sha256)) throw UpdateException("文件校验失败（SHA-256 不一致），已保留当前版本")
                if (info.size > 0 && tmp!!.length() != info.size) throw UpdateException("文件大小与扩展商店记录不一致，已保留当前版本")
                val manifest = when (val r = XpiInspector.inspect(tmp!!)) {
                    is XpiInspector.InspectResult.Error -> throw UpdateException(r.message)
                    is XpiInspector.InspectResult.Ok -> r.manifest
                }
                if (!XpiInspector.idMatches(manifest, b.id)) throw UpdateException("扩展包 ID 与目标扩展不一致，已拒绝安装")
                if (manifest.version != null && ExtensionVersionComparator.compare(manifest.version, info.version) != 0) {
                    throw UpdateException("扩展包版本与扩展商店记录不一致，已拒绝安装")
                }
                val target = File(cacheDir, "${XpiInspector.safeFileId(b.id)}-${XpiInspector.safeVersionForFile(info.version)}.xpi")
                if (target.exists()) target.delete()
                if (!tmp!!.renameTo(target)) {
                    tmp!!.copyTo(target, overwrite = true)
                    tmp!!.delete()
                }
                tmp = null
                main.post {
                    busy[id] = "正在安装…"
                    progress("正在安装…")
                    notifyChanged()
                    installVerified(target, b.id, info.version, ExtensionUpdateStateStore.Source.ONLINE) { result ->
                        busy.remove(id)
                        if (result.success) {
                            availableUpdates = availableUpdates - id
                            store.setAvailableUpdates(availableUpdates)
                            cleanupCache(b.id, target)
                        }
                        notifyChanged()
                        done(result)
                    }
                }
            } catch (e: Exception) {
                tmp?.delete()
                Log.w(TAG, "update ${b.id} failed", e)
                val msg = if (e is UpdateException) e.message ?: "更新失败" else friendlyNetworkError(e)
                main.post {
                    busy.remove(id)
                    notifyChanged()
                    done(OperationResult(false, msg))
                }
            }
        }
    }

    private fun postProgress(id: String, text: String, progress: (String) -> Unit) {
        main.post {
            busy[id] = text
            progress(text)
            notifyChanged()
        }
    }

    private fun installedOnMain(id: String): WebExtension? = installed[id]

    /** 在主线程安装已校验的 .xpi。 */
    private fun installVerified(
        file: File,
        expectedId: String?,
        expectedVersion: String?,
        source: ExtensionUpdateStateStore.Source,
        done: (OperationResult) -> Unit,
    ) {
        val before = expectedId?.let { installed[it] }
        val preExistingIds = installed.keys.toSet()
        acquireExpectedPrompt(expectedId)
        var released = false
        fun releaseOnce() {
            if (!released) {
                released = true
                releaseExpectedPrompt(expectedId)
            }
        }
        val installResult = try {
            controller.install(Uri.fromFile(file).toString())
        } catch (e: Exception) {
            releaseOnce()
            Log.w(TAG, "install threw synchronously for $expectedId", e)
            done(OperationResult(false, "安装失败：${e.message ?: "无法发起安装"}"))
            return
        }
        installResult.accept({ ext ->
            main.post {
                releaseOnce()
                if (ext == null) { done(OperationResult(false, "安装失败（返回空）")); return@post }
                if (expectedId != null && ext.id != expectedId) {
                    Log.w(TAG, "installed extension id mismatch: expected=$expectedId actual=${ext.id}")
                    if (ext.id !in preExistingIds) {
                        controller.uninstall(ext).accept(
                            { main.post { refreshInstalled { done(OperationResult(false, "安装结果的扩展 ID 不一致，已清理异常包")) } } },
                            { main.post { refreshInstalled { done(OperationResult(false, "安装结果的扩展 ID 不一致")) } } },
                        )
                    } else {
                        refreshInstalled { done(OperationResult(false, "安装结果的扩展 ID 不一致")) }
                    }
                    return@post
                }
                val v = ext.metaData.version ?: expectedVersion ?: "0"
                if (expectedVersion != null && ExtensionVersionComparator.compare(v, expectedVersion) != 0) {
                    Log.w(TAG, "installed version $v differs from expected $expectedVersion")
                }
                if (before != null && !before.metaData.enabled && ext.metaData.enabled) {
                    controller.disable(ext, WebExtensionController.EnableSource.APP).accept({}, {})
                }
                store.put(ExtensionUpdateStateStore.Record(ext.id, v, System.currentTimeMillis(), source))
                controller.setAllowedInPrivateBrowsing(ext, true).accept({}, {})
                Log.i(TAG, "installed ${ext.id} version=$v builtIn=${ext.isBuiltIn} source=$source")
                refreshInstalled {
                    onExtensionChanged?.invoke(ext.id)
                    done(OperationResult(true, "已安装 ${ext.metaData.name ?: ext.id} $v", ext))
                }
            }
        }, { err ->
            main.post {
                releaseOnce()
                Log.w(TAG, "install failed for $expectedId", err)
                refreshInstalled { done(OperationResult(false, "安装失败：${installErrorText(err)}，已保留当前版本")) }
            }
        })
    }

    private fun installErrorText(err: Throwable?): String {
        val e = err as? WebExtension.InstallException ?: return err?.message ?: "未知错误"
        return when (e.code) {
            WebExtension.InstallException.ErrorCodes.ERROR_SIGNEDSTATE_REQUIRED -> "扩展未签名，无法安装"
            WebExtension.InstallException.ErrorCodes.ERROR_CORRUPT_FILE -> "扩展文件已损坏"
            WebExtension.InstallException.ErrorCodes.ERROR_INCOMPATIBLE -> "扩展与当前浏览器内核不兼容"
            WebExtension.InstallException.ErrorCodes.ERROR_BLOCKLISTED -> "扩展已被列入阻止名单"
            WebExtension.InstallException.ErrorCodes.ERROR_UNSUPPORTED_ADDON_TYPE -> "不支持的扩展类型"
            WebExtension.InstallException.ErrorCodes.ERROR_USER_CANCELED -> "安装已取消"
            WebExtension.InstallException.ErrorCodes.ERROR_FILE_ACCESS -> "无法读取扩展文件"
            WebExtension.InstallException.ErrorCodes.ERROR_NETWORK_FAILURE -> "网络错误"
            else -> "错误代码 ${e.code}"
        }
    }

    // ------------------------------------------------------------ local import

    data class StagedLocalXpi(
        val file: File,
        val manifest: XpiInspector.ManifestInfo,
        val id: String,
        val version: String,
        val overridesBuiltInName: String?,
    )

    /** 第一步：校验本地 .xpi 并暂存，返回清单信息供用户确认后再安装。 */
    fun stageLocalImport(input: InputStream, done: (StagedLocalXpi?, String?) -> Unit) {
        if (importing) { done(null, "正在导入，请稍候"); return }
        importing = true
        notifyChanged()
        io.execute {
            var tmp: File? = null
            try {
                tmp = File(cacheDir, "import-${System.nanoTime()}.tmp")
                input.use { src ->
                    tmp!!.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = src.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > ExtensionDownloadPolicy.MAX_BYTES) throw UpdateException("扩展文件超过 50 MB，已拒绝")
                            out.write(buf, 0, n)
                        }
                    }
                }
                val manifest = when (val r = XpiInspector.inspect(tmp!!)) {
                    is XpiInspector.InspectResult.Error -> throw UpdateException(r.message)
                    is XpiInspector.InspectResult.Ok -> r.manifest
                }
                val id = manifest.id ?: throw UpdateException("manifest.json 中没有扩展 ID，无法安装")
                val version = manifest.version ?: "0"
                val existing = installedOnMain(id)
                if (existing != null && ExtensionVersionComparator.compare(version, existing.metaData.version ?: "0") < 0) {
                    throw UpdateException("所选文件版本（$version）低于已安装版本（${existing.metaData.version}），不允许降级")
                }
                val target = File(cacheDir, "${XpiInspector.safeFileId(id)}-${XpiInspector.safeVersionForFile(version)}-local.xpi")
                if (target.exists()) target.delete()
                if (!tmp!!.renameTo(target)) { tmp!!.copyTo(target, overwrite = true); tmp!!.delete() }
                tmp = null
                val staged = StagedLocalXpi(
                    file = target,
                    manifest = manifest,
                    id = id,
                    version = version,
                    overridesBuiltInName = bundledById(id)?.name,
                )
                main.post { done(staged, null) }
            } catch (e: Exception) {
                tmp?.delete()
                Log.w(TAG, "local import stage failed", e)
                val msg = if (e is UpdateException) e.message ?: "导入失败" else "读取所选文件失败"
                main.post {
                    importing = false
                    notifyChanged()
                    done(null, msg)
                }
            }
        }
    }

    /** 第二步：用户确认后安装已暂存的本地 .xpi。 */
    fun confirmLocalImport(staged: StagedLocalXpi, progress: (String) -> Unit, done: (OperationResult) -> Unit) {
        progress("正在安装…")
        installVerified(staged.file, staged.id, staged.version, ExtensionUpdateStateStore.Source.LOCAL) { result ->
            importing = false
            notifyChanged()
            done(result)
        }
    }

    /** 用户取消本地导入时清理暂存文件。 */
    fun cancelLocalImport(staged: StagedLocalXpi) {
        staged.file.delete()
        importing = false
        notifyChanged()
    }

    fun importLocal(input: InputStream, progress: (String) -> Unit, done: (OperationResult) -> Unit) {
        if (importing) { done(OperationResult(false, "正在导入，请稍候")); return }
        importing = true
        notifyChanged()
        io.execute {
            var tmp: File? = null
            try {
                tmp = File(cacheDir, "import-${System.nanoTime()}.tmp")
                input.use { src ->
                    tmp!!.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = src.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > ExtensionDownloadPolicy.MAX_BYTES) throw UpdateException("扩展文件超过 50 MB，已拒绝")
                            out.write(buf, 0, n)
                        }
                    }
                }
                val manifest = when (val r = XpiInspector.inspect(tmp!!)) {
                    is XpiInspector.InspectResult.Error -> throw UpdateException(r.message)
                    is XpiInspector.InspectResult.Ok -> r.manifest
                }
                val id = manifest.id ?: throw UpdateException("manifest.json 中没有扩展 ID，无法安装")
                val version = manifest.version ?: "0"
                val existing = installedOnMain(id)
                if (existing != null && ExtensionVersionComparator.compare(version, existing.metaData.version ?: "0") < 0) {
                    throw UpdateException("所选文件版本（$version）低于已安装版本（${existing.metaData.version}），不允许降级")
                }
                val target = File(cacheDir, "${XpiInspector.safeFileId(id)}-${XpiInspector.safeVersionForFile(version)}-local.xpi")
                if (target.exists()) target.delete()
                if (!tmp!!.renameTo(target)) { tmp!!.copyTo(target, overwrite = true); tmp!!.delete() }
                tmp = null
                main.post {
                    progress("正在安装…")
                    installVerified(target, id, version, ExtensionUpdateStateStore.Source.LOCAL) { result ->
                        importing = false
                        notifyChanged()
                        done(result)
                    }
                }
            } catch (e: Exception) {
                tmp?.delete()
                Log.w(TAG, "local import failed", e)
                val msg = if (e is UpdateException) e.message ?: "导入失败" else "读取所选文件失败"
                main.post {
                    importing = false
                    notifyChanged()
                    done(OperationResult(false, msg))
                }
            }
        }
    }

    // ------------------------------------------------------------ enable / disable / restore

    fun setEnabled(ext: WebExtension, enable: Boolean, done: (WebExtension?) -> Unit) {
        val r = if (enable) controller.enable(ext, WebExtensionController.EnableSource.APP)
        else controller.disable(ext, WebExtensionController.EnableSource.APP)
        r.accept({ e -> main.post { refreshInstalled {
            onExtensionChanged?.invoke(ext.id)
            done(e)
        } } }, { err ->
            Log.w(TAG, "toggle ${ext.id} failed", err)
            main.post { done(null) }
        })
    }

    fun canRestoreBuiltIn(id: String): Boolean {
        if (bundledById(id) == null) return false
        val ext = installed[id] ?: return false
        return !ext.isBuiltIn
    }

    /** 卸载普通扩展副本并重新加载 APK 内置版本。 */
    fun restoreBuiltIn(id: String, done: (OperationResult) -> Unit) {
        val b = bundledById(id) ?: run { done(OperationResult(false, "该扩展没有内置版本")); return }
        val ext = installed[id]
        if (ext == null || ext.isBuiltIn) { done(OperationResult(false, "当前已是内置版本")); return }
        controller.uninstall(ext).accept({
            main.post {
                store.remove(id)
                controller.ensureBuiltIn(b.uri, b.id).accept({ restored ->
                    main.post {
                        refreshInstalled {
                            onExtensionChanged?.invoke(b.id)
                            done(OperationResult(true, "已恢复内置版本 ${restored?.metaData?.version ?: b.bundledVersion}", restored))
                        }
                    }
                }, { err ->
                    Log.w(TAG, "restore built-in ${b.id} failed", err)
                    main.post { refreshInstalled { done(OperationResult(false, "恢复内置版本失败")) } }
                })
            }
        }, { err ->
            Log.w(TAG, "uninstall regular ${b.id} failed", err)
            main.post { done(OperationResult(false, "无法移除已更新的扩展")) }
        })
    }

    /** 卸载用户本地导入的非内置扩展。 */
    fun uninstallUserExtension(id: String, done: (OperationResult) -> Unit) {
        val ext = installed[id]
        if (ext == null || ext.isBuiltIn || bundledById(id) != null) { done(OperationResult(false, "该扩展无法卸载")); return }
        controller.uninstall(ext).accept({
            main.post {
                store.remove(id)
                refreshInstalled {
                    onExtensionChanged?.invoke(id)
                    done(OperationResult(true, "已卸载"))
                }
            }
        }, { _ ->
            main.post { done(OperationResult(false, "卸载失败")) }
        })
    }

    private fun cleanupCache(id: String, keep: File) {
        val prefix = XpiInspector.safeFileId(id) + "-"
        cacheDir.listFiles()?.forEach { f ->
            if (f.name.startsWith(prefix) && f.absolutePath != keep.absolutePath) f.delete()
        }
    }

    // ------------------------------------------------------------ network

    private class NetworkException(message: String) : IOException(message)

    private fun friendlyNetworkError(e: Exception): String = when (e) {
        is NetworkException -> e.message ?: "网络错误"
        is java.net.UnknownHostException -> "无法连接扩展商店，请检查网络"
        is java.net.SocketTimeoutException -> "连接扩展商店超时"
        is javax.net.ssl.SSLException -> "安全连接失败"
        else -> "网络错误：${e.message ?: e.javaClass.simpleName}"
    }

    private fun openFollowingHttpsRedirects(url: String): HttpURLConnection {
        var current = url
        var redirects = 0
        while (true) {
            if (!ExtensionDownloadPolicy.isHttpsUrl(current)) throw NetworkException("仅允许 HTTPS 地址，已拒绝")
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("Accept", "*/*")
                setRequestProperty("User-Agent", "JmanBrowser-ExtensionUpdater")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                when (val r = ExtensionDownloadPolicy.checkRedirect(current, location, redirects)) {
                    is ExtensionDownloadPolicy.RedirectCheck.Reject -> throw NetworkException(r.reason)
                    is ExtensionDownloadPolicy.RedirectCheck.Next -> { current = r.url; redirects++ }
                }
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw NetworkException(if (code == 404) "扩展商店中未找到该扩展" else "扩展商店返回 HTTP $code")
            }
            return conn
        }
    }

    private fun httpsGetText(url: String): String {
        val conn = openFollowingHttpsRedirects(url)
        try {
            val len = conn.contentLengthLong
            if (len > 5L * 1024 * 1024) throw NetworkException("扩展商店返回的数据过大")
            return conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > 5 * 1024 * 1024) throw NetworkException("扩展商店返回的数据过大")
                    out.write(buf, 0, n)
                }
                out.toString("UTF-8")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpsDownload(url: String, dest: File) {
        val conn = openFollowingHttpsRedirects(url)
        try {
            val len = conn.contentLengthLong
            if (len > ExtensionDownloadPolicy.MAX_BYTES) throw NetworkException("扩展文件超过 50 MB，已拒绝")
            conn.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > ExtensionDownloadPolicy.MAX_BYTES) throw NetworkException("扩展文件超过 50 MB，已拒绝")
                        out.write(buf, 0, n)
                    }
                    if (total == 0L) throw NetworkException("下载的扩展文件为空")
                }
            }
        } catch (e: Exception) {
            dest.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }
}
