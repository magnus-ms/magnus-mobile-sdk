package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.Js
import ms.magnus.sdk.core.JsonValue

/**
 * Loose-mode port of `clean`, `coerce` and `cmp` from `semver` 7 (as used by segment-utils).
 * Ported from the Magnus Web SDK; the golden vectors come from the real `semver` and win on any difference.
 */
internal object SemverLite {
    private class Parsed(val n: DoubleArray, val pre: List<Identifier>, val version: String)

    private sealed class Identifier {
        class Num(val value: Double) : Identifier()
        class Text(val value: String) : Identifier()

        val isNumeric: Boolean
            get() = when (this) {
                is Num -> true
                is Text -> allDigits(value)
            }

        val asText: String
            get() = when (this) {
                is Num -> value.toLong().toString()
                is Text -> value
            }
    }

    private const val MAX_SAFE = 9_007_199_254_740_991.0
    private const val WS = "\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF"
    private const val ID = "(?:[0-9]+|[0-9]*[a-zA-Z-][a-zA-Z0-9-]*)"
    private val loose = Regex(
        "^[v=$WS]*([0-9]+)\\.([0-9]+)\\.([0-9]+)(?:-?($ID(?:\\.$ID)*))?(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?\\z",
    )
    private val coerceRe = Regex("(^|[^0-9])([0-9]{1,16})(?:\\.([0-9]{1,16}))?(?:\\.([0-9]{1,16}))?(?:\\z|[^0-9])")

    private fun allDigits(s: String): Boolean = s.isNotEmpty() && s.all { it in '0'..'9' }

    private fun parse(v: String): Parsed? {
        if (v.length > 256) return null
        val m = loose.find(Js.trim(v)) ?: return null
        val n = doubleArrayOf(m.groupValues[1].toDouble(), m.groupValues[2].toDouble(), m.groupValues[3].toDouble())
        if (n.any { it > MAX_SAFE }) return null
        var pre: List<Identifier> = emptyList()
        val p = m.groups[4]?.value
        if (!p.isNullOrEmpty()) {
            pre = p.split(".").map { s ->
                val d = if (allDigits(s)) s.toDouble() else null
                if (d != null && d < MAX_SAFE) Identifier.Num(d) else Identifier.Text(s)
            }
        }
        var version = n.joinToString(".") { it.toLong().toString() }
        if (pre.isNotEmpty()) version += "-" + pre.joinToString(".") { it.asText }
        return Parsed(n, pre, version)
    }

    private fun numeric(i: Identifier): Double = when (i) {
        is Identifier.Num -> i.value
        is Identifier.Text -> i.value.toDoubleOrNull() ?: Double.NaN
    }

    private fun cmpId(a: Identifier, b: Identifier): Int {
        val an = a.isNumeric
        val bn = b.isNumeric
        if (an && bn) {
            val x = numeric(a)
            val y = numeric(b)
            return if (x == y) 0 else if (x < y) -1 else 1
        }
        if (an && !bn) return -1
        if (bn && !an) return 1
        val x = a.asText
        val y = b.asText
        if (Js.stringEquals(x, y)) return 0
        return if (x.compareTo(y) < 0) -1 else 1 // UTF-16 code units
    }

    /** Compares two versions; null when either is not a valid version (the JS throws). */
    private fun compare(x: String, y: String): Int? {
        val a = parse(x) ?: return null
        val b = parse(y) ?: return null
        for (i in 0 until 3) if (a.n[i] != b.n[i]) return if (a.n[i] < b.n[i]) -1 else 1
        if (a.pre.isEmpty()) return if (b.pre.isEmpty()) 0 else 1
        if (b.pre.isEmpty()) return -1
        var i = 0
        while (true) {
            if (i >= a.pre.size && i >= b.pre.size) return 0
            if (i >= b.pre.size) return 1
            if (i >= a.pre.size) return -1
            val c = cmpId(a.pre[i], b.pre[i])
            if (c != 0) return c
            i++
        }
    }

    /** `semver.clean(v, { loose: true })`. */
    fun clean(v: String): String? {
        val t = Js.trim(v)
        var start = 0
        while (start < t.length && (t[start] == '=' || t[start] == 'v')) start++
        return parse(t.substring(start))?.version
    }

    /** `semver.coerce(v, { loose: true })?.version`. Numbers are stringified like JS; other non-strings give null. */
    fun coerce(v: JsonValue): String? {
        val s = when (v) {
            is JsonValue.Number -> Js.numberToString(v.value)
            is JsonValue.Str -> v.value
            else -> return null
        }
        val m = coerceRe.find(s) ?: return null
        val major = m.groups[2]?.value ?: return null
        val minor = m.groups[3]?.value ?: "0"
        val patch = m.groups[4]?.value ?: "0"
        return parse("$major.$minor.$patch")?.version
    }

    /**
     * `semver.cmp(a, op, b)`. Returns null for an unknown operator (the JS throws);
     * also null when an operand that has to be parsed is not a valid version (the JS throws there too).
     */
    fun cmp(a: String, op: String, b: String): Boolean? = when (op) {
        "===" -> Js.stringEquals(a, b)
        "!==" -> !Js.stringEquals(a, b)
        "", "=", "==" -> compare(a, b)?.let { it == 0 }
        "!=" -> compare(a, b)?.let { it != 0 }
        ">" -> compare(a, b)?.let { it > 0 }
        ">=" -> compare(a, b)?.let { it >= 0 }
        "<" -> compare(a, b)?.let { it < 0 }
        "<=" -> compare(a, b)?.let { it <= 0 }
        else -> null
    }
}
