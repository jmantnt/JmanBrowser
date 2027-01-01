package top.jman.jmbrowser

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import org.mozilla.geckoview.WebExtension
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 扩展管理面板：查看扩展、检查更新、在线更新、本地导入 .xpi、启用/停用与恢复内置版本。 */
class ExtensionManagerDialog(
    private val activity: Activity,
    private val manager: ExtensionUpdateManager,
    private val pickXpi: () -> Unit,
    private val onChanged: () -> Unit,
) {
    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(activity, id)

    private val container = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(8), dp(16), dp(8))
    }
    private val scroll = ScrollView(activity).apply { addView(container) }
    private var dialog: AlertDialog? = null
    private val errors = HashMap<String, String>()
    private val infos = HashMap<String, String>()
    private var importStatus: String? = null
    private var rendering = false

    private val listener: () -> Unit = { render() }

    fun show() {
        val d = AlertDialog.Builder(activity)
            .setTitle("🧩 扩展管理")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .create()
        dialog = d
        d.setOnDismissListener {
            manager.removeListener(listener)
            onChanged()
        }
        manager.addListener(listener)
        d.show()
        manager.refreshInstalled {
            render()
        }
    }

    fun onImportPicked(uri: Uri) {
        importStatus = "正在读取并校验所选扩展…"
        render()
        val input = try {
            activity.contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            null
        }
        if (input == null) {
            importStatus = "无法读取所选文件"
            render()
            return
        }
        manager.stageLocalImport(input) { staged, err ->
            if (staged == null) {
                importStatus = err ?: "无法读取所选文件"
                render()
                Toast.makeText(activity, importStatus, Toast.LENGTH_LONG).show()
                return@stageLocalImport
            }
            if (activity.isFinishing || activity.isDestroyed) {
                manager.cancelLocalImport(staged)
                return@stageLocalImport
            }
            val dispName = staged.manifest.name?.takeIf { it.isNotBlank() } ?: staged.id
            val perms = staged.manifest.permissions
            val permSummary = if (perms.isEmpty()) "无声明权限" else perms.take(12).joinToString("、") + if (perms.size > 12) " 等 ${perms.size} 项" else ""
            val msg = buildString {
                append("名称：").append(dispName).append("\n")
                append("版本：").append(staged.version).append("\n")
                append("ID：").append(staged.id).append("\n")
                append("声明权限：").append(permSummary)
                if (staged.overridesBuiltInName != null) {
                    append("\n\n⚠️ 注意：该扩展 ID 与内置扩展「").append(staged.overridesBuiltInName).append("」相同，安装后将覆盖内置版本（后续仍可恢复内置版本）。")
                }
            }
            var decided = false
            try {
                AlertDialog.Builder(activity)
                    .setTitle("确认安装本地扩展")
                    .setMessage(msg)
                    .setPositiveButton("确认安装") { _, _ ->
                        decided = true
                        manager.confirmLocalImport(staged, { s -> importStatus = s; render() }) { result ->
                            importStatus = result.message
                            if (result.success) {
                                val ext = result.extension
                                if (ext != null) rememberDisabledChoice(ext.id, ext.metaData.enabled)
                            }
                            render()
                            if (!activity.isFinishing && !activity.isDestroyed) {
                                Toast.makeText(activity, result.message, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    .setNegativeButton("取消") { _, _ ->
                        decided = true
                        manager.cancelLocalImport(staged)
                        importStatus = "已取消安装"
                        render()
                    }
                    .setOnDismissListener {
                        if (!decided) {
                            manager.cancelLocalImport(staged)
                            importStatus = "已取消安装"
                            render()
                        }
                    }
                    .show()
            } catch (e: Exception) {
                manager.cancelLocalImport(staged)
                importStatus = "无法显示确认弹窗"
                render()
            }
        }
    }

    private fun rememberDisabledChoice(id: String, enabled: Boolean) {
        val prefs = activity.getSharedPreferences("jmbrowser", Activity.MODE_PRIVATE)
        when (id) {
            "uBlock0@raymondhill.net" -> prefs.edit().putBoolean("uboDisabledByUser", !enabled).apply()
            "{5efceaa7-f3a2-4e59-a54b-85319448e305}" -> prefs.edit().putBoolean("immersiveDisabledByUser", !enabled).apply()
        }
    }

    private fun button(label: String, accent: Boolean = false, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = label
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(color(if (accent) R.color.bg_deep else R.color.text))
        if (accent) {
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(color(R.color.accent))
            }
        } else {
            setBackgroundResource(R.drawable.bg_button)
        }
        setPadding(dp(14), dp(8), dp(14), dp(8))
        minHeight = dp(44)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
            topMargin = dp(6)
        }
    }

    private fun badge(label: String, fg: Int, bg: Int): TextView = TextView(activity).apply {
        text = label
        textSize = 12f
        setTextColor(fg)
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(bg)
        }
        setPadding(dp(8), dp(2), dp(8), dp(2))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(6)
        }
    }

    private fun card(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(color(R.color.bar))
            setStroke(dp(1), color(R.color.stroke))
        }
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        }
    }

    private fun text(s: String, size: Float, c: Int, bold: Boolean = false): TextView = TextView(activity).apply {
        text = s
        textSize = size
        setTextColor(c)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun render() {
        if (activity.isFinishing || activity.isDestroyed) return
        val d = dialog ?: return
        if (!d.isShowing || rendering) return
        rendering = true
        val oldY = scroll.scrollY
        container.removeAllViews()

        // 顶部操作区
        val header = card()
        val statusText = when {
            manager.checking -> "正在检查更新…"
            manager.lastCheckMessage != null -> manager.lastCheckMessage!!
            manager.availableUpdates.isNotEmpty() -> "发现 ${manager.availableUpdates.size} 个扩展可更新"
            else -> "可在线更新的扩展会在启动后定期自动检查，也可以随时手动检查。"
        }
        header.addView(text(statusText, 15f, color(if (manager.availableUpdates.isNotEmpty() && !manager.checking) R.color.accent_orange else R.color.text_dim)))
        val last = manager.store.lastCheckAt
        if (last > 0) {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            header.addView(text("上次检查：${fmt.format(Date(last))}", 13f, color(R.color.text_dim)))
        }
        val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(button(if (manager.checking) "检查中…" else "检查更新", accent = true) {
            if (!manager.checking) {
                manager.checkForUpdates(manual = true) { _, err ->
                    if (err != null) Toast.makeText(activity, err, Toast.LENGTH_SHORT).show()
                    render()
                }
            }
        })
        actions.addView(button(if (manager.importing) "正在导入…" else "从本地导入 .xpi") {
            if (!manager.importing) pickXpi()
        })
        header.addView(actions)
        importStatus?.let { header.addView(text(it, 14f, color(R.color.text)).apply { setPadding(0, dp(6), 0, 0) }) }
        container.addView(header)

        val records = manager.store.records()
        val shown = HashSet<String>()
        for (b in manager.bundled) {
            shown.add(b.id)
            container.addView(extensionCard(b.id, b, records[b.id]))
        }
        val others = manager.installed.values.filter { it.id !in shown }
        if (others.isNotEmpty()) {
            container.addView(text("本地导入的扩展", 14f, color(R.color.text_dim)).apply { setPadding(dp(4), dp(4), dp(4), dp(6)) })
            for (ext in others) container.addView(extensionCard(ext.id, null, records[ext.id]))
        }
        container.addView(text("在线更新仅通过 HTTPS 下载，并校验文件完整性与扩展 ID；更新失败时会保留当前可用版本。自研内置扩展随应用版本一起更新。", 12f, color(R.color.text_dim)).apply {
            setPadding(dp(4), dp(2), dp(4), dp(4))
        })
        scroll.post { scroll.scrollTo(0, oldY) }
        rendering = false
    }

    private fun extensionCard(id: String, b: ExtensionUpdateManager.Bundled?, record: ExtensionUpdateStateStore.Record?): View {
        val ext: WebExtension? = manager.installed[id]
        val c = card()
        val name = b?.name ?: ext?.metaData?.name ?: id
        val version = ext?.metaData?.version ?: b?.bundledVersion ?: "-"
        val enabled = ext?.metaData?.enabled ?: false

        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(text(name, 18f, color(R.color.text), bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        if (ext != null) {
            @Suppress("UseSwitchCompatOrMaterialCode")
            val sw = Switch(activity).apply {
                isChecked = enabled
                text = if (enabled) "已启用" else "已停用"
                setTextColor(color(R.color.text_dim))
                setOnClickListener {
                    val want = isChecked
                    isEnabled = false
                    manager.setEnabled(ext, want) { result ->
                        if (result == null) Toast.makeText(activity, "切换失败", Toast.LENGTH_SHORT).show()
                        rememberDisabledChoice(id, result?.metaData?.enabled ?: enabled)
                        render()
                    }
                }
            }
            titleRow.addView(sw)
        }
        c.addView(titleRow)

        val badgeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        val sourceLabel = when {
            ext == null -> "未安装"
            b == null -> "本地导入"
            ext.isBuiltIn && b.kind == ExtensionUpdateManager.Kind.SELF_BUILT -> "自研内置"
            ext.isBuiltIn -> "内置"
            record?.source == ExtensionUpdateStateStore.Source.LOCAL -> "本地导入"
            else -> "已在线更新"
        }
        badgeRow.addView(badge(sourceLabel, color(R.color.text), color(R.color.tab_active)))
        badgeRow.addView(text("版本 $version", 14f, color(R.color.text_dim)))
        c.addView(badgeRow)

        val busyText = manager.busy[id]
        val available = manager.availableUpdates[id]
        val err = errors[id]
        val info = infos[id]
        when {
            busyText != null -> c.addView(text(busyText, 14f, color(R.color.accent)).apply { setPadding(0, dp(6), 0, 0) })
            err != null -> c.addView(text(err, 14f, color(R.color.danger)).apply { setPadding(0, dp(6), 0, 0) })
            info != null -> c.addView(text(info, 14f, color(R.color.text_dim)).apply { setPadding(0, dp(6), 0, 0) })
            available != null && ExtensionVersionComparator.isNewer(available, version) ->
                c.addView(text("可更新：v$version → v$available", 14f, color(R.color.accent_orange)).apply { setPadding(0, dp(6), 0, 0) })
            b?.kind == ExtensionUpdateManager.Kind.SELF_BUILT ->
                c.addView(text("随应用版本更新", 13f, color(R.color.text_dim)).apply { setPadding(0, dp(6), 0, 0) })
        }

        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        if (b?.kind == ExtensionUpdateManager.Kind.AMO) {
            val hasUpdate = available != null && ExtensionVersionComparator.isNewer(available, version)
            if (busyText == null) {
                row.addView(button(if (err != null) "重试更新" else "更新", accent = hasUpdate || err != null) {
                    errors.remove(id)
                    infos.remove(id)
                    manager.updateExtension(id, { render() }) { result ->
                        if (result.success) {
                            errors.remove(id)
                            infos.remove(id)
                            if (!activity.isFinishing && !activity.isDestroyed) {
                                Toast.makeText(activity, "$name 已更新到 ${result.extension?.metaData?.version ?: ""}", Toast.LENGTH_SHORT).show()
                            }
                        } else if (result.alreadyUpToDate) {
                            errors.remove(id)
                            infos[id] = result.message
                        } else {
                            infos.remove(id)
                            errors[id] = result.message
                        }
                        render()
                    }
                    render()
                })
            }
        }
        if (manager.canRestoreBuiltIn(id)) {
            row.addView(button("恢复内置版本") {
                AlertDialog.Builder(activity)
                    .setTitle("恢复内置版本")
                    .setMessage("将移除「$name」当前的 $version 版本，恢复为应用内置的 ${b?.bundledVersion ?: ""} 版本。")
                    .setPositiveButton("恢复") { _, _ ->
                        manager.restoreBuiltIn(id) { result ->
                            errors.remove(id)
                            Toast.makeText(activity, result.message, Toast.LENGTH_SHORT).show()
                            render()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            })
        }
        if (b == null && ext != null && !ext.isBuiltIn) {
            row.addView(button("卸载") {
                AlertDialog.Builder(activity)
                    .setTitle("卸载扩展")
                    .setMessage("确定卸载「$name」吗？")
                    .setPositiveButton("卸载") { _, _ ->
                        manager.uninstallUserExtension(id) { result ->
                            Toast.makeText(activity, result.message, Toast.LENGTH_SHORT).show()
                            render()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            })
        }
        if (row.childCount > 0) c.addView(row)
        c.addView(text("ID：$id", 11f, color(R.color.text_dim)).apply { setPadding(0, dp(6), 0, 0) })
        return c
    }
}
