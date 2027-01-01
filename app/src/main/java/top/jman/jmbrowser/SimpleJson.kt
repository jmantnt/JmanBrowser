package top.jman.jmbrowser

/**
 * 极简 JSON 解析器（仅依赖 Kotlin 标准库），用于解析扩展商店元数据和扩展 manifest，
 * 这样纯逻辑可以在 JVM 单元测试中直接运行，而不依赖 Android 的 org.json。
 */
object SimpleJson {
    class ParseException(message: String) : Exception(message)

    fun parse(text: String): Any? {
        val p = Parser(text.removePrefix("\uFEFF"))
        p.skipWs()
        val v = p.value(0)
        p.skipWs()
        if (!p.atEnd()) throw ParseException("JSON 末尾有多余内容")
        return v
    }

    @Suppress("UNCHECKED_CAST")
    fun obj(v: Any?): Map<String, Any?>? = v as? Map<String, Any?>

    fun str(o: Map<String, Any?>?, key: String): String? = o?.get(key) as? String

    fun long(o: Map<String, Any?>?, key: String): Long? = when (val v = o?.get(key)) {
        is Long -> v
        is Double -> if (v == Math.floor(v)) v.toLong() else null
        else -> null
    }

    private class Parser(val s: String) {
        var i = 0
        fun atEnd() = i >= s.length
        fun skipWs() { while (i < s.length && (s[i] == ' ' || s[i] == '\n' || s[i] == '\r' || s[i] == '\t')) i++ }

        fun value(depth: Int): Any? {
            if (depth > 200) throw ParseException("JSON 嵌套过深")
            if (atEnd()) throw ParseException("JSON 意外结束")
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c.isDigit()) number() else throw ParseException("JSON 非法字符 '$c'")
            }
        }

        fun literal(lit: String, v: Any?): Any? {
            if (!s.startsWith(lit, i)) throw ParseException("JSON 非法字面量")
            i += lit.length
            return v
        }

        fun obj(depth: Int): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++ // {
            skipWs()
            if (!atEnd() && s[i] == '}') { i++; return m }
            while (true) {
                skipWs()
                if (atEnd() || s[i] != '"') throw ParseException("JSON 对象缺少键")
                val k = string()
                skipWs()
                if (atEnd() || s[i] != ':') throw ParseException("JSON 对象缺少冒号")
                i++
                skipWs()
                m[k] = value(depth + 1)
                skipWs()
                if (atEnd()) throw ParseException("JSON 对象未结束")
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return m }
                    else -> throw ParseException("JSON 对象分隔符错误")
                }
            }
        }

        fun arr(depth: Int): List<Any?> {
            val l = ArrayList<Any?>()
            i++ // [
            skipWs()
            if (!atEnd() && s[i] == ']') { i++; return l }
            while (true) {
                skipWs()
                l.add(value(depth + 1))
                skipWs()
                if (atEnd()) throw ParseException("JSON 数组未结束")
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return l }
                    else -> throw ParseException("JSON 数组分隔符错误")
                }
            }
        }

        fun string(): String {
            val sb = StringBuilder()
            i++ // opening quote
            while (true) {
                if (atEnd()) throw ParseException("JSON 字符串未结束")
                val c = s[i++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (atEnd()) throw ParseException("JSON 转义未结束")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw ParseException("JSON unicode 转义错误")
                                val code = s.substring(i, i + 4).toIntOrNull(16) ?: throw ParseException("JSON unicode 转义错误")
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> throw ParseException("JSON 非法转义 '$e'")
                        }
                    }
                    c < ' ' -> throw ParseException("JSON 字符串包含控制字符")
                    else -> sb.append(c)
                }
            }
        }

        fun number(): Any {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == 'e' || s[i] == 'E' || s[i] == '+' || s[i] == '-')) i++
            val t = s.substring(start, i)
            if (!Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?").matches(t)) throw ParseException("JSON 非法数字")
            return if (t.contains('.') || t.contains('e') || t.contains('E')) t.toDouble() else (t.toLongOrNull() ?: t.toDouble())
        }
    }
}
