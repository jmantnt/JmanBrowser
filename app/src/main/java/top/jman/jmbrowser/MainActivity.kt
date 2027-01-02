package top.jman.jmbrowser

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.Html
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.media.AudioManager
import android.view.ViewGroup
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoPreferenceController
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import org.mozilla.geckoview.WebRequestError
import java.io.File
import java.net.URLEncoder

class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "JMBrowser"
        private const val EXT_TAG = "JMBrowserExt"
        const val HOME_URL = "resource://android/assets/home.html"
        private const val UBO_ID = "uBlock0@raymondhill.net"
        private const val UBO_URI = "resource://android/assets/extensions/ublock0/"
        private const val VG_ID = "video-gestures@jmbrowser.example"
        private const val VG_URI = "resource://android/assets/extensions/video-gestures/"
        private const val VG_NATIVE_APP = "jmanVideoGestures"
        private const val VIDEO_TAG = "JMBrowserVideo"
        private lateinit var runtime: GeckoRuntime
        private var runtimeReady = false
    }

    class Tab(val id: Int, val session: GeckoSession, val view: PicoGeckoView) {
        var title: String = "新标签页"
        var url: String = HOME_URL
        var canGoBack = false
        var canGoForward = false
        var loading = false
        var desktop = true
        var crashed = false
        var videoPort: WebExtension.Port? = null
        var videoBounds: VideoGestureStateMachine.VideoBounds = VideoGestureStateMachine.VideoBounds()
        var topVideoPort: WebExtension.Port? = null
        val videoFrames = LinkedHashMap<WebExtension.Port, VideoGestureStateMachine.VideoBounds>()
    }

    data class Bookmark(val title: String, val url: String)

    private val tabs = mutableListOf<Tab>()
    private var currentIndex = -1
    private var nextTabId = 1
    private val current: Tab? get() = tabs.getOrNull(currentIndex)

    private lateinit var chrome: View
    private lateinit var tabStrip: LinearLayout
    private lateinit var tabScroll: HorizontalScrollView
    private lateinit var webContainer: FrameLayout
    private lateinit var addressBar: EditText
    private lateinit var progress: ProgressBar
    private lateinit var btnBack: TextView
    private lateinit var btnForward: TextView
    private lateinit var btnReload: TextView
    private lateinit var btnBookmark: TextView
    private lateinit var btnShield: TextView
    private lateinit var btnDesktop: TextView
    private lateinit var btnExitFullscreen: TextView
    private lateinit var btnVideoFullscreen: TextView
    private lateinit var videoGestureHud: VideoGestureHudView

    private val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
    private val videoGestureSm = VideoGestureStateMachine()
    private lateinit var picoHandBridge: PicoHandTrackingBridge
    private var videoGesturesEnabled = true
    private var videoGesturesExt: WebExtension? = null
    private var lastAppliedVolumeStep = -1
    private val hideVideoFsPillRunnable = Runnable {
        if (::btnVideoFullscreen.isInitialized) btnVideoFullscreen.visibility = View.GONE
    }

    private val prefs by lazy { getSharedPreferences("jmbrowser", MODE_PRIVATE) }
    private var picoCompat = true
    private var defaultDesktop = true
    private var zoomPercent = 100
    private var searchEngine = "baidu"
    private var fullscreen = false

    private val bookmarks = mutableListOf<Bookmark>()

    // uBlock Origin state
    private var ubo: WebExtension? = null
    private var uboStatus = "正在加载…"

    // Pending async UI requests
    private var pendingFilePrompt: GeckoSession.PromptDelegate.FilePrompt? = null
    private var pendingFileResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? = null
    private val importBookmarksLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importFirefoxBookmarks(uri)
    }
    private val singleFilePickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        completePendingFilePrompt(if (uri != null) listOf(uri) else emptyList())
    }
    private val multiFilePickerLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        completePendingFilePrompt(uris ?: emptyList())
    }
    private fun completePendingFilePrompt(uris: List<Uri>) {
        val prompt = pendingFilePrompt
        val result = pendingFileResult
        pendingFilePrompt = null
        pendingFileResult = null
        if (prompt == null || result == null) return
        if (uris.isEmpty()) {
            result.complete(prompt.dismiss())
        } else {
            try {
                if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.SINGLE) {
                    result.complete(prompt.confirm(this, uris.first()))
                } else {
                    result.complete(prompt.confirm(this, uris.toTypedArray()))
                }
            } catch (e: Exception) {
                result.complete(prompt.dismiss())
            }
        }
    }
    private val androidPermLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        onAndroidPermissionResult(grants)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        chrome = findViewById(R.id.chrome)
        tabStrip = findViewById(R.id.tabStrip)
        tabScroll = findViewById(R.id.tabScroll)
        webContainer = findViewById(R.id.webContainer)
        addressBar = findViewById(R.id.addressBar)
        progress = findViewById(R.id.progress)
        btnBack = findViewById(R.id.btnBack)
        btnForward = findViewById(R.id.btnForward)
        btnReload = findViewById(R.id.btnReload)
        btnBookmark = findViewById(R.id.btnBookmark)
        btnShield = findViewById(R.id.btnShield)
        btnDesktop = findViewById(R.id.btnDesktop)
        btnExitFullscreen = findViewById(R.id.btnExitFullscreen)
        btnVideoFullscreen = findViewById(R.id.btnVideoFullscreen)
        videoGestureHud = findViewById(R.id.videoGestureHud)

        picoCompat = prefs.getBoolean("picoCompat", true)
        videoGesturesEnabled = prefs.getBoolean("videoGestures", true)
        videoGestureSm.enabled = videoGesturesEnabled
        picoHandBridge = PicoHandTrackingBridge(this) {
            runOnUiThread { toggleCurrentVideoFullscreen("握拳松开") }
        }
        picoHandBridge.probe()
        defaultDesktop = prefs.getBoolean("desktop", true)
        zoomPercent = prefs.getInt("zoom", 100)
        searchEngine = normalizeSearchEngine(prefs.getString("search", "baidu"))
        loadBookmarks()

        setupRuntime()
        setupUi()

        val incoming = intent?.data?.toString()?.takeIf { BrowserSecurityHelper.isAllowedExternalIntentUrl(it) }
        addTab(incoming ?: HOME_URL, select = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val u = intent.data?.toString()?.takeIf { BrowserSecurityHelper.isAllowedExternalIntentUrl(it) }
        if (u != null) addTab(u, select = true)
    }

    // ---------------------------------------------------------------- runtime

    private fun setupRuntime() {
        if (!runtimeReady) {
            val cb = ContentBlocking.Settings.Builder()
                .enhancedTrackingProtectionLevel(ContentBlocking.EtpLevel.STRICT)
                .antiTracking(ContentBlocking.AntiTracking.DEFAULT or ContentBlocking.AntiTracking.STP)
                .build()
            val settings = GeckoRuntimeSettings.Builder()
                .javaScriptEnabled(true)
                .consoleOutput(true)
                .aboutConfigEnabled(true)
                .remoteDebuggingEnabled(false)
                .preferredColorScheme(GeckoRuntimeSettings.COLOR_SCHEME_DARK)
                .contentBlocking(cb)
                .forceUserScalableEnabled(true)
                .build()
            runtime = GeckoRuntime.create(applicationContext, settings)
            runtimeReady = true
        }
        // GeckoRuntime 是进程级单例，Activity 重建时必须重新绑定扩展管理器、回调与扩展代理。
        extensionManager = ExtensionUpdateManager.get(this)
        extensionManager.attach(runtime.webExtensionController)
        extensionManager.setOnExtensionChanged(this) { id ->
            if (!isFinishing && !isDestroyed) rebindExtension(id)
        }
        startupExtensionsPending = 4
        installUBlock()
        installImmersiveTranslate()
        installYoutubeScroll()
        installVideoGestures()
        applyZoomPref()
    }


    private var videoGesturesReadyHandler: ((WebExtension?) -> Unit)? = null
    private var youtubeScrollReadyHandler: ((WebExtension?) -> Unit)? = null
    private var immersiveReadyHandler: ((WebExtension?) -> Unit)? = null

    private fun onStartupExtensionSettled() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (startupExtensionsPending <= 0) return@runOnUiThread
            startupExtensionsPending--
            if (startupExtensionsPending == 0) scheduleStartupExtensionCheck()
        }
    }

    /** 启动后静默检查扩展更新：每 6 小时最多一次，后台执行，不打断浏览。 */
    private fun scheduleStartupExtensionCheck() {
        if (!::extensionManager.isInitialized) return
        if (!extensionManager.shouldRunStartupCheck()) {
            updateMenuBadge()
            return
        }
        window.decorView.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            extensionManager.checkForUpdates(manual = false) { _, _ -> updateMenuBadge() }
        }, 8000)
    }

    private fun updateMenuBadge() {
        if (!::extensionManager.isInitialized) return
        val btn = findViewById<TextView>(R.id.btnMenu) ?: return
        val hasUpdates = extensionManager.availableUpdates.isNotEmpty()
        btn.text = if (hasUpdates) "⚙•" else "⚙"
        btn.setTextColor(ContextCompat.getColor(this, if (hasUpdates) R.color.accent_orange else R.color.text))
    }

    /** 扩展被在线更新、本地导入、恢复内置版本或启停后，重新绑定对应的扩展实例。 */
    private fun rebindExtension(id: String) {
        if (isFinishing || isDestroyed) return
        extensionManager.refreshInstalled {
            if (isFinishing || isDestroyed) return@refreshInstalled
            val ext = extensionManager.installed[id]
            Log.i(EXT_TAG, "rebind $id -> version=${ext?.metaData?.version} builtIn=${ext?.isBuiltIn} enabled=${ext?.metaData?.enabled}")
            if (ext != null) {
                when (id) {
                    UBO_ID -> {
                        ubo = ext
                        ext.setTabDelegate(object : WebExtension.TabDelegate {
                            override fun onNewTab(extension: WebExtension, details: WebExtension.CreateTabDetails): GeckoResult<GeckoSession>? {
                                val url = details.url ?: HOME_URL
                                val session = runOnUiThreadSync { addTab(url, select = details.active ?: true, loadUrl = false, openSession = false).session }
                                return GeckoResult.fromValue(session)
                            }
                        })
                        uboStatus = if (ext.metaData.enabled) "已启用" else "已停用"
                        updateShield()
                    }
                    "{5efceaa7-f3a2-4e59-a54b-85319448e305}" -> {
                        immersiveEnabledOverride = null
                        immersiveReadyHandler?.invoke(ext)
                    }
                    "youtube-scroll@jmbrowser.example" -> youtubeScrollReadyHandler?.invoke(ext)
                    VG_ID -> {
                        tabs.forEach { it.videoPort = null; it.topVideoPort = null; it.videoFrames.clear() }
                        videoGesturesReadyHandler?.invoke(ext)
                    }
                }
            }
            updateMenuBadge()
        }
    }

    private val importExtensionLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && ::extensionManager.isInitialized) {
            extensionDialog?.onImportPicked(uri)
        }
    }

    private var extensionDialog: ExtensionManagerDialog? = null

    private fun showExtensionManager() {
        val dialog = ExtensionManagerDialog(
            activity = this,
            manager = extensionManager,
            pickXpi = {
                try {
                    importExtensionLauncher.launch(arrayOf("*/*"))
                } catch (e: Exception) {
                    toast("无法打开文件选择器")
                }
            },
            onChanged = { updateMenuBadge() },
        )
        extensionDialog = dialog
        dialog.show()
    }

    private lateinit var extensionManager: ExtensionUpdateManager
    private var startupExtensionsPending = 4

    /** 启动时先等扩展更新状态判断完成，再决定是否加载 APK 内置版本。 */
    private fun installUBlock() {
        val b = extensionManager.bundledById(UBO_ID)!!
        extensionManager.prepareStartup(b) { useBuiltIn, kept ->
            if (!useBuiltIn && kept != null) {
                Log.i(EXT_TAG, "uBlock Origin: keeping updated version ${kept.metaData.version}")
                onUboReady(kept)
            } else {
                installUBlockBuiltIn()
            }
        }
    }

    private fun installUBlockBuiltIn() {
        val b = extensionManager.bundledById(UBO_ID)!!
        extensionManager.ensureOrRefreshBuiltIn(
            b,
            onReady = { ext -> if (!isFinishing && !isDestroyed) onUboReady(ext) },
            onError = { err2 ->
                Log.e(EXT_TAG, "uBlock Origin install FAILED", err2)
                if (!isFinishing && !isDestroyed) {
                    uboStatus = "安装失败: ${err2?.message ?: err2}"
                    updateShield()
                    onStartupExtensionSettled()
                }
            },
        )
    }

    private fun onUboReady(ext: WebExtension?) {
        onStartupExtensionSettled()
        if (ext == null) {
            uboStatus = "安装失败（返回空）"
            updateShield()
            return
        }
        ubo = ext
        ext.setTabDelegate(object : WebExtension.TabDelegate {
            override fun onNewTab(extension: WebExtension, details: WebExtension.CreateTabDetails): GeckoResult<GeckoSession>? {
                val url = details.url ?: HOME_URL
                // Views must be created on the UI thread; Gecko needs the session returned promptly.
                val session = runOnUiThreadSync { addTab(url, select = details.active ?: true, loadUrl = false, openSession = false).session }
                return GeckoResult.fromValue(session)
            }
        })
        val controller = runtime.webExtensionController
        if (!ext.metaData.enabled && !prefs.getBoolean("uboDisabledByUser", false)) {
            controller.enable(ext, WebExtensionController.EnableSource.APP).accept({ e ->
                ubo = e ?: ext
                Log.i(EXT_TAG, "uBlock Origin re-enabled")
            }, { })
        }
        controller.setAllowedInPrivateBrowsing(ext, true).accept({ e ->
            if (e != null) ubo = e
            Log.i(EXT_TAG, "uBlock Origin allowed in private browsing")
        }, { err -> Log.w(EXT_TAG, "setAllowedInPrivateBrowsing failed", err) })
        uboStatus = if (ext.metaData.enabled || !prefs.getBoolean("uboDisabledByUser", false)) "已启用" else "已停用"
        Log.i(EXT_TAG, "uBlock Origin ready: id=${ext.id} version=${ext.metaData.version} enabled=${ext.metaData.enabled} builtIn=${ext.isBuiltIn} options=${ext.metaData.optionsPageUrl} base=${ext.metaData.baseUrl}")
        updateShield()
    }

    private fun uboActive(): Boolean = ubo?.let { it.metaData.enabled } ?: false

    private fun updateShield() {
        val active = uboActive()
        btnShield.text = if (active) "🛡 uBO" else "uBO"
        btnShield.setBackgroundResource(if (active) R.drawable.bg_shield_on else R.drawable.bg_shield_off)
        btnShield.setTextColor(ContextCompat.getColor(this, if (active) R.color.shield_on else R.color.shield_off))
    }

    // ---------------------------------------------------------------- UI

    private fun setupUi() {
        findViewById<View>(R.id.btnNewTab).setOnClickListener { addTab(HOME_URL, select = true) }
        btnBack.setOnClickListener { current?.session?.goBack() }
        btnForward.setOnClickListener { current?.session?.goForward() }
        btnReload.setOnClickListener {
            val t = current ?: return@setOnClickListener
            if (t.loading) t.session.stop() else t.session.reload()
        }
        findViewById<View>(R.id.btnHome).setOnClickListener { current?.session?.loadUri(HOME_URL) }
        btnBookmark.setOnClickListener { toggleBookmark() }
        findViewById<View>(R.id.btnBookmarks).setOnClickListener { showBookmarks() }
        btnShield.setOnClickListener { showUboDialog() }
        btnDesktop.setOnClickListener { toggleDesktop() }
        findViewById<View>(R.id.btnMenu).setOnClickListener { showMenu() }
        findViewById<View>(R.id.btnDownloads).setOnClickListener { BrowserDownloads.get(this).show(this) }
        findViewById<View>(R.id.btnTranslate).setOnClickListener { showImmersiveDialog() }
        btnExitFullscreen.setOnClickListener { current?.session?.exitFullScreen() }
        btnVideoFullscreen.setOnClickListener { toggleCurrentVideoFullscreen("快捷按钮") }

        addressBar.setOnEditorActionListener { _, actionId, event ->
            val enter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_SEARCH || enter
            ) {
                if (event == null || event.action == KeyEvent.ACTION_DOWN) submitAddress()
                true
            } else false
        }
        addressBar.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                addressBar.post { addressBar.selectAll() }
            } else {
                updateAddressBar()
            }
        }
        updateShield()
    }

    private fun submitAddress() {
        val text = addressBar.text.toString().trim()
        if (text.isEmpty()) return
        val url = normalizeInput(text)
        current?.session?.loadUri(url)
        hideKeyboard()
        current?.view?.requestFocus()
    }

    private fun normalizeInput(input: String): String {
        val s = input.trim()
        val lower = s.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("about:") ||
            lower.startsWith("resource://") || lower.startsWith("moz-extension://") || lower.startsWith("file://") ||
            lower.startsWith("data:")
        ) return s
        val looksLikeUrl = !s.contains(" ") && (s.contains(".") || lower.startsWith("localhost") ||
            Regex("^\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?(/.*)?$").matches(s))
        if (looksLikeUrl) return "https://$s"
        val q = URLEncoder.encode(s, "UTF-8")
        return when (searchEngine) {
            "sogou" -> "https://www.sogou.com/web?query=$q"
            "so360" -> "https://www.so.com/s?q=$q"
            else -> "https://www.baidu.com/s?wd=$q"
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(addressBar.windowToken, 0)
        addressBar.clearFocus()
    }

    private fun displayUrl(url: String): String = if (url == HOME_URL || url == "about:blank") "" else url

    private fun updateAddressBar() {
        val t = current ?: return
        if (!addressBar.hasFocus()) addressBar.setText(displayUrl(t.url))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun renderTabs() {
        tabStrip.removeAllViews()
        tabs.forEachIndexed { index, tab ->
            val pill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_tab)
                isSelected = index == currentIndex
                layoutParams = LinearLayout.LayoutParams(dp(230), dp(44)).also {
                    it.marginStart = dp(4); it.marginEnd = dp(4)
                }
                setPadding(dp(14), 0, dp(2), 0)
            }
            val title = TextView(this).apply {
                text = tab.title.ifBlank { "新标签页" }
                setTextColor(ContextCompat.getColor(this@MainActivity, if (index == currentIndex) R.color.text else R.color.text_dim))
                textSize = 16f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { selectTab(index) }
            }
            val close = TextView(this).apply {
                text = "×"
                textSize = 24f
                gravity = android.view.Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
                setBackgroundResource(R.drawable.bg_button)
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(40)).also { it.marginEnd = dp(2) }
                contentDescription = "关闭标签页"
                setOnClickListener { closeTab(tabs.indexOf(tab)) }
            }
            pill.addView(title)
            pill.addView(close)
            pill.setOnClickListener { selectTab(index) }
            tabStrip.addView(pill)
        }
        tabScroll.post {
            val child = tabStrip.getChildAt(currentIndex)
            if (child != null) tabScroll.smoothScrollTo(child.left - dp(8), 0)
        }
    }

    private fun updateNavState() {
        val t = current
        btnBack.alpha = if (t?.canGoBack == true) 1f else 0.4f
        btnForward.alpha = if (t?.canGoForward == true) 1f else 0.4f
        btnReload.text = if (t?.loading == true) "✕" else "↻"
        val bookmarked = t != null && bookmarks.any { it.url == t.url }
        btnBookmark.text = if (bookmarked) "★" else "☆"
        btnBookmark.setTextColor(ContextCompat.getColor(this, if (bookmarked) R.color.accent_orange else R.color.text))
        val desktop = t?.desktop ?: defaultDesktop
        btnDesktop.text = if (desktop) "🖥" else "📱"
        updateAddressBar()
    }

    // ---------------------------------------------------------------- tabs

    private fun addTab(url: String, select: Boolean, loadUrl: Boolean = true, openSession: Boolean = true): Tab {
        val settings = GeckoSessionSettings.Builder()
            .useTrackingProtection(true)
            .suspendMediaWhenInactive(false)
            .userAgentMode(if (defaultDesktop) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP else GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
            .viewportMode(if (defaultDesktop) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP else GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
            .build()
        val session = GeckoSession(settings)
        val view = PicoGeckoView(this)
        view.picoTouchCompatEnabled = picoCompat
        view.visibility = View.GONE
        webContainer.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val tab = Tab(nextTabId++, session, view)
        tab.desktop = defaultDesktop
        tab.url = url
        attachDelegates(tab)
        view.videoGestureInterceptor = createVideoGestureInterceptor(tab)
        view.videoInputObserver = { action, x, y, secondary -> observeVideoInput(tab, action, x, y, secondary) }
        videoGesturesExt?.let { attachVideoGesturesToTab(tab, it) }
        // Sessions handed back to Gecko (window.open / extension tabs) must be returned unopened.
        if (openSession) session.open(runtime)
        view.setSession(session)
        tabs.add(tab)
        if (loadUrl) session.loadUri(url)
        if (select || tabs.size == 1) selectTab(tabs.size - 1) else renderTabs()
        Log.i(TAG, "tab added id=${tab.id} url=$url total=${tabs.size}")
        return tab
    }

    private fun selectTab(index: Int) {
        if (index !in tabs.indices) return
        if (fullscreen && index != currentIndex) {
            current?.session?.exitFullScreen()
            setFullscreen(false)
        }
        tabs.forEachIndexed { i, t ->
            val active = i == index
            t.view.visibility = if (active) View.VISIBLE else View.GONE
            t.session.setActive(active)
        }
        currentIndex = index
        val nowTab = current
        if (nowTab != null && nowTab.crashed) {
            recoverCrashedTab(nowTab)
        }
        videoGestureSm.onCancel()
        tabs.forEach { t -> sendVideoCommand(t, "seekHudHide") }
        videoGestureSm.updateBounds(nowTab?.videoBounds ?: VideoGestureStateMachine.VideoBounds())
        videoGestureHud.hideNow()
        btnVideoFullscreen.removeCallbacks(hideVideoFsPillRunnable)
        btnVideoFullscreen.visibility = View.GONE
        nowTab?.view?.requestFocus()
        renderTabs()
        updateNavState()
        progress.visibility = if (nowTab?.loading == true) View.VISIBLE else View.INVISIBLE
    }

    private fun recoverCrashedTab(tab: Tab) {
        tab.crashed = false
        try {
            if (!tab.session.isOpen) tab.session.open(runtime)
            tab.session.loadUri(tab.url)
        } catch (e: Exception) {
            Log.w(TAG, "recover crashed tab failed", e)
        }
    }

    private fun closeTab(index: Int) {
        if (index !in tabs.indices) return
        if (fullscreen && index == currentIndex) {
            tabs[index].session.exitFullScreen()
            setFullscreen(false)
        }
        val tab = tabs.removeAt(index)
        tab.videoPort = null
        tab.view.videoGestureInterceptor = null
        try {
            tab.view.releaseSession()
            tab.session.close()
        } catch (e: Exception) {
            Log.w(TAG, "close tab", e)
        }
        webContainer.removeView(tab.view)
        if (tabs.isEmpty()) {
            currentIndex = -1
            addTab(HOME_URL, select = true)
            return
        }
        if (index < currentIndex) currentIndex--
        else if (index == currentIndex) currentIndex = index.coerceAtMost(tabs.size - 1)
        selectTab(currentIndex)
    }

    private fun tabFor(session: GeckoSession): Tab? = tabs.firstOrNull { it.session === session }

    private fun attachDelegates(tab: Tab) {
        val s = tab.session
        s.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) {
                tab.title = if (title.isNullOrBlank()) (if (tab.url == HOME_URL) "主页" else tab.url) else title
                renderTabs()
            }
            override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                Log.i(VIDEO_TAG, "GeckoSession onFullScreen=$fullScreen current=" + (tabFor(session) === current))
                if (tabFor(session) !== current) return
                setFullscreen(fullScreen)
            }
            override fun onCloseRequest(session: GeckoSession) {
                val i = tabs.indexOfFirst { it.session === session }
                if (i >= 0) closeTab(i)
            }
            override fun onFocusRequest(session: GeckoSession) {
                val i = tabs.indexOfFirst { it.session === session }
                if (i >= 0 && i != currentIndex) selectTab(i)
            }
            override fun onCrash(session: GeckoSession) {
                Log.e(TAG, "content crashed tab=${tab.id}")
                if (tab === current) {
                    recoverCrashedTab(tab)
                } else {
                    tab.crashed = true
                }
            }
            override fun onKill(session: GeckoSession) {
                Log.w(TAG, "content killed")
                tab.crashed = true
            }
            override fun onContextMenu(session: GeckoSession, screenX: Int, screenY: Int, element: GeckoSession.ContentDelegate.ContextElement) {
                val recent = android.os.SystemClock.uptimeMillis() - videoContextEndedAt in 0L..800L
                if (videoContextTab === tab && (videoContextActive || recent)) {
                    Log.i(VIDEO_TAG, "suppressed native context menu during video interaction")
                    return
                }
                val link = element.linkUri ?: return
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(link)
                    .setItems(arrayOf("在新标签页打开", "打开", "复制链接地址")) { _, which ->
                        when (which) {
                            0 -> addTab(link, select = true)
                            1 -> session.loadUri(link)
                            2 -> {
                                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("link", link))
                                toast("已复制")
                            }
                        }
                    }.show()
            }
            override fun onExternalResponse(session: GeckoSession, response: org.mozilla.geckoview.WebResponse) {
                BrowserDownloads.get(this@MainActivity).startResponse(session, response, tab.url)
            }
        }
        s.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                tab.loading = true
                tab.url = url
                if (tab === current) {
                    progress.visibility = View.VISIBLE
                    progress.progress = 5
                    updateNavState()
                }
            }
            override fun onPageStop(session: GeckoSession, success: Boolean) {
                tab.loading = false
                if (tab === current) {
                    progress.visibility = View.INVISIBLE
                    updateNavState()
                }
                renderTabs()
            }
            override fun onProgressChange(session: GeckoSession, p: Int) {
                if (tab === current) progress.progress = p
            }
        }
        s.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(session: GeckoSession, url: String?, perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>, hasUserGesture: Boolean) {
                if (url != null) tab.url = url
                if (tab === current) updateNavState()
            }
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                tab.canGoBack = canGoBack
                if (tab === current) updateNavState()
            }
            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                tab.canGoForward = canGoForward
                if (tab === current) updateNavState()
            }
            override fun onLoadRequest(session: GeckoSession, request: GeckoSession.NavigationDelegate.LoadRequest): GeckoResult<AllowOrDeny>? {
                val uri = request.uri
                val lower = uri.lowercase()
                if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("about:") ||
                    lower.startsWith("resource://") || lower.startsWith("moz-extension://") || lower.startsWith("data:") ||
                    lower.startsWith("blob:") || lower.startsWith("javascript:") || lower.startsWith("file://")
                ) {
                    if (request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW) {
                        addTab(uri, select = true)
                        return GeckoResult.deny()
                    }
                    return GeckoResult.allow()
                }
                // External schemes (intent:, mailto:, etc.) — sanitize and ask user before leaving browser
                val launch = BrowserSecurityHelper.parseSafeExternalLaunch(uri)
                if (launch != null) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val resolved = try { packageManager.resolveActivity(launch.intent, 0) } catch (_: Exception) { null }
                        if (resolved == null) {
                            val fb = launch.fallbackHttpUrl
                            if (fb != null) session.loadUri(fb)
                            else Log.i(TAG, "no handler for external scheme=${launch.scheme}")
                            return@runOnUiThread
                        }
                        val appLabel = try { resolved.loadLabel(packageManager)?.toString() } catch (_: Exception) { null }
                        val targetDesc = BrowserSecurityHelper.describeExternalTarget(launch.scheme, launch.targetPackage, appLabel)
                        val host = BrowserSecurityHelper.extractHostForPrompt(tab.url)
                        try {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("打开外部应用")
                                .setMessage("网页「$host」请求打开$targetDesc，是否允许？")
                                .setPositiveButton("打开") { _, _ ->
                                    try {
                                        startActivity(launch.intent)
                                    } catch (e: Exception) {
                                        Log.i(TAG, "failed to launch external intent: ${e.message}")
                                        launch.fallbackHttpUrl?.let { session.loadUri(it) }
                                    }
                                }
                                .setNegativeButton("取消", null)
                                .show()
                        } catch (e: Exception) {
                            Log.w(TAG, "unable to show external app dialog", e)
                        }
                    }
                }
                return GeckoResult.deny()
            }
            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                val tab = addTab(uri, select = true, loadUrl = false, openSession = false)
                return GeckoResult.fromValue(tab.session)
            }
            override fun onLoadError(session: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
                val msg = Html.escapeHtml(uri ?: "")
                val html = """<html><head><meta name="viewport" content="width=device-width"><style>body{background:#0b1020;color:#e8eeff;font-family:sans-serif;display:flex;align-items:center;justify-content:center;height:100vh;margin:0}div{text-align:center}h1{font-size:40px}p{color:#9aa8cc;font-size:20px}</style></head><body><div><h1>无法打开网页</h1><p>$msg</p><p>请检查网络连接或网址是否正确（错误代码 ${error.code}）</p></div></body></html>"""
                return GeckoResult.fromValue("data:text/html;charset=utf-8," + URLEncoder.encode(html, "UTF-8").replace("+", "%20"))
            }
        }
        s.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onAndroidPermissionsRequest(session: GeckoSession, permissions: Array<out String>?, callback: GeckoSession.PermissionDelegate.Callback) {
                val perms = permissions?.filterNotNull()?.toList() ?: emptyList()
                requestAndroidPermissions(perms) { ok -> if (ok) callback.grant() else callback.reject() }
            }

            override fun onContentPermissionRequest(session: GeckoSession, perm: GeckoSession.PermissionDelegate.ContentPermission): GeckoResult<Int>? {
                val allow = GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                val deny = GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                val origin = permissionOrigin(perm.uri)
                when (perm.permission) {
                    GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
                    GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE,
                    GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS,
                    GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE -> {
                        Log.i("JMBrowserPerm", "Auto-allowed content permission type=${perm.permission} origin=$origin")
                        return GeckoResult.fromValue(allow)
                    }
                }
                val name = when (perm.permission) {
                    GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION -> "获取您的位置"
                    GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> "发送通知"
                    GeckoSession.PermissionDelegate.PERMISSION_XR -> "使用 XR 功能"
                    GeckoSession.PermissionDelegate.PERMISSION_TRACKING -> "跨网站跟踪"
                    GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS -> "访问跨站存储（Cookie）"
                    GeckoSession.PermissionDelegate.PERMISSION_LOCAL_DEVICE_ACCESS -> "访问本地设备"
                    GeckoSession.PermissionDelegate.PERMISSION_LOCAL_NETWORK_ACCESS -> "访问本地网络"
                    else -> "使用网站功能 (${perm.permission})"
                }
                val key = sitePermissionKey(origin, "content-${perm.permission}", perm.thirdPartyOrigin)
                val saved = savedSiteDecision(key)
                if (saved != null) {
                    Log.i("JMBrowserPerm", "Using saved allow=$saved: $key")
                    return GeckoResult.fromValue(if (saved) allow else deny)
                }
                val result = GeckoResult<Int>()
                requestSiteDecision(listOf(key), origin, name, { perm.notifyShown() }) { ok ->
                    result.complete(if (ok) allow else deny)
                }
                return result
            }

            override fun onMediaPermissionRequest(session: GeckoSession, uri: String, video: Array<out GeckoSession.PermissionDelegate.MediaSource>?, audio: Array<out GeckoSession.PermissionDelegate.MediaSource>?, callback: GeckoSession.PermissionDelegate.MediaCallback) {
                val v = video?.firstOrNull()
                val a = audio?.firstOrNull()
                if (v == null && a == null) {
                    callback.reject()
                    return
                }
                val origin = permissionOrigin(uri)
                val keys = mutableListOf<String>()
                val names = mutableListOf<String>()
                if (v != null) {
                    keys.add(sitePermissionKey(origin, if (v.source == GeckoSession.PermissionDelegate.MediaSource.SOURCE_CAMERA) "camera" else "video-${v.source}"))
                    names.add(if (v.source == GeckoSession.PermissionDelegate.MediaSource.SOURCE_CAMERA) "使用摄像头" else "捕获屏幕")
                }
                if (a != null) {
                    keys.add(sitePermissionKey(origin, if (a.source == GeckoSession.PermissionDelegate.MediaSource.SOURCE_MICROPHONE) "microphone" else "audio-${a.source}"))
                    names.add("使用麦克风")
                }
                requestSiteDecision(keys, origin, names.joinToString("和")) { ok ->
                    if (!ok) {
                        callback.reject()
                    } else {
                        val need = mutableListOf<String>()
                        if (v != null && v.source == GeckoSession.PermissionDelegate.MediaSource.SOURCE_CAMERA) need.add(Manifest.permission.CAMERA)
                        if (a != null && a.source == GeckoSession.PermissionDelegate.MediaSource.SOURCE_MICROPHONE) need.add(Manifest.permission.RECORD_AUDIO)
                        requestAndroidPermissions(need) { granted ->
                            if (granted) callback.grant(v, a) else callback.reject()
                        }
                    }
                }
            }
        }
        s.promptDelegate = object : GeckoSession.PromptDelegate {
            private fun promptTitle(baseTitle: String?, fallback: String): String {
                val host = BrowserSecurityHelper.extractHostForPrompt(tab.url)
                val suffix = baseTitle?.takeIf { it.isNotBlank() } ?: fallback
                return "$host · $suffix"
            }
            override fun onAlertPrompt(session: GeckoSession, prompt: GeckoSession.PromptDelegate.AlertPrompt): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                var done = false
                fun finish() { if (!done) { done = true; result.complete(prompt.dismiss()) } }
                runOnUiThread {
                    if (isFinishing || isDestroyed) { finish(); return@runOnUiThread }
                    try {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(promptTitle(prompt.title, "提示"))
                            .setMessage(prompt.message)
                            .setPositiveButton("确定") { _, _ -> finish() }
                            .setOnCancelListener { finish() }
                            .setOnDismissListener { finish() }
                            .show()
                    } catch (_: Exception) { finish() }
                }
                return result
            }
            override fun onButtonPrompt(session: GeckoSession, prompt: GeckoSession.PromptDelegate.ButtonPrompt): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                var done = false
                fun finish(resp: GeckoSession.PromptDelegate.PromptResponse) { if (!done) { done = true; result.complete(resp) } }
                runOnUiThread {
                    if (isFinishing || isDestroyed) { finish(prompt.dismiss()); return@runOnUiThread }
                    try {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(promptTitle(prompt.title, "确认"))
                            .setMessage(prompt.message)
                            .setPositiveButton("确定") { _, _ -> finish(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.POSITIVE)) }
                            .setNegativeButton("取消") { _, _ -> finish(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE)) }
                            .setOnCancelListener { finish(prompt.dismiss()) }
                            .setOnDismissListener { finish(prompt.dismiss()) }
                            .show()
                    } catch (_: Exception) { finish(prompt.dismiss()) }
                }
                return result
            }
            override fun onTextPrompt(session: GeckoSession, prompt: GeckoSession.PromptDelegate.TextPrompt): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                var done = false
                fun finish(resp: GeckoSession.PromptDelegate.PromptResponse) { if (!done) { done = true; result.complete(resp) } }
                runOnUiThread {
                    if (isFinishing || isDestroyed) { finish(prompt.dismiss()); return@runOnUiThread }
                    try {
                        val input = EditText(this@MainActivity).apply { setText(prompt.defaultValue ?: "") }
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(promptTitle(prompt.title, "输入"))
                            .setMessage(prompt.message)
                            .setView(input)
                            .setPositiveButton("确定") { _, _ -> finish(prompt.confirm(input.text.toString())) }
                            .setNegativeButton("取消") { _, _ -> finish(prompt.dismiss()) }
                            .setOnCancelListener { finish(prompt.dismiss()) }
                            .setOnDismissListener { finish(prompt.dismiss()) }
                            .show()
                    } catch (_: Exception) { finish(prompt.dismiss()) }
                }
                return result
            }
            override fun onChoicePrompt(session: GeckoSession, prompt: GeckoSession.PromptDelegate.ChoicePrompt): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                val flat = mutableListOf<GeckoSession.PromptDelegate.ChoicePrompt.Choice>()
                fun walk(items: Array<GeckoSession.PromptDelegate.ChoicePrompt.Choice>?) {
                    items?.forEach { c -> if (c.items != null) walk(c.items) else if (!c.separator) flat.add(c) }
                }
                walk(prompt.choices)
                val labels = flat.map { it.label ?: it.id ?: "" }.toTypedArray()
                var done = false
                fun finish(resp: GeckoSession.PromptDelegate.PromptResponse) { if (!done) { done = true; result.complete(resp) } }
                runOnUiThread {
                    if (isFinishing || isDestroyed) { finish(prompt.dismiss()); return@runOnUiThread }
                    try {
                        val b = AlertDialog.Builder(this@MainActivity).setTitle(promptTitle(prompt.title ?: prompt.message, "请选择"))
                        if (prompt.type == GeckoSession.PromptDelegate.ChoicePrompt.Type.MULTIPLE) {
                            val checked = BooleanArray(flat.size) { flat[it].selected }
                            b.setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
                            b.setPositiveButton("确定") { _, _ ->
                                val ids = flat.filterIndexed { i, _ -> checked[i] }.map { it.id }.toTypedArray()
                                finish(prompt.confirm(ids))
                            }
                            b.setNegativeButton("取消") { _, _ -> finish(prompt.dismiss()) }
                        } else {
                            b.setItems(labels) { _, which -> finish(prompt.confirm(flat[which])) }
                        }
                        b.setOnCancelListener { finish(prompt.dismiss()) }
                        b.setOnDismissListener { finish(prompt.dismiss()) }
                        b.show()
                    } catch (_: Exception) { finish(prompt.dismiss()) }
                }
                return result
            }
            override fun onAuthPrompt(session: GeckoSession, prompt: GeckoSession.PromptDelegate.AuthPrompt): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                var done = false
                fun finish(resp: GeckoSession.PromptDelegate.PromptResponse) { if (!done) { done = true; result.complete(resp) } }
                runOnUiThread {
                    if (isFinishing || isDestroyed) { finish(prompt.dismiss()); return@runOnUiThread }
                    try {
                        val box = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(20), dp(10), dp(20), dp(4))
                        }
                        val user = EditText(this@MainActivity).apply {
                            hint = "用户名"
                            setText(prompt.authOptions.username ?: "")
                        }
                        val pass = EditText(this@MainActivity).apply {
                            hint = "密码"
                            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                            setText(prompt.authOptions.password ?: "")
                        }
                        val onlyPass = (prompt.authOptions.flags and GeckoSession.PromptDelegate.AuthPrompt.AuthOptions.Flags.ONLY_PASSWORD) != 0
                        if (!onlyPass) box.addView(user)
                        box.addView(pass)
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(promptTitle(prompt.title, "身份验证"))
                            .setMessage(prompt.message)
                            .setView(box)
                            .setPositiveButton("确定") { _, _ ->
                                val resp = if (onlyPass) prompt.confirm(pass.text.toString()) else prompt.confirm(user.text.toString(), pass.text.toString())
                                finish(resp)
                            }
                            .setNegativeButton("取消") { _, _ -> finish(prompt.dismiss()) }
                            .setOnCancelListener { finish(prompt.dismiss()) }
                            .setOnDismissListener { finish(prompt.dismiss()) }
                            .show()
                    } catch (_: Exception) { finish(prompt.dismiss()) }
                }
                return result
            }
            override fun onFilePrompt(session: GeckoSession, prompt: GeckoSession.PromptDelegate.FilePrompt): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                val mimes = prompt.mimeTypes?.filter { it.isNotBlank() && it.contains("/") }?.toTypedArray()
                val filter = if (mimes.isNullOrEmpty()) arrayOf("*/*") else mimes
                runOnUiThread {
                    if (isFinishing || isDestroyed || pendingFileResult != null) {
                        result.complete(prompt.dismiss())
                        return@runOnUiThread
                    }
                    pendingFilePrompt = prompt
                    pendingFileResult = result
                    try {
                        if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE) {
                            multiFilePickerLauncher.launch(filter)
                        } else {
                            singleFilePickerLauncher.launch(filter)
                        }
                    } catch (e: Exception) {
                        pendingFilePrompt = null
                        pendingFileResult = null
                        result.complete(prompt.dismiss())
                    }
                }
                return result
            }
        }
        s.mediaSessionDelegate = object : org.mozilla.geckoview.MediaSession.Delegate {
            override fun onPlay(session: GeckoSession, mediaSession: org.mozilla.geckoview.MediaSession) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            override fun onPause(session: GeckoSession, mediaSession: org.mozilla.geckoview.MediaSession) {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            override fun onStop(session: GeckoSession, mediaSession: org.mozilla.geckoview.MediaSession) {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun setFullscreen(full: Boolean) {
        fullscreen = full
        chrome.visibility = if (full) View.GONE else View.VISIBLE
        btnExitFullscreen.visibility = if (full) View.VISIBLE else View.GONE
        if (full) {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    // ---------------------------------------------------------------- bookmarks

    private fun bookmarksFile() = File(filesDir, "bookmarks.json")

    private fun loadBookmarks() {
        bookmarks.clear()
        val f = bookmarksFile()
        if (!f.exists()) {
            bookmarks += Bookmark("哔哩哔哩", "https://www.bilibili.com/")
            bookmarks += Bookmark("腾讯视频", "https://v.qq.com/")
            bookmarks += Bookmark("爱奇艺", "https://www.iqiyi.com/")
            bookmarks += Bookmark("优酷", "https://www.youku.com/")
            saveBookmarks()
            return
        }
        try {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                bookmarks += Bookmark(o.optString("title"), o.optString("url"))
            }
            migrateLegacyDefaultBookmarks()
        } catch (e: Exception) {
            Log.w(TAG, "load bookmarks failed", e)
        }
    }

    /** 旧版本预置的默认书签若仍保留，替换为国内网站书签；用户自行添加的书签不受影响。 */
    private fun migrateLegacyDefaultBookmarks() {
        if (prefs.getBoolean("bookmarksDomesticMigrated", false)) return
        val legacy = mapOf(
            "https://www.youtube.com/" to Bookmark("腾讯视频", "https://v.qq.com/"),
            "https://www.google.com/" to Bookmark("爱奇艺", "https://www.iqiyi.com/"),
            "https://github.com/" to Bookmark("优酷", "https://www.youku.com/"),
        )
        var changed = false
        for (i in bookmarks.indices) {
            val replacement = legacy[bookmarks[i].url] ?: continue
            bookmarks[i] = if (bookmarks.any { it.url == replacement.url }) Bookmark("", "") else replacement
            changed = true
        }
        if (changed) {
            bookmarks.removeAll { it.url.isEmpty() }
            saveBookmarks()
        }
        prefs.edit().putBoolean("bookmarksDomesticMigrated", true).apply()
    }

    private fun saveBookmarks() {
        try {
            val arr = JSONArray()
            bookmarks.forEach { arr.put(JSONObject().put("title", it.title).put("url", it.url)) }
            bookmarksFile().writeText(arr.toString())
        } catch (e: Exception) {
            Log.w(TAG, "save bookmarks failed", e)
        }
    }

    private fun toggleBookmark() {
        val t = current ?: return
        val url = t.url
        if (url.isBlank() || url == HOME_URL) {
            toast("主页无需收藏")
            return
        }
        val existing = bookmarks.indexOfFirst { it.url == url }
        if (existing >= 0) {
            bookmarks.removeAt(existing)
            toast("已移除书签")
        } else {
            bookmarks.add(0, Bookmark(t.title.ifBlank { url }, url))
            toast("已加入书签")
        }
        saveBookmarks()
        updateNavState()
    }

    private fun showBookmarks() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(container) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("书签 (${bookmarks.size})")
            .setView(scroll)
            .setPositiveButton("导入 Firefox 书签 (bookmarks.html)") { _, _ ->
                importBookmarksLauncher.launch(arrayOf("text/html", "application/xhtml+xml", "text/plain", "application/octet-stream", "*/*"))
            }
            .setNegativeButton("关闭", null)
            .create()
        if (bookmarks.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "暂无书签"
                textSize = 18f
                setPadding(dp(8), dp(16), dp(8), dp(16))
            })
        }
        bookmarks.toList().forEach { bm ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.bottomMargin = dp(6) }
            }
            val label = TextView(this).apply {
                text = "${bm.title.ifBlank { bm.url }}\n${bm.url}"
                textSize = 17f
                maxLines = 2
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
                setBackgroundResource(R.drawable.bg_button)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                minHeight = dp(56)
                setOnClickListener {
                    dialog.dismiss()
                    current?.session?.loadUri(bm.url)
                }
                setOnLongClickListener {
                    dialog.dismiss()
                    addTab(bm.url, select = true)
                    true
                }
            }
            val del = TextView(this).apply {
                text = "🗑"
                textSize = 22f
                gravity = android.view.Gravity.CENTER
                setBackgroundResource(R.drawable.bg_button)
                layoutParams = LinearLayout.LayoutParams(dp(60), dp(56)).also { it.marginStart = dp(6) }
                contentDescription = "删除书签"
                setOnClickListener {
                    bookmarks.removeAll { it.url == bm.url }
                    saveBookmarks()
                    dialog.dismiss()
                    updateNavState()
                    showBookmarks()
                }
            }
            row.addView(label)
            row.addView(del)
            container.addView(row)
        }
        dialog.show()
    }

    private fun importFirefoxBookmarks(uri: Uri) {
        toast("正在后台解析书签文件…")
        Thread {
            try {
                val html = contentResolver.openInputStream(uri)?.use { input ->
                    BrowserSecurityHelper.readLimitedUtf8(input, BrowserSecurityHelper.MAX_BOOKMARK_IMPORT_BYTES)
                }
                if (html == null) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) toast("导入失败：书签文件超过 10 MB 限制或无法读取")
                    }
                    return@Thread
                }
                val re = Regex("""<a\s+[^>]*?href\s*=\s*["']([^"']+)["'][^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                val parsed = mutableListOf<Bookmark>()
                re.findAll(html).forEach { m ->
                    val url = Html.fromHtml(m.groupValues[1], Html.FROM_HTML_MODE_LEGACY).toString().trim()
                    val title = Html.fromHtml(m.groupValues[2], Html.FROM_HTML_MODE_LEGACY).toString().trim()
                    val l = url.lowercase()
                    if (l.startsWith("http://") || l.startsWith("https://")) {
                        parsed += Bookmark(title.ifBlank { url }, url)
                    }
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val existing = bookmarks.map { it.url }.toHashSet()
                    var added = 0
                    for (b in parsed) {
                        if (existing.add(b.url)) {
                            bookmarks += b
                            added++
                        }
                    }
                    saveBookmarks()
                    toast("已导入 $added 个书签（共 ${bookmarks.size} 个）")
                    updateNavState()
                }
            } catch (e: Exception) {
                Log.w(TAG, "import bookmarks failed", e)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) toast("导入失败: ${e.message}")
                }
            }
        }.apply { isDaemon = true; name = "JMBrowserBookmarkImport" }.start()
    }

    // ---------------------------------------------------------------- desktop / zoom / menu

    private fun toggleDesktop() {
        val t = current ?: return
        t.desktop = !t.desktop
        t.session.settings.userAgentMode = if (t.desktop) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
        t.session.settings.viewportMode = if (t.desktop) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
        t.session.reload()
        toast(if (t.desktop) "已切换为桌面版网站" else "已切换为移动版网站")
        updateNavState()
    }

    private fun applyZoomPref() {
        try {
            if (zoomPercent == 100) {
                GeckoPreferenceController.clearGeckoUserPref("layout.css.devPixelsPerPx")
            } else {
                // -1.0 = default; scale relative to system density
                val base = resources.displayMetrics.density
                val v = String.format(java.util.Locale.US, "%.3f", base * zoomPercent / 100f)
                GeckoPreferenceController.setGeckoPref("layout.css.devPixelsPerPx", v, GeckoPreferenceController.PREF_BRANCH_USER)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "apply zoom failed", e)
        }
    }

    private fun changeZoom(delta: Int) {
        zoomPercent = (zoomPercent + delta).coerceIn(50, 250)
        prefs.edit().putInt("zoom", zoomPercent).apply()
        applyZoomPref()
        toast("缩放 $zoomPercent%")
    }

    private fun showMenu() {
        val items = arrayOf(
            "🔍 放大 (当前 ${zoomPercent}%)",
            "🔎 缩小",
            "↺ 缩放恢复 100%",
            (if (picoCompat) "☑" else "☐") + " PICO 触控兼容模式",
            (if ((current?.desktop ?: defaultDesktop)) "🖥 当前：桌面版网站（点击切换移动版）" else "📱 当前：移动版网站（点击切换桌面版）"),
            "★ 书签 / 导入 Firefox 书签",
            "🛡 uBlock Origin：" + (if (uboActive()) "已启用" else uboStatus),
            "🌐 搜索引擎：" + searchEngineName(),
            "🧹 清除缓存",
            "＋ 新建标签页",
            "ℹ 关于 Jman浏览器",
            "⬇ 下载",
            "译 · 沉浸式翻译：" + (immersive?.let { if (immersiveEnabled(it)) "已启用" else "已停用" } ?: immersiveStatus),
            "🎬 视频手势控制：" + (if (videoGesturesEnabled) "已开启" else "已关闭"),
            "重置网站权限",
            "🧩 扩展管理" + (if (::extensionManager.isInitialized && extensionManager.availableUpdates.isNotEmpty()) "  ● 有更新" else ""),
        )
        AlertDialog.Builder(this)
            .setTitle("菜单")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> changeZoom(10)
                    1 -> changeZoom(-10)
                    2 -> { zoomPercent = 100; prefs.edit().putInt("zoom", 100).apply(); applyZoomPref(); toast("缩放 100%") }
                    3 -> {
                        picoCompat = !picoCompat
                        prefs.edit().putBoolean("picoCompat", picoCompat).apply()
                        tabs.forEach { it.view.picoTouchCompatEnabled = picoCompat }
                        toast(if (picoCompat) "PICO 触控兼容模式：开" else "PICO 触控兼容模式：关")
                    }
                    4 -> toggleDesktop()
                    5 -> showBookmarks()
                    6 -> showUboDialog()
                    7 -> chooseSearchEngine()
                    8 -> {
                        runtime.storageController.clearData(StorageController.ClearFlags.ALL_CACHES).accept({
                            runOnUiThread { toast("缓存已清除") }
                        }, { runOnUiThread { toast("清除缓存失败") } })
                    }
                    9 -> addTab(HOME_URL, select = true)
                    10 -> showAbout()
                    11 -> BrowserDownloads.get(this).show(this)
                    12 -> showImmersiveDialog()
                    13 -> showVideoGesturesDialog()
                    14 -> resetSitePermissions()
                    15 -> showExtensionManager()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 仅保留国内搜索引擎；旧版本保存的其他搜索引擎设置统一回到默认的百度。 */
    private fun normalizeSearchEngine(saved: String?): String = when (saved) {
        "sogou", "so360" -> saved
        else -> "baidu"
    }

    private fun searchEngineName() = when (searchEngine) {
        "sogou" -> "搜狗"
        "so360" -> "360搜索"
        else -> "百度"
    }

    private fun chooseSearchEngine() {
        val keys = arrayOf("baidu", "sogou", "so360")
        val names = arrayOf("百度", "搜狗", "360搜索")
        AlertDialog.Builder(this)
            .setTitle("搜索引擎")
            .setSingleChoiceItems(names, keys.indexOf(searchEngine).coerceAtLeast(0)) { d, which ->
                searchEngine = keys[which]
                prefs.edit().putString("search", searchEngine).apply()
                d.dismiss()
            }
            .show()
    }

    private fun showUboDialog() {
        val ext = ubo
        val version = ext?.metaData?.version ?: "-"
        val msg = "状态：" + (if (uboActive()) "已启用 ✓" else uboStatus) + "\n版本：$version\n扩展 ID：$UBO_ID\n\n" +
            "uBlock Origin 会自动拦截网页广告和视频广告。"
        val b = AlertDialog.Builder(this)
            .setTitle("🛡 uBlock Origin")
            .setMessage(msg)
            .setNegativeButton("关闭", null)
        if (ext != null) {
            b.setPositiveButton("打开 uBO 控制面板") { _, _ ->
                val base = ext.metaData.baseUrl
                val url = ext.metaData.optionsPageUrl ?: if (base != null) base + "dashboard.html" else null
                if (url != null) addTab(url, select = true) else toast("无法获取控制面板地址")
            }
            b.setNeutralButton(if (ext.metaData.enabled) "停用 uBO" else "启用 uBO") { _, _ ->
                val c = runtime.webExtensionController
                val r = if (ext.metaData.enabled) c.disable(ext, WebExtensionController.EnableSource.APP) else c.enable(ext, WebExtensionController.EnableSource.APP)
                r.accept({ e ->
                    runOnUiThread {
                        if (e != null) ubo = e
                        uboStatus = if (uboActive()) "已启用" else "已停用"
                        prefs.edit().putBoolean("uboDisabledByUser", !uboActive()).apply()
                        Log.i(EXT_TAG, "uBO toggled -> enabled=${uboActive()}")
                        updateShield()
                        current?.session?.reload()
                    }
                }, { err -> Log.e(EXT_TAG, "toggle failed", err) })
            }
        }
        b.show()
    }

    private fun showAbout() {
        AlertDialog.Builder(this)
            .setTitle("关于 Jman浏览器")
            .setMessage(
                "Jman浏览器 " + (packageManager.getPackageInfo(packageName, 0).versionName ?: "") + "\n" +
                    "内核：Mozilla GeckoView 153 (arm64-v8a)\n" +
                    "uBlock Origin：" + (ubo?.metaData?.version ?: "-") + "\n" +
                    "视频手势：" + (if (videoGesturesEnabled) "已开启" else "已关闭") + "\n\n" +
                    "诊断日志：\nadb logcat -s JMBrowserInput JMBrowserHand JMBrowserExt JMBrowser"
            )
            .setPositiveButton("确定", null)
            .show()
    }

    private fun showVideoGesturesDialog() {
        val status = if (videoGesturesEnabled) "已开启" else "已关闭"
        val msg = "当前状态：$status\n\n" +
            "网页视频手势说明：\n" +
            "1. 全屏 / 恢复：双击视频捏合，或点击右下角「⛶ 全屏」按钮\n" +
            "2. 快进 / 后退：在视频内食指拇指捏合并向右（快进）/ 向左（后退）滑动\n" +
            "3. 音量大小：在视频内食指拇指捏合并向上（增大）/ 向下（减小）滑动\n\n" +
            "PICO 手部接口检测：\n" + picoHandBridge.capability.summary
        AlertDialog.Builder(this)
            .setTitle("视频手势控制")
            .setMessage(msg)
            .setPositiveButton(if (videoGesturesEnabled) "关闭手势" else "开启手势") { _, _ ->
                videoGesturesEnabled = !videoGesturesEnabled
                videoGestureSm.enabled = videoGesturesEnabled
                prefs.edit().putBoolean("videoGestures", videoGesturesEnabled).apply()
                if (!videoGesturesEnabled) {
                    videoGestureSm.onCancel()
                    videoGestureHud.hideNow()
                    btnVideoFullscreen.visibility = View.GONE
                }
                toast(if (videoGesturesEnabled) "视频手势控制：已开启" else "视频手势控制：已关闭")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ---------------------------------------------------------------- Video Gestures Bridge

    private fun installVideoGestures() {
        val b = extensionManager.bundledById(VG_ID)!!
        extensionManager.prepareStartup(b) { useBuiltIn, kept ->
            installVideoGesturesAfterDecision(if (!useBuiltIn) kept else null)
        }
    }

    private fun installVideoGesturesAfterDecision(keptUpdated: WebExtension?) {
        val controller = runtime.webExtensionController
        fun ready(ext: WebExtension?) {
            videoGesturesReadyHandler = { e -> ready(e) }
            onStartupExtensionSettled()
            Log.i(EXT_TAG, "Video gestures helper ready: id=${ext?.id} version=${ext?.metaData?.version} enabled=${ext?.metaData?.enabled}")
            Log.i(VIDEO_TAG, "extension ready id=${ext?.id} version=${ext?.metaData?.version} enabled=${ext?.metaData?.enabled}")
            if (ext != null) {
                removePreviousBuiltInExtension(ext, "Jman Video Gestures Bridge", "video-gestures")
                videoGesturesExt = ext
                controller.setAllowedInPrivateBrowsing(ext, true)
                runOnUiThread {
                    tabs.forEach { attachVideoGesturesToTab(it, ext) }
                }
            }
        }
        if (keptUpdated != null) {
            Log.i(VIDEO_TAG, "keeping updated video-gestures version=${keptUpdated.metaData.version}")
            ready(keptUpdated)
            return
        }
        val b = extensionManager.bundledById(VG_ID)!!
        extensionManager.ensureOrRefreshBuiltIn(
            b,
            onReady = { ext -> if (!isFinishing && !isDestroyed) ready(ext) },
            onError = { e ->
                Log.e(EXT_TAG, "Video gestures install FAILED", e)
                onStartupExtensionSettled()
            },
        )
    }

    private fun attachVideoGesturesToTab(tab: Tab, ext: WebExtension) {
        val delegate = object : WebExtension.MessageDelegate {
            override fun onConnect(port: WebExtension.Port) {
                val isTopFrame = port.sender?.isTopLevel ?: true
                if (isTopFrame) {
                    tab.topVideoPort = port
                    tab.videoPort = port
                } else if (tab.videoPort == null) {
                    tab.videoPort = port
                }
                tab.videoFrames[port] = VideoGestureStateMachine.VideoBounds()
                Log.i(VIDEO_TAG, "onConnect native port '$VG_NATIVE_APP' tab=${tab.id} sender=${port.sender?.url}")
                try {
                    port.postMessage(JSONObject().put("cmd", "queryState"))
                } catch (e: Exception) {
                    Log.w(VIDEO_TAG, "queryState on connect failed", e)
                }
                port.setDelegate(object : WebExtension.PortDelegate {
                    override fun onPortMessage(message: Any, port: WebExtension.Port) {
                        val obj = message as? JSONObject ?: return
                        if (obj.optString("type") == "fullscreenResult") {
                            Log.i(VIDEO_TAG, "fullscreenResult " + obj.toString())
                            return
                        }
                        val msgType = obj.optString("type")
                        if (msgType == "pageHud") {
                            Log.i(VIDEO_TAG, "in-page seek HUD shown tab=" + tab.id + " top=" + port.sender?.isTopLevel)
                            return
                        }
                        if (msgType == "contextSuppressed") {
                            Log.i(VIDEO_TAG, "suppressed context menu during video interaction tab=" + tab.id)
                            return
                        }
                        if (msgType == "seekHudFallback") {
                            runOnUiThread {
                                if (tab === current) {
                                    val preview = ScrubSeekHud.sanitizePreview(
                                        obj.optDouble("targetSec", Double.NaN),
                                        obj.optDouble("durationSec", 0.0),
                                        null,
                                        obj.optDouble("deltaSec", 0.0),
                                    )
                                    if (preview != null) {
                                        videoGestureHud.showSeek(preview.deltaSec, preview.targetSec, preview.durationSec)
                                        if (videoGestureSm.mode != VideoGestureStateMachine.Mode.SEEKING) {
                                            videoGestureHud.scheduleHide(ScrubSeekHud.RELEASE_HIDE_DELAY_MS)
                                        }
                                    }
                                }
                            }
                            return
                        }
                        if (msgType == ScrubSeekHud.MSG_PREVIEW || msgType == ScrubSeekHud.MSG_END) {
                            handleScrubHudMessage(tab, msgType, obj)
                            return
                        }
                        if (msgType != "videoState") return
                        val bounds = VideoGestureStateMachine.VideoBounds(
                            left = obj.optDouble("left", 0.0).toFloat(),
                            top = obj.optDouble("top", 0.0).toFloat(),
                            right = obj.optDouble("right", 0.0).toFloat(),
                            bottom = obj.optDouble("bottom", 0.0).toFloat(),
                            currentTimeSec = obj.optDouble("currentTimeSec", 0.0),
                            durationSec = obj.optDouble("durationSec", 0.0),
                            isFullscreen = obj.optBoolean("isFullscreen", false),
                            paused = obj.optBoolean("paused", true),
                            muted = obj.optBoolean("muted", false),
                            hasActiveVideo = obj.optBoolean("hasActiveVideo", false),
                        )
                        runOnUiThread {
                            if (!tab.videoFrames.containsKey(port)) return@runOnUiThread
                            tab.videoFrames[port] = bounds
                            applyVideoFrameSelection(tab)
                        }
                    }

                    override fun onDisconnect(port: WebExtension.Port) {
                        Log.i(VIDEO_TAG, "onDisconnect native port tab=${tab.id}")
                        runOnUiThread {
                            tab.videoFrames.remove(port)
                            if (tab.topVideoPort === port) tab.topVideoPort = null
                            if (tab.videoPort === port) tab.videoPort = tab.topVideoPort
                            applyVideoFrameSelection(tab)
                        }
                    }
                })
            }
        }
        tab.session.webExtensionController.setMessageDelegate(ext, delegate, VG_NATIVE_APP)
    }

    /** v1.2.2: live HUD while the user pinch-drags a webpage video progress bar / slider. */
    private var scrubHudVisible = false

    private fun handleScrubHudMessage(tab: Tab, type: String, obj: JSONObject) {
        runOnUiThread {
            if (tab !== current) return@runOnUiThread
            // The built-in pinch gesture owns the HUD while it is actively seeking / adjusting volume.
            val gestureMode = videoGestureSm.mode
            if (gestureMode == VideoGestureStateMachine.Mode.SEEKING || gestureMode == VideoGestureStateMachine.Mode.VOLUME) {
                return@runOnUiThread
            }
            if (type == ScrubSeekHud.MSG_PREVIEW) {
                fun num(key: String): Double? = if (obj.has(key) && !obj.isNull(key)) obj.optDouble(key, Double.NaN) else null
                val preview = ScrubSeekHud.sanitizePreview(
                    targetSec = num("targetSec"),
                    durationSec = num("durationSec"),
                    startSec = num("startSec"),
                    deltaSec = num("deltaSec"),
                ) ?: return@runOnUiThread
                if (!scrubHudVisible) {
                    scrubHudVisible = true
                    Log.i(VIDEO_TAG, "scrub HUD start target=" + preview.targetSec + "/" + preview.durationSec)
                }
                videoGestureHud.showSeek(preview.deltaSec, preview.targetSec, preview.durationSec)
            } else {
                if (scrubHudVisible) {
                    scrubHudVisible = false
                    val cancelled = obj.optBoolean("cancelled", false)
                    Log.i(VIDEO_TAG, "scrub HUD end cancelled=" + cancelled)
                    videoGestureHud.scheduleHide(
                        if (cancelled) ScrubSeekHud.CANCEL_HIDE_DELAY_MS else ScrubSeekHud.RELEASE_HIDE_DELAY_MS
                    )
                }
            }
        }
    }

    // v1.2.3: choose between top-level and iframe video players.
    private fun applyVideoFrameSelection(tab: Tab, nx: Float? = null, ny: Float? = null) {
        val frames = tab.videoFrames
        val mode = videoGestureSm.mode
        val locked = tab === current && nx == null &&
            (mode == VideoGestureStateMachine.Mode.CANDIDATE ||
             mode == VideoGestureStateMachine.Mode.SEEKING ||
             mode == VideoGestureStateMachine.Mode.VOLUME) &&
            tab.videoPort != null && frames.containsKey(tab.videoPort)

        var chosen: WebExtension.Port? = if (locked) tab.videoPort else null
        if (chosen == null && nx != null && ny != null) {
            val hits = frames.entries.filter { it.value.containsNormalized(nx, ny) }
            chosen = hits.sortedWith(
                compareBy<Map.Entry<WebExtension.Port, VideoGestureStateMachine.VideoBounds>>(
                    { !it.value.isFullscreen },
                    { it.value.paused },
                    { (it.value.right - it.value.left) * (it.value.bottom - it.value.top) }
                )
            ).firstOrNull()?.key
        }
        if (chosen == null) {
            val fullscreenFrame = frames.entries.firstOrNull { it.value.hasActiveVideo && it.value.isFullscreen }
            val top = tab.topVideoPort
            val topState = top?.let { frames[it] }
            chosen = when {
                fullscreenFrame != null -> fullscreenFrame.key
                topState?.hasActiveVideo == true -> top
                else -> frames.entries.filter { it.value.hasActiveVideo }.maxByOrNull {
                    (it.value.right - it.value.left) * (it.value.bottom - it.value.top)
                }?.key ?: top ?: frames.keys.firstOrNull()
            }
        }
        val bounds = chosen?.let { frames[it] } ?: VideoGestureStateMachine.VideoBounds()
        val prev = tab.videoBounds
        fun moved(a: Float, b: Float) = kotlin.math.abs(a - b) > 0.01f
        val boundsMoved = bounds.hasActiveVideo && (moved(prev.left, bounds.left) || moved(prev.top, bounds.top) ||
            moved(prev.right, bounds.right) || moved(prev.bottom, bounds.bottom))
        if (prev.hasActiveVideo != bounds.hasActiveVideo || boundsMoved || prev.isFullscreen != bounds.isFullscreen ||
            chosen !== tab.videoPort) {
            Log.i(
                VIDEO_TAG,
                "hasActiveVideo " + prev.hasActiveVideo + " -> " + bounds.hasActiveVideo + " tab=" + tab.id +
                    " bounds=[" + listOf(bounds.left, bounds.top, bounds.right, bounds.bottom).joinToString(", ") { "%.3f".format(it) } + "]" +
                    " t=" + "%.1f".format(bounds.currentTimeSec) + "/" + "%.1f".format(bounds.durationSec) +
                    " fs=" + bounds.isFullscreen + " paused=" + bounds.paused +
                    " topFrame=" + (chosen?.sender?.isTopLevel ?: true) +
                    " view=" + tab.view.width + "x" + tab.view.height
            )
        }
        tab.videoPort = chosen
        tab.videoBounds = bounds
        if (tab === current) {
            videoGestureSm.updateBounds(bounds)
            if (!bounds.hasActiveVideo && btnVideoFullscreen.visibility == View.VISIBLE) {
                btnVideoFullscreen.visibility = View.GONE
            }
        }
    }

    private var videoContextActive = false
    private var videoContextTab: Tab? = null
    private var videoContextMoved = false
    private var videoContextEndedAt = -10000L
    private var videoContextDownX = 0f
    private var videoContextDownY = 0f

    private fun finishVideoContextTracking(tab: Tab) {
        if (videoContextTab === tab && videoContextActive) {
            videoContextActive = false
            videoContextEndedAt = if (videoContextMoved) android.os.SystemClock.uptimeMillis() else -10000L
        }
    }

    private fun observeVideoInput(tab: Tab, action: Int, x: Float, y: Float, secondary: Boolean) {
        if (tab !== current) return
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                videoContextActive = false
                videoContextTab = tab
                videoContextMoved = false
                videoContextEndedAt = -10000L
                if (secondary) return
                val w = tab.view.width
                val h = tab.view.height
                if (w <= 0 || h <= 0) return
                val nx = x / w
                val ny = y / h
                val inVideo = tab.videoFrames.values.any { b ->
                    // Include the bottom control strip, excluded from native seek gestures.
                    b.hasActiveVideo && nx >= b.left && nx <= b.right &&
                        ny >= b.top && ny <= minOf(1f, b.bottom + 110f * tab.view.resources.displayMetrics.density / h)
                }
                if (inVideo) {
                    videoContextActive = true
                    videoContextDownX = x
                    videoContextDownY = y
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (videoContextActive && videoContextTab === tab) {
                    val dx = x - videoContextDownX
                    val dy = y - videoContextDownY
                    if (kotlin.math.hypot(dx, dy) > 4f * tab.view.resources.displayMetrics.density) {
                        videoContextMoved = true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finishVideoContextTracking(tab)
        }
    }

    private fun showLiveSeekHud(tab: Tab, deltaSec: Double, targetSec: Double, durationSec: Double, first: Boolean) {
        val port = tab.videoPort
        if (port != null) {
            try {
                port.postMessage(
                    JSONObject().put("cmd", "seekHud")
                        .put("deltaSec", deltaSec)
                        .put("targetSec", targetSec)
                        .put("durationSec", durationSec)
                )
                if (videoGestureHud.visibility == View.VISIBLE) videoGestureHud.hideNow()
                if (first) Log.i(VIDEO_TAG, "seek HUD preview sent to page tab=" + tab.id)
                return
            } catch (e: Exception) {
                Log.w(VIDEO_TAG, "in-page seek HUD unavailable; using native overlay", e)
            }
        }
        videoGestureHud.showSeek(deltaSec, targetSec, durationSec)
    }

    private fun endVideoGuard(tab: Tab, dragged: Boolean) {
        sendVideoCommand(tab, "videoGuard") {
            put("phase", "end")
            put("dragged", dragged)
        }
        finishVideoContextTracking(tab)
    }

    private fun sendVideoCommand(tab: Tab?, cmd: String, extra: (JSONObject.() -> Unit)? = null) {
        val port = tab?.videoPort ?: return
        val payload = JSONObject().put("cmd", cmd)
        extra?.invoke(payload)
        try {
            port.postMessage(payload)
        } catch (e: Exception) {
            Log.w(EXT_TAG, "sendVideoCommand($cmd) failed", e)
        }
    }

    private fun currentMusicVolumeFraction(): Float {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (cur.toFloat() / max.toFloat()).coerceIn(0f, 1f)
    }

    private fun applyMusicVolumeFraction(fraction: Float, unmuteVideo: Boolean) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val targetStep = kotlin.math.round(fraction.coerceIn(0f, 1f) * max).toInt().coerceIn(0, max)
        if (targetStep != lastAppliedVolumeStep) {
            lastAppliedVolumeStep = targetStep
            try {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetStep, 0)
            } catch (e: Exception) {
                Log.w(TAG, "setStreamVolume failed", e)
            }
        }
        if (unmuteVideo && current?.videoBounds?.muted == true) {
            sendVideoCommand(current, "unmute")
        }
    }

    private fun toggleCurrentVideoFullscreen(source: String) {
        val tab = current ?: return
        Log.i(VIDEO_TAG, "toggleFullscreen source=$source current=$fullscreen port=" + (tab.videoPort != null))
        if (fullscreen || tab.videoBounds.isFullscreen) {
            tab.session.exitFullScreen()
            // Explicit state prevents re-entering fullscreen if Gecko has already exited.
            sendVideoCommand(tab, "toggleFullscreen") { put("fullscreen", false) }
            videoGestureHud.showNotice("⛶ 退出全屏", source)
        } else if (tab.videoBounds.hasActiveVideo) {
            sendVideoCommand(tab, "toggleFullscreen") { put("fullscreen", true) }
            videoGestureHud.showNotice("⛶ 进入全屏", source)
        }
    }

    private fun createVideoGestureInterceptor(tab: Tab): PicoGeckoView.VideoGestureInterceptor {
        return object : PicoGeckoView.VideoGestureInterceptor {
            override fun onPointerHover(x: Float, y: Float, viewWidth: Int, viewHeight: Int) {
                if (tab !== current || !videoGesturesEnabled) return
                if (!fullscreen && x >= 0f && y >= 0f &&
                    videoGestureSm.isPointInsideVideo(x, y, viewWidth, viewHeight)
                ) {
                    btnVideoFullscreen.visibility = View.VISIBLE
                    btnVideoFullscreen.removeCallbacks(hideVideoFsPillRunnable)
                    btnVideoFullscreen.postDelayed(hideVideoFsPillRunnable, 3200L)
                } else if (x < 0f) {
                    btnVideoFullscreen.removeCallbacks(hideVideoFsPillRunnable)
                    btnVideoFullscreen.visibility = View.GONE
                }
            }

            override fun onVideoGestureDown(x: Float, y: Float, timeMs: Long, viewWidth: Int, viewHeight: Int): Boolean {
                if (tab !== current || !videoGesturesEnabled) return false
                if (viewWidth > 0 && viewHeight > 0) {
                    applyVideoFrameSelection(tab, x / viewWidth, y / viewHeight)
                }
                videoGestureSm.updateBounds(tab.videoBounds)
                lastAppliedVolumeStep = -1
                val decision = videoGestureSm.onDown(
                    x, y, timeMs, viewWidth, viewHeight, currentMusicVolumeFraction()
                )
                val b = tab.videoBounds
                val nx = if (viewWidth > 0) x / viewWidth else -1f
                val ny = if (viewHeight > 0) y / viewHeight else -1f
                Log.i(
                    VIDEO_TAG,
                    "down x=${x.toInt()} y=${y.toInt()} view=${viewWidth}x${viewHeight} " +
                        "n=(${"%.3f".format(nx)}, ${"%.3f".format(ny)}) active=${b.hasActiveVideo} " +
                        "bounds=[${"%.3f".format(b.left)}, ${"%.3f".format(b.top)}, ${"%.3f".format(b.right)}, ${"%.3f".format(b.bottom)}] " +
                        "port=${tab.videoPort != null} -> $decision"
                )
                if (decision == VideoGestureStateMachine.DownDecision.CANDIDATE) {
                    sendVideoCommand(tab, "videoGuard") { put("phase", "start") }
                }
                return decision == VideoGestureStateMachine.DownDecision.CANDIDATE
            }

            override fun onVideoGestureMove(x: Float, y: Float, density: Float): Boolean {
                if (tab !== current || !videoGesturesEnabled) return false
                return when (val update = videoGestureSm.onMove(x, y, density)) {
                    is VideoGestureStateMachine.MoveUpdate.SeekPreview -> {
                        if (update.justLocked) {
                            videoContextMoved = true
                            sendVideoCommand(tab, "videoGuard") { put("phase", "drag") }
                        }
                        showLiveSeekHud(tab, update.deltaSec, update.targetSec, update.durationSec, update.justLocked)
                        true
                    }
                    is VideoGestureStateMachine.MoveUpdate.VolumePreview -> {
                        if (update.justLocked) {
                            videoContextMoved = true
                            sendVideoCommand(tab, "videoGuard") { put("phase", "drag") }
                        }
                        applyMusicVolumeFraction(update.volumeFraction, unmuteVideo = update.increasing)
                        videoGestureHud.showVolume(update.volumePercent, update.volumeFraction)
                        true
                    }
                    VideoGestureStateMachine.MoveUpdate.None -> false
                }
            }

            override fun onVideoGestureUp(x: Float, y: Float, timeMs: Long, density: Float): Boolean {
                if (tab !== current || !videoGesturesEnabled) return false
                val res = videoGestureSm.onUp(x, y, timeMs, density)
                if (res !is VideoGestureStateMachine.UpResult.None) Log.i(VIDEO_TAG, "up x=${x.toInt()} y=${y.toInt()} -> $res")
                return when (res) {
                    is VideoGestureStateMachine.UpResult.CommitSeek -> {
                        sendVideoCommand(tab, "seekTo") { put("targetSec", res.targetSec) }
                        if (tab.videoPort != null) {
                            sendVideoCommand(tab, "seekHudEnd") { put("cancelled", false) }
                        }
                        if (videoGestureHud.visibility == View.VISIBLE) {
                            videoGestureHud.scheduleHide(ScrubSeekHud.RELEASE_HIDE_DELAY_MS)
                        }
                        endVideoGuard(tab, true)
                        true
                    }
                    is VideoGestureStateMachine.UpResult.CommitVolume -> {
                        applyMusicVolumeFraction(res.volumeFraction, unmuteVideo = false)
                        videoGestureHud.scheduleHide(650L)
                        endVideoGuard(tab, true)
                        true
                    }
                    VideoGestureStateMachine.UpResult.DoublePinchFullscreen -> {
                        endVideoGuard(tab, false)
                        toggleCurrentVideoFullscreen("双击捏合")
                        true
                    }
                    VideoGestureStateMachine.UpResult.PassThroughTap,
                    VideoGestureStateMachine.UpResult.None -> {
                        endVideoGuard(tab, false)
                        false
                    }
                }
            }

            override fun onVideoGestureCancel() {
                val dragged = videoGestureSm.mode == VideoGestureStateMachine.Mode.SEEKING ||
                    videoGestureSm.mode == VideoGestureStateMachine.Mode.VOLUME
                videoGestureSm.onCancel()
                sendVideoCommand(tab, "seekHudEnd") { put("cancelled", true) }
                if (videoGestureHud.visibility == View.VISIBLE) videoGestureHud.scheduleHide(200L)
                endVideoGuard(tab, dragged)
            }
        }
    }

    private fun <T> runOnUiThreadSync(block: () -> T): T {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return block()
        val latch = java.util.concurrent.CountDownLatch(1)
        var result: T? = null
        var error: Throwable? = null
        runOnUiThread {
            try { result = block() } catch (t: Throwable) { error = t } finally { latch.countDown() }
        }
        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- Immersive Translate

    private var immersive: WebExtension? = null
    private var immersiveStatus = "正在加载…"

    private fun installImmersiveTranslate() {
        val b = extensionManager.bundledById("{5efceaa7-f3a2-4e59-a54b-85319448e305}")!!
        extensionManager.prepareStartup(b) { useBuiltIn, kept ->
            installImmersiveTranslateAfterDecision(if (!useBuiltIn) kept else null)
        }
    }

    private fun installImmersiveTranslateAfterDecision(keptUpdated: WebExtension?) {
        val controller = runtime.webExtensionController
        val uri = "resource://android/assets/extensions/immersive-translate/"
        val id = "{5efceaa7-f3a2-4e59-a54b-85319448e305}"
        fun failed(err: Throwable?) {
            Log.e(EXT_TAG, "Immersive Translate install FAILED", err)
            onStartupExtensionSettled()
            runOnUiThread { immersiveStatus = "安装失败: ${err?.message ?: err}" }
        }
        fun ready(ext: WebExtension?) {
            immersiveReadyHandler = { e -> ready(e) }
            onStartupExtensionSettled()
            runOnUiThread {
                if (ext == null) {
                    failed(IllegalStateException("返回空扩展"))
                    return@runOnUiThread
                }
                immersive = ext
                ext.setTabDelegate(object : WebExtension.TabDelegate {
                    override fun onNewTab(extension: WebExtension, details: WebExtension.CreateTabDetails): GeckoResult<GeckoSession>? {
                        val url = details.url ?: return null
                        return GeckoResult.fromValue(runOnUiThreadSync { addTab(url, select = true, loadUrl = false, openSession = false).session })
                    }
                    override fun onOpenOptionsPage(extension: WebExtension) {
                        runOnUiThread { openImmersivePage("options.html") }
                    }
                })
                immersiveStatus = if (ext.metaData.enabled) "已启用" else "已停用"
                if (!ext.metaData.enabled && !prefs.getBoolean("immersiveDisabledByUser", false)) {
                    controller.enable(ext, WebExtensionController.EnableSource.APP).accept({ e ->
                        runOnUiThread {
                            immersive = e ?: ext
                            immersiveStatus = "已启用"
                            Log.i(EXT_TAG, "Immersive Translate ready: id=${immersive?.id} version=${immersive?.metaData?.version} enabled=${immersive?.metaData?.enabled}")
                        }
                    }, { err -> Log.e(EXT_TAG, "Immersive Translate enable FAILED", err) })
                } else {
                    Log.i(EXT_TAG, "Immersive Translate ready: id=${ext.id} version=${ext.metaData.version} enabled=${ext.metaData.enabled} builtIn=${ext.isBuiltIn} options=${ext.metaData.optionsPageUrl}")
                }
                controller.setAllowedInPrivateBrowsing(ext, true).accept(
                    { Log.i(EXT_TAG, "Immersive Translate allowed in private browsing") },
                    { err -> Log.w(EXT_TAG, "Immersive Translate private browsing failed", err) }
                )
            }
        }
        if (keptUpdated != null) {
            Log.i(EXT_TAG, "Immersive Translate: keeping updated version ${keptUpdated.metaData.version}")
            ready(keptUpdated)
            return
        }
        val b = extensionManager.bundledById(id)!!
        extensionManager.ensureOrRefreshBuiltIn(
            b,
            onReady = { ext -> if (!isFinishing && !isDestroyed) ready(ext) },
            onError = { err2 -> failed(err2) },
        )
    }

    private fun removePreviousBuiltInExtension(currentExt: WebExtension, name: String, prefix: String) {
        val controller = runtime.webExtensionController
        controller.list().accept({ extensions ->
            extensions?.filter { old ->
                old.isBuiltIn && old.id != currentExt.id &&
                    old.metaData.name == name && old.id.substringBefore('@') == prefix
            }?.forEach { old ->
                controller.uninstall(old).accept({
                    Log.i(EXT_TAG, "Removed previous built-in extension: $prefix")
                }, { err ->
                    Log.w(EXT_TAG, "Unable to remove previous built-in extension: $prefix", err)
                    controller.disable(old, WebExtensionController.EnableSource.APP).accept({}, { disableErr ->
                        Log.e(EXT_TAG, "Unable to disable previous built-in extension: $prefix", disableErr)
                    })
                })
            }
        }, { err ->
            Log.w(EXT_TAG, "Unable to list extensions for migration", err)
        })
    }

    private fun installYoutubeScroll() {
        val b = extensionManager.bundledById("youtube-scroll@jmbrowser.example")!!
        extensionManager.prepareStartup(b) { useBuiltIn, kept ->
            installYoutubeScrollAfterDecision(if (!useBuiltIn) kept else null)
        }
    }

    private fun installYoutubeScrollAfterDecision(keptUpdated: WebExtension?) {
        val controller = runtime.webExtensionController
        val uri = "resource://android/assets/extensions/youtube-scroll/"
        val id = "youtube-scroll@jmbrowser.example"
        fun ready(ext: WebExtension?) {
            youtubeScrollReadyHandler = { e -> ready(e) }
            onStartupExtensionSettled()
            Log.i(EXT_TAG, "YouTube scroll helper ready: id=${ext?.id} enabled=${ext?.metaData?.enabled}")
            if (ext != null) {
                removePreviousBuiltInExtension(ext, "JMBrowser YouTube 菜单滚动", "youtube-scroll")
                controller.setAllowedInPrivateBrowsing(ext, true)
                runOnUiThread {
                    // The first YouTube page may have opened before the helper finished installing.
                    if (!prefs.getBoolean("youtubeScrollInstalled", false)) {
                        prefs.edit().putBoolean("youtubeScrollInstalled", true).apply()
                    }
                }
            }
        }
        if (keptUpdated != null) {
            ready(keptUpdated)
            return
        }
        val b = extensionManager.bundledById(id)!!
        extensionManager.ensureOrRefreshBuiltIn(
            b,
            onReady = { ext -> if (!isFinishing && !isDestroyed) ready(ext) },
            onError = { e ->
                Log.e(EXT_TAG, "YouTube scroll helper install FAILED", e)
                onStartupExtensionSettled()
            },
        )
    }

    private fun openImmersivePage(page: String) {
        val ext = immersive
        if (ext == null) {
            toast("沉浸式翻译：$immersiveStatus")
            return
        }
        val base = ext.metaData.baseUrl
        val url = if (page == "options.html") ext.metaData.optionsPageUrl ?: base?.let { it + page } else base?.let { it + page }
        if (url != null) addTab(url, select = true) else toast("无法获取沉浸式翻译页面地址")
    }

    private fun showImmersiveDialog() {
        val ext = immersive
        val status = if (ext != null) (if (immersiveEnabled(ext)) "已启用 ✓" else "已停用") else immersiveStatus
        val b = AlertDialog.Builder(this)
            .setTitle("译 · 沉浸式翻译")
            .setMessage("状态：$status\n版本：${ext?.metaData?.version ?: "-"}\n\n浏览网页时，可点击页面上的沉浸式翻译悬浮按钮进行双语翻译。也可以在设置中开启自动翻译。")
            .setNegativeButton("关闭", null)
        if (ext != null) {
            b.setPositiveButton("打开翻译设置") { _, _ -> openImmersivePage("options.html") }
            b.setNeutralButton(if (immersiveEnabled(ext)) "停用" else "启用") { _, _ ->
                val c = runtime.webExtensionController
                val enable = !immersiveEnabled(ext)
                val result = if (enable) c.enable(immersive ?: ext, WebExtensionController.EnableSource.APP)
                    else c.disable(immersive ?: ext, WebExtensionController.EnableSource.APP)
                result.accept({ e ->
                    runOnUiThread {
                        immersiveEnabledOverride = enable
                        if (e != null) immersive = e
                        immersiveStatus = if (enable) "已启用" else "已停用"
                        prefs.edit().putBoolean("immersiveDisabledByUser", !enable).apply()
                        Log.i(EXT_TAG, "Immersive Translate toggled -> enabled=$enable")
                        current?.session?.reload()
                    }
                }, { err ->
                    Log.e(EXT_TAG, "Immersive Translate toggle failed", err)
                    runOnUiThread { toast("切换沉浸式翻译失败") }
                })
            }
        } else if (immersiveStatus.startsWith("安装失败")) {
            b.setPositiveButton("重试安装") { _, _ ->
                immersiveStatus = "正在加载…"
                installImmersiveTranslate()
            }
        }
        b.show()
    }

    private var immersiveEnabledOverride: Boolean? = null
    private fun immersiveEnabled(ext: WebExtension): Boolean =
        immersiveEnabledOverride ?: if (prefs.getBoolean("immersiveDisabledByUser", false)) false else ext.metaData.enabled

    // ---------------------------------------------------------------- permissions

    private val sitePermissionPrefs by lazy { getSharedPreferences("jmbrowser_site_permissions", MODE_PRIVATE) }
    private val pendingSitePrompts = mutableMapOf<String, MutableList<(Boolean) -> Unit>>()

    private class AndroidPermissionJob(val permissions: List<String>, val done: (Boolean) -> Unit)
    private val androidPermissionQueue = java.util.ArrayDeque<AndroidPermissionJob>()
    private var activeAndroidPermissionJob: AndroidPermissionJob? = null
    private val sessionDeniedAndroidPerms = HashSet<String>()

    private fun hasAndroidPermission(p: String): Boolean {
        if (ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED) return true
        // Approximate location is a valid user choice on Android 12+.
        return p == Manifest.permission.ACCESS_FINE_LOCATION &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestAndroidPermissions(permissions: List<String>, done: (Boolean) -> Unit) {
        runOnUiThread {
            androidPermissionQueue.addLast(AndroidPermissionJob(permissions, done))
            processAndroidPermissionQueue()
        }
    }

    private fun processAndroidPermissionQueue() {
        while (activeAndroidPermissionJob == null && androidPermissionQueue.isNotEmpty()) {
            val job = androidPermissionQueue.removeFirst()
            val missing = job.permissions.filterNot { hasAndroidPermission(it) }
            if (missing.isEmpty()) {
                job.done(true)
                continue
            }
            if (missing.any { it in sessionDeniedAndroidPerms }) {
                Log.i("JMBrowserPerm", "Android permission denied in current session: $missing")
                job.done(false)
                continue
            }
            activeAndroidPermissionJob = job
            try {
                androidPermLauncher.launch(missing.toTypedArray())
            } catch (e: Exception) {
                Log.e("JMBrowserPerm", "Unable to request Android permissions", e)
                activeAndroidPermissionJob = null
                job.done(false)
            }
        }
    }

    private fun onAndroidPermissionResult(grants: Map<String, Boolean>) {
        val job = activeAndroidPermissionJob ?: return
        activeAndroidPermissionJob = null
        val permanentlyDenied = mutableListOf<String>()
        job.permissions.forEach { p ->
            if (hasAndroidPermission(p)) {
                sessionDeniedAndroidPerms.remove(p)
            } else if (grants.containsKey(p)) {
                sessionDeniedAndroidPerms.add(p)
                if (!shouldShowRequestPermissionRationale(p)) {
                    permanentlyDenied.add(p)
                }
            }
        }
        val ok = job.permissions.all { hasAndroidPermission(it) }
        Log.i("JMBrowserPerm", "Android permissions result: $grants granted=$ok permanentlyDenied=$permanentlyDenied")
        job.done(ok)
        if (!ok && permanentlyDenied.isNotEmpty() && !isFinishing && !isDestroyed) {
            showPermissionSettingsPrompt()
        }
        processAndroidPermissionQueue()
    }

    private fun showPermissionSettingsPrompt() {
        try {
            AlertDialog.Builder(this)
                .setTitle("需要系统权限")
                .setMessage("系统已禁止再次弹窗请求该权限。如需使用此功能，请前往应用设置手动开启权限。")
                .setPositiveButton("前往设置") { _, _ ->
                    try {
                        val i = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                        startActivity(i)
                    } catch (_: Exception) {
                        toast("无法打开系统设置")
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        } catch (_: Exception) {}
    }

    private fun permissionOrigin(uri: String?): String {
        val raw = (uri ?: "").substringBefore("^")
        val parsed = Uri.parse(if (raw.startsWith("blob:")) raw.removePrefix("blob:") else raw)
        val scheme = parsed.scheme?.lowercase(java.util.Locale.ROOT) ?: return raw.ifBlank { "unknown" }
        val host = parsed.host?.lowercase(java.util.Locale.ROOT)
        if (host.isNullOrBlank()) {
            return if (scheme == "file") "file://" else "$scheme:" + (parsed.schemeSpecificPart ?: "")
        }
        val port = parsed.port
        val defaultPort = (scheme == "https" || scheme == "wss") && port == 443 ||
            (scheme == "http" || scheme == "ws") && port == 80
        val h = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
        return "$scheme://$h" + if (port >= 0 && !defaultPort) ":$port" else ""
    }

    private fun savedSiteDecision(key: String): Boolean? =
        if (sitePermissionPrefs.contains(key)) sitePermissionPrefs.getBoolean(key, false) else null

    private fun requestSiteDecision(keys: List<String>, origin: String, name: String, onShown: (() -> Unit)? = null, done: (Boolean) -> Unit) {
        runOnUiThread {
            val saved = keys.map { savedSiteDecision(it) }
            if (saved.any { it == false }) {
                Log.i("JMBrowserPerm", "Using saved deny: $keys")
                done(false)
                return@runOnUiThread
            }
            if (saved.all { it == true }) {
                Log.i("JMBrowserPerm", "Using saved allow: $keys")
                done(true)
                return@runOnUiThread
            }
            if (isFinishing || isDestroyed) {
                done(false)
                return@runOnUiThread
            }
            val unknown = keys.filterIndexed { i, _ -> saved[i] == null }
            val group = unknown.joinToString("\u0000")
            val existing = pendingSitePrompts[group]
            if (existing != null) {
                existing.add(done)
                return@runOnUiThread
            }
            pendingSitePrompts[group] = mutableListOf(done)
            var finished = false
            val finish: (Boolean) -> Unit = { allowed ->
                if (!finished) {
                    finished = true
                    val edit = sitePermissionPrefs.edit()
                    unknown.forEach { edit.putBoolean(it, allowed) }
                    edit.apply()
                    Log.i("JMBrowserPerm", "Saved decision allow=$allowed: $unknown")
                    val callbacks = pendingSitePrompts.remove(group).orEmpty()
                    callbacks.forEach { it(allowed) }
                }
            }
            try {
                Log.i("JMBrowserPerm", "Prompting: $unknown")
                AlertDialog.Builder(this)
                    .setTitle("网站权限请求")
                    .setMessage("$origin 请求$name\n此网站将记住你的选择。")
                    .setPositiveButton("允许") { _, _ -> finish(true) }
                    .setNegativeButton("拒绝") { _, _ -> finish(false) }
                    .setOnCancelListener { finish(false) }
                    .show()
                try { onShown?.invoke() } catch (_: Exception) {}
            } catch (e: Exception) {
                Log.e("JMBrowserPerm", "Unable to show permission dialog", e)
                // Don't persist a decision the user never made.
                if (!finished) {
                    finished = true
                    pendingSitePrompts.remove(group).orEmpty().forEach { it(false) }
                }
            }
        }
    }

    private fun sitePermissionKey(origin: String, type: String, thirdParty: String? = null): String {
        val a = JSONArray().put(origin).put(type)
        if (!thirdParty.isNullOrBlank() && permissionOrigin(thirdParty) != origin) a.put(permissionOrigin(thirdParty))
        return "site:$a"
    }

    private fun resetSitePermissions() {
        AlertDialog.Builder(this)
            .setTitle("重置网站权限")
            .setMessage("清除已记住的网站权限选择？下次网站请求摄像头、麦克风、位置等权限时会再次询问。")
            .setPositiveButton("重置") { _, _ ->
                sitePermissionPrefs.edit().clear().apply()
                sessionDeniedAndroidPerms.clear()
                runCatching {
                    runtime.storageController.clearData(StorageController.ClearFlags.PERMISSIONS)
                }
                toast("已重置网站权限")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------------------------------------------------------- lifecycle

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (fullscreen) {
            current?.session?.exitFullScreen()
            return
        }
        val t = current
        if (t != null && t.canGoBack) {
            t.session.goBack()
            return
        }
        if (tabs.size > 1 && currentIndex >= 0) {
            closeTab(currentIndex)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        tabs.forEachIndexed { i, t ->
            t.session.setActive(i == currentIndex)
            if (t.crashed && i == currentIndex) {
                recoverCrashedTab(t)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        videoGestureSm.onCancel()
        saveBookmarks()
    }

    override fun onDestroy() {
        if (::extensionManager.isInitialized) extensionManager.clearOnExtensionChanged(this)
        pendingFilePrompt?.let { p -> pendingFileResult?.complete(p.dismiss()) }
        pendingFilePrompt = null
        pendingFileResult = null
        if (::btnVideoFullscreen.isInitialized) btnVideoFullscreen.removeCallbacks(hideVideoFsPillRunnable)
        if (::videoGestureHud.isInitialized) videoGestureHud.hideNow()
        tabs.forEach {
            it.videoPort = null
            it.view.videoGestureInterceptor = null
            try {
                it.view.releaseSession()
                it.session.close()
            } catch (_: Exception) {
            }
        }
        tabs.clear()
        super.onDestroy()
    }
}
