package top.jman.jmbrowser

/**
 * Mozilla 风格的版本号比较（与 Firefox / AMO 使用的 nsIVersionComparator 规则一致）。
 * 版本按 "." 分段，每段拆成 <数字A><字符串B><数字C><字符串D>：
 * - 数字按数值比较；
 * - 字符串按字典序比较，且任何非空字符串都小于“没有字符串”（因此 1.0pre < 1.0a < 1.0）；
 * - "+" 视为把前一个数字加一并接上 "pre"；
 * - "*" 视为无穷大；缺失的段按 0 处理（1.62 与 1.62.0 相等）。
 */
object ExtensionVersionComparator {

    private class Part {
        var numA: Long = 0
        var strB: String? = null
        var numC: Long = 0
        var extraD: String? = null
    }

    fun compare(a: String?, b: String?): Int {
        val partsA = split(a)
        val partsB = split(b)
        var ia = 0
        var ib = 0
        while (ia < partsA.size || ib < partsB.size) {
            val pa = if (ia < partsA.size) parse(partsA[ia]) else Part()
            val pb = if (ib < partsB.size) parse(partsB[ib]) else Part()
            val r = compareParts(pa, pb)
            if (r != 0) return r
            ia++
            ib++
        }
        return 0
    }

    fun isNewer(remote: String?, current: String?): Boolean {
        if (remote.isNullOrBlank() || current.isNullOrBlank()) return false
        return compare(remote, current) > 0
    }

    private fun split(v: String?): List<String> {
        val s = v?.trim().orEmpty()
        if (s.isEmpty()) return emptyList()
        return s.split('.')
    }

    private fun parse(raw: String): Part {
        val p = Part()
        if (raw == "*") {
            p.numA = Int.MAX_VALUE.toLong()
            p.strB = ""
            return p
        }
        var i = 0
        val start = i
        if (i < raw.length && (raw[i] == '-' || raw[i] == '+')) i++
        val digitsStart = i
        while (i < raw.length && raw[i].isDigit()) i++
        val hasDigits = i > digitsStart
        p.numA = if (hasDigits || (i > start && raw[start] == '-')) safeLong(raw.substring(start, i)) else 0
        if (!hasDigits && raw.getOrNull(start) == '+') {
            // "+" alone is not a number; treat as string start
            i = start
            p.numA = 0
        }
        if (i >= raw.length) return p
        if (raw[i] == '+') {
            p.numA += 1
            p.strB = "pre"
            return p
        }
        var j = i
        while (j < raw.length && !(raw[j].isDigit() || raw[j] == '+' || raw[j] == '-')) j++
        p.strB = raw.substring(i, j)
        if (j >= raw.length) return p
        var k = j
        if (raw[k] == '-' || raw[k] == '+') k++
        val dStart = k
        while (k < raw.length && raw[k].isDigit()) k++
        p.numC = if (k > dStart) safeLong(raw.substring(j, k)) else 0
        if (k < raw.length) p.extraD = raw.substring(k)
        return p
    }

    private fun safeLong(s: String): Long = s.toLongOrNull()?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() } ?: 0

    private fun compareParts(a: Part, b: Part): Int {
        var r = a.numA.compareTo(b.numA)
        if (r != 0) return r
        r = compareNullableStrings(a.strB, b.strB)
        if (r != 0) return r
        r = a.numC.compareTo(b.numC)
        if (r != 0) return r
        return compareNullableStrings(a.extraD, b.extraD)
    }

    /** 任何字符串都排在“没有字符串”之前。 */
    private fun compareNullableStrings(a: String?, b: String?): Int {
        if (a == null) return if (b != null) 1 else 0
        if (b == null) return -1
        return a.compareTo(b).let { if (it < 0) -1 else if (it > 0) 1 else 0 }
    }
}
