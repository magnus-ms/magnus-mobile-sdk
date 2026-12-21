package ms.magnus.sdk.core

import ms.magnus.sdk.core.JsonValue.Arr
import ms.magnus.sdk.core.JsonValue.Bool
import ms.magnus.sdk.core.JsonValue.Null
import ms.magnus.sdk.core.JsonValue.Number
import ms.magnus.sdk.core.JsonValue.Obj
import ms.magnus.sdk.core.JsonValue.Str

/**
 * JavaScript value semantics on [JsonValue], for line-by-line ports of the TypeScript Mutator logic.
 * Arrays and objects follow JS coercion rules (`[]` -> "", `{}` -> "[object Object]").
 * Verified against golden vectors generated from the real JS (`test-vectors/js.json`, `merge.json`).
 * Strings compare by UTF-16 code units (`String.compareTo` and `String.equals` on the JVM), as in JS.
 */
internal object Js {
    // region String()

    /** `String(v)`. */
    fun string(v: JsonValue): String = when (v) {
        Null -> "null"
        is Bool -> if (v.value) "true" else "false"
        is Number -> numberToString(v.value)
        is Str -> v.value
        // Array.prototype.join(","): null elements become "".
        is Arr -> v.value.joinToString(",") { if (it == Null) "" else string(it) }
        is Obj -> "[object Object]"
    }

    /** `Number.prototype.toString()` for a double. */
    fun numberToString(d: Double): String {
        if (d.isNaN()) return "NaN"
        if (d.isInfinite()) return if (d < 0) "-Infinity" else "Infinity"
        return JsonValue.numberToString(d)
    }

    // endregion

    // region Number()

    /** `Number(v)`. */
    fun number(v: JsonValue): Double = when (v) {
        Null -> 0.0
        is Bool -> if (v.value) 1.0 else 0.0
        is Number -> v.value
        is Str -> stringToNumber(v.value)
        is Arr, is Obj -> stringToNumber(string(v))
    }

    private fun isWhitespace(c: Char): Boolean = when (c.code) {
        0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0xA0, 0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000, 0xFEFF -> true
        in 0x2000..0x200A -> true
        else -> false
    }

    /** `String.prototype.trim()` (JS WhiteSpace and LineTerminator set). */
    fun trim(s: String): String {
        var start = 0
        var end = s.length
        while (end > start && isWhitespace(s[end - 1])) end--
        while (start < end && isWhitespace(s[start])) start++
        return s.substring(start, end)
    }

    private fun isDigit(c: Char): Boolean = c in '0'..'9'

    private fun hexDigitValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /** StringToNumber: trim, empty -> 0, hex/octal/binary, Infinity, otherwise a strict decimal literal. */
    private fun stringToNumber(raw: String): Double {
        val s = trim(raw)
        if (s.isEmpty()) return 0.0
        if (s.length > 2 && s[0] == '0') {
            val radix = when (s[1]) {
                'x', 'X' -> 16
                'o', 'O' -> 8
                'b', 'B' -> 2
                else -> 0
            }
            if (radix != 0) {
                var value = 0.0
                for (i in 2 until s.length) {
                    val digit = hexDigitValue(s[i])
                    if (digit < 0 || digit >= radix) return Double.NaN
                    value = value * radix + digit
                }
                return value
            }
        }
        var i = 0
        var sign = 1.0
        if (s[0] == '+' || s[0] == '-') {
            if (s[0] == '-') sign = -1.0
            i = 1
        }
        if (s.substring(i) == "Infinity") return sign * Double.POSITIVE_INFINITY
        // StrDecimalLiteral: digits [. digits?] | . digits, then optional exponent.
        var j = i
        val intDigits = StringBuilder()
        while (j < s.length && isDigit(s[j])) intDigits.append(s[j++])
        val fracDigits = StringBuilder()
        if (j < s.length && s[j] == '.') {
            j++
            while (j < s.length && isDigit(s[j])) fracDigits.append(s[j++])
        }
        if (intDigits.isEmpty() && fracDigits.isEmpty()) return Double.NaN
        var expPart = ""
        if (j < s.length && (s[j] == 'e' || s[j] == 'E')) {
            j++
            var expSign = ""
            if (j < s.length && (s[j] == '+' || s[j] == '-')) expSign = s[j++].toString()
            val expDigits = StringBuilder()
            while (j < s.length && isDigit(s[j])) expDigits.append(s[j++])
            if (expDigits.isEmpty()) return Double.NaN
            expPart = "e$expSign$expDigits"
        }
        if (j != s.length) return Double.NaN
        val literal = (if (intDigits.isEmpty()) "0" else intDigits.toString()) + "." +
            (if (fracDigits.isEmpty()) "0" else fracDigits.toString()) + expPart
        val d = literal.toDoubleOrNull() ?: return Double.NaN
        return sign * d
    }

    // endregion

    // region truthiness and equality

    /** JS truthiness. Arrays and objects are always truthy. */
    fun truthy(v: JsonValue): Boolean = when (v) {
        Null -> false
        is Bool -> v.value
        is Number -> !(v.value == 0.0 || v.value.isNaN())
        is Str -> v.value.isNotEmpty()
        is Arr, is Obj -> true
    }

    /** `a === b`. Arrays and objects compare by identity in JS; two distinct values here are never identical. */
    fun strictEquals(a: JsonValue, b: JsonValue): Boolean = when {
        a == Null && b == Null -> true
        a is Bool && b is Bool -> a.value == b.value
        a is Number && b is Number -> a.value == b.value // primitive compare: NaN != NaN, 0 == -0
        a is Str && b is Str -> stringEquals(a.value, b.value)
        else -> false
    }

    /** JS string equality: by UTF-16 code units. */
    fun stringEquals(a: String, b: String): Boolean = a == b

    /** SameValueZero (`Array.prototype.includes`): like `===` but NaN equals NaN. */
    fun sameValueZero(a: JsonValue, b: JsonValue): Boolean {
        if (a is Number && b is Number && a.value.isNaN() && b.value.isNaN()) return true
        return strictEquals(a, b)
    }

    // endregion

    // region relational comparison

    /**
     * `a < b`, `a <= b`, `a > b`, `a >= b` by the JS abstract relational comparison.
     * Two strings compare by UTF-16 code units; otherwise both sides go through ToNumber and NaN gives false.
     * An unknown operator returns false.
     */
    fun compare(a: JsonValue, op: String, b: JsonValue): Boolean {
        val pa = toPrimitive(a)
        val pb = toPrimitive(b)
        if (pa is Str && pb is Str) {
            val c = pa.value.compareTo(pb.value)
            return when (op) {
                "<" -> c < 0
                ">" -> c > 0
                "<=" -> c <= 0
                ">=" -> c >= 0
                else -> false
            }
        }
        val x = number(pa)
        val y = number(pb)
        return when (op) {
            "<" -> x < y
            ">" -> x > y
            "<=" -> x <= y
            ">=" -> x >= y
            else -> false
        }
    }

    private fun toPrimitive(v: JsonValue): JsonValue = when (v) {
        is Arr, is Obj -> Str(string(v))
        else -> v
    }

    // endregion

    // region JSON

    /**
     * `JSON.stringify(v)`. Integer-like object keys come first in ascending order, then the other keys sorted
     * by UTF-16 code units (the same as the Swift SDK; it does not keep the insertion order either).
     */
    fun stringify(v: JsonValue): String {
        val sb = StringBuilder()
        writeJson(v, sb)
        return sb.toString()
    }

    /** `JSON.parse(s)`; null when `s` is not valid JSON. */
    fun parse(s: String): JsonValue? = JsonValue.parse(s)

    private fun writeJson(v: JsonValue, sb: StringBuilder) {
        when (v) {
            is Arr -> {
                sb.append('[')
                v.value.forEachIndexed { i, e ->
                    if (i > 0) sb.append(',')
                    writeJson(e, sb)
                }
                sb.append(']')
            }
            is Obj -> {
                sb.append('{')
                orderedKeys(v.value).forEachIndexed { i, k ->
                    if (i > 0) sb.append(',')
                    sb.append(Str(k).toJson()).append(':')
                    writeJson(v.value[k] ?: Null, sb)
                }
                sb.append('}')
            }
            else -> sb.append(v.toJson())
        }
    }

    private fun arrayIndex(key: String): Int? {
        if (key.isEmpty() || key.length > 10 || !key.all { it in '0'..'9' }) return null
        if (key.length > 1 && key[0] == '0') return null
        val n = key.toLong()
        return if (n < 4_294_967_295L && n <= Int.MAX_VALUE) n.toInt() else null
    }

    private fun orderedKeys(o: Map<String, JsonValue>): List<String> {
        val ints = ArrayList<Pair<Int, String>>()
        val others = ArrayList<String>()
        for (k in o.keys) {
            val n = arrayIndex(k)
            if (n != null) ints.add(n to k) else others.add(k)
        }
        ints.sortBy { it.first }
        others.sort()
        return ints.map { it.second } + others
    }

    // endregion

    // region lodash merge

    /**
     * `lodash.merge(target, source)` on the JSON domain, returning the merged value (inputs are not mutated).
     * - missing or null target: starts from `{}`;
     * - primitive target: returned unchanged;
     * - arrays merge by index; an object merged into an array only touches integer-index keys;
     * - an array or object source value replaces a non-container value with a fresh container;
     * - `null` in the source is assigned;
     * - a top-level string source spreads its UTF-16 code units as index keys; number, bool and null sources do nothing.
     *
     * Divergence: an index more than 65 536 past the end of an array target is ignored (JS would build a sparse array).
     */
    fun merge(target: JsonValue?, source: JsonValue): JsonValue = when (target) {
        null, Null -> mergeContainer(Obj(LinkedHashMap()), source)
        is Obj, is Arr -> mergeContainer(target, source)
        else -> target
    }

    private fun entries(source: JsonValue): List<Pair<String, JsonValue>> = when (source) {
        is Obj -> source.value.map { it.key to it.value }
        is Arr -> source.value.mapIndexed { i, e -> i.toString() to e }
        is Str -> source.value.mapIndexed { i, c -> i.toString() to Str(c.toString()) }
        else -> emptyList()
    }

    private fun slot(container: JsonValue, key: String): JsonValue? = when (container) {
        is Obj -> container.value[key]
        is Arr -> arrayIndex(key)?.let { if (it < container.value.size) container.value[it] else null }
        else -> null
    }

    private fun assign(container: JsonValue, key: String, value: JsonValue): JsonValue = when (container) {
        is Obj -> Obj(LinkedHashMap(container.value).also { it[key] = value })
        is Arr -> {
            val i = arrayIndex(key)
            if (i == null || i >= container.value.size + 65_536) {
                container
            } else {
                val list = ArrayList(container.value)
                while (list.size <= i) list.add(Null)
                list[i] = value
                Arr(list)
            }
        }
        else -> container
    }

    private fun mergeContainer(container: JsonValue, source: JsonValue): JsonValue {
        var result = container
        for ((key, sv) in entries(source)) {
            result = when (sv) {
                is Arr -> {
                    val existing = slot(result, key)
                    assign(result, key, mergeContainer(if (existing is Arr) existing else Arr(emptyList()), sv))
                }
                is Obj -> {
                    val existing = slot(result, key)
                    val inner = when (existing) {
                        is Obj, is Arr -> existing
                        else -> Obj(LinkedHashMap())
                    }
                    assign(result, key, mergeContainer(inner, sv))
                }
                else -> assign(result, key, sv)
            }
        }
        return result
    }

    // endregion
}
