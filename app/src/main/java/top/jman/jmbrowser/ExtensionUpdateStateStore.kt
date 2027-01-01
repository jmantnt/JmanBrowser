package top.jman.jmbrowser

/** 简单键值存储抽象，便于在单元测试中替换 SharedPreferences。 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun getLong(key: String, default: Long): Long
    fun putLong(key: String, value: Long)
}

class MapKeyValueStore : KeyValueStore {
    private val map = HashMap<String, Any>()
    override fun getString(key: String): String? = map[key] as? String
    override fun putString(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
    override fun getLong(key: String, default: Long): Long = map[key] as? Long ?: default
    override fun putLong(key: String, value: Long) { map[key] = value }
}

/**
 * 记录已通过在线更新或本地导入安装的扩展（非内置副本）。
 */
class ExtensionUpdateStateStore(private val kv: KeyValueStore) {

    enum class Source { ONLINE, LOCAL }

    data class Record(
        val id: String,
        val version: String,
        val timestamp: Long,
        val source: Source,
    )

    companion object {
        const val PREFS_NAME = "jmbrowser_extension_updates"
        private const val KEY_RECORDS = "records"
        private const val KEY_LAST_CHECK = "lastCheckAt"
        private const val KEY_AVAILABLE = "availableUpdates"
        const val STARTUP_CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
    }

    @Synchronized
    fun records(): Map<String, Record> {
        val raw = kv.getString(KEY_RECORDS) ?: return emptyMap()
        val root = try { SimpleJson.obj(SimpleJson.parse(raw)) } catch (e: Exception) { null } ?: return emptyMap()
        val out = LinkedHashMap<String, Record>()
        for ((id, v) in root) {
            val o = SimpleJson.obj(v) ?: continue
            val version = SimpleJson.str(o, "version") ?: continue
            val source = if (SimpleJson.str(o, "source") == Source.LOCAL.name) Source.LOCAL else Source.ONLINE
            out[id] = Record(id, version, SimpleJson.long(o, "timestamp") ?: 0L, source)
        }
        return out
    }

    fun record(id: String): Record? = records()[id]

    @Synchronized
    fun put(record: Record) {
        val all = LinkedHashMap(records())
        all[record.id] = record
        save(all)
    }

    @Synchronized
    fun remove(id: String) {
        val all = LinkedHashMap(records())
        if (all.remove(id) != null) save(all)
    }

    private fun save(all: Map<String, Record>) {
        val sb = StringBuilder("{")
        all.values.forEachIndexed { index, r ->
            if (index > 0) sb.append(',')
            sb.append(quote(r.id)).append(":{\"version\":").append(quote(r.version))
                .append(",\"timestamp\":").append(r.timestamp)
                .append(",\"source\":").append(quote(r.source.name)).append('}')
        }
        sb.append('}')
        kv.putString(KEY_RECORDS, sb.toString())
    }

    var lastCheckAt: Long
        get() = kv.getLong(KEY_LAST_CHECK, 0L)
        set(value) = kv.putLong(KEY_LAST_CHECK, value)

    fun shouldRunStartupCheck(now: Long): Boolean {
        val last = lastCheckAt
        if (last <= 0L) return true
        if (now < last) return true // 时钟回拨
        return now - last >= STARTUP_CHECK_INTERVAL_MS
    }

    /** 上次检查发现的可用更新：扩展 ID -> 远端版本。 */
    @Synchronized
    fun availableUpdates(): Map<String, String> {
        val raw = kv.getString(KEY_AVAILABLE) ?: return emptyMap()
        val root = try { SimpleJson.obj(SimpleJson.parse(raw)) } catch (e: Exception) { null } ?: return emptyMap()
        return root.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()
    }

    @Synchronized
    fun setAvailableUpdates(updates: Map<String, String>) {
        val sb = StringBuilder("{")
        updates.entries.forEachIndexed { index, e ->
            if (index > 0) sb.append(',')
            sb.append(quote(e.key)).append(':').append(quote(e.value))
        }
        sb.append('}')
        kv.putString(KEY_AVAILABLE, sb.toString())
    }

    private fun quote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.append('"').toString()
    }
}

/** 启动时决定使用内置扩展还是保留已热更新的普通扩展。 */
object ExtensionStartupPolicy {
    enum class Action {
        /** 正常调用 ensureBuiltIn 加载 APK 内置版本。 */
        USE_BUILT_IN,
        /** 已安装的普通扩展比 APK 内置版本新，跳过 ensureBuiltIn。 */
        KEEP_UPDATED,
        /** 普通扩展不比内置版本新（或来源不明），先卸载普通扩展再加载内置版本。 */
        RESTORE_BUILT_IN,
    }

    data class Installed(val version: String, val builtIn: Boolean)

    fun decide(
        bundledVersion: String,
        installed: Installed?,
        record: ExtensionUpdateStateStore.Record?,
    ): Action {
        if (installed == null || installed.builtIn) return Action.USE_BUILT_IN
        // 普通扩展：只有由本应用更新/导入记录且确实比内置版本新时才保留。
        if (record == null) return Action.RESTORE_BUILT_IN
        return if (ExtensionVersionComparator.compare(installed.version, bundledVersion) > 0) {
            Action.KEEP_UPDATED
        } else {
            Action.RESTORE_BUILT_IN
        }
    }

    /** 当已安装的内置扩展版本低于 APK 内置版本时，需要用 installBuiltIn 强制刷新。 */
    fun shouldRefreshBuiltIn(bundledVersion: String, installedVersion: String?): Boolean {
        if (installedVersion.isNullOrBlank()) return false
        return ExtensionVersionComparator.compare(bundledVersion, installedVersion) > 0
    }
}
