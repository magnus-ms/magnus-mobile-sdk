package ms.magnus.sdk.core

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * JSON value used across the SDK (properties, config, wire payloads). Own parser and writer: `org.json` is a stub
 * in JVM unit tests and prints numbers differently from JS. Numbers are printed like JS `JSON.stringify`.
 */
internal sealed class JsonValue {
    object Null : JsonValue() {
        override fun toString(): String = "Null"
    }

    data class Bool(val value: Boolean) : JsonValue()

    data class Number(val value: Double) : JsonValue()

    data class Str(val value: String) : JsonValue()

    data class Arr(val value: List<JsonValue>) : JsonValue()

    /** Members keep insertion order. */
    data class Obj(val value: Map<String, JsonValue>) : JsonValue()

    /**
     * Serialised JSON. Object keys keep insertion order, or are sorted by UTF-16 code units with [sortedKeys].
     * Non-finite numbers cannot occur through [fromAny]; if built by hand they become `null`.
     */
    fun toJson(sortedKeys: Boolean = false): String {
        val sb = StringBuilder()
        write(this, sb, sortedKeys)
        return sb.toString()
    }

    companion object {
        private const val MAX_DEPTH = 512

        /** Parses JSON text (a top-level scalar is allowed); `null` when the text is not valid JSON. */
        fun parse(text: String): JsonValue? {
            return try {
                val p = Parser(text)
                p.skipWhitespace()
                val v = p.value(0)
                p.skipWhitespace()
                if (p.atEnd()) v else null
            } catch (e: ParseFailure) {
                null
            }
        }

        /**
         * Builds a value from a plain Kotlin/Java object. Returns `null` for an unsupported type and for NaN or
         * infinite numbers, at any depth. `null` is [Null]; a `Boolean` stays bool.
         */
        fun fromAny(value: Any?): JsonValue? = fromAny(value, 0)

        /** Nesting deeper than the parser's [MAX_DEPTH] (a self-containing list included) gives `null`. */
        private fun fromAny(value: Any?, depth: Int): JsonValue? {
            if (depth > MAX_DEPTH) return null
            return when (value) {
                null -> Null
                is JsonValue -> value
                is Boolean -> Bool(value)
                is String -> Str(value)
                is kotlin.Number -> when (value) {
                    is Int, is Long, is Short, is Byte, is Float, is Double -> {
                        val d = value.toDouble()
                        if (d.isNaN() || d.isInfinite()) null else Number(d)
                    }
                    else -> null
                }
                is Map<*, *> -> {
                    val out = LinkedHashMap<String, JsonValue>()
                    for ((k, item) in value) {
                        if (k !is String) return null
                        out[k] = fromAny(item, depth + 1) ?: return null
                    }
                    Obj(out)
                }
                is List<*> -> fromItems(value, depth)
                is Array<*> -> fromItems(value.asList(), depth)
                else -> null
            }
        }

        private fun fromItems(items: List<*>, depth: Int): JsonValue? {
            val out = ArrayList<JsonValue>(items.size)
            for (item in items) out.add(fromAny(item, depth + 1) ?: return null)
            return Arr(out)
        }

        // region writer

        private fun write(v: JsonValue, sb: StringBuilder, sortedKeys: Boolean) {
            when (v) {
                Null -> sb.append("null")
                is Bool -> sb.append(if (v.value) "true" else "false")
                is Number -> sb.append(if (v.value.isNaN() || v.value.isInfinite()) "null" else numberToString(v.value))
                is Str -> writeString(v.value, sb)
                is Arr -> {
                    sb.append('[')
                    var first = true
                    for (e in v.value) {
                        if (!first) sb.append(',')
                        first = false
                        write(e, sb, sortedKeys)
                    }
                    sb.append(']')
                }
                is Obj -> {
                    sb.append('{')
                    val keys = if (sortedKeys) v.value.keys.sorted() else v.value.keys
                    var first = true
                    for (k in keys) {
                        if (!first) sb.append(',')
                        first = false
                        writeString(k, sb)
                        sb.append(':')
                        write(v.value[k] ?: Null, sb, sortedKeys)
                    }
                    sb.append('}')
                }
            }
        }

        private const val HEX = "0123456789abcdef"

        private fun writeString(s: String, sb: StringBuilder) {
            sb.append('"')
            var i = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '"' -> sb.append("\\\"")
                    c == '\\' -> sb.append("\\\\")
                    c == '\b' -> sb.append("\\b")
                    c == '\u000C' -> sb.append("\\f")
                    c == '\n' -> sb.append("\\n")
                    c == '\r' -> sb.append("\\r")
                    c == '\t' -> sb.append("\\t")
                    c < ' ' -> appendEscape(c, sb)
                    Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
                        sb.append(c).append(s[i + 1])
                        i++
                    }
                    Character.isSurrogate(c) -> appendEscape(c, sb) // lone surrogate, as well-formed JSON.stringify
                    else -> sb.append(c)
                }
                i++
            }
            sb.append('"')
        }

        private fun appendEscape(c: Char, sb: StringBuilder) {
            val n = c.code
            sb.append("\\u")
            sb.append(HEX[(n shr 12) and 0xF]).append(HEX[(n shr 8) and 0xF])
            sb.append(HEX[(n shr 4) and 0xF]).append(HEX[n and 0xF])
        }

        /** `Number.prototype.toString()` for a finite double. */
        internal fun numberToString(d: Double): String {
            if (d == 0.0) return "0" // also -0
            if (d == Math.rint(d) && Math.abs(d) < 1e15) return d.toLong().toString()
            val negative = d < 0
            val exact = BigDecimal(Math.abs(d))
            // Shortest digit string that reads back as the same double (the closest one of that length).
            var rounded = exact
            for (p in 1..17) {
                val r = exact.round(MathContext(p, RoundingMode.HALF_EVEN))
                if (r.toDouble() == Math.abs(d)) {
                    rounded = r
                    break
                }
            }
            var digits = rounded.unscaledValue().toString()
            val n = digits.length - rounded.scale() // value = 0.DIGITS x 10^n
            digits = digits.trimEnd('0')
            if (digits.isEmpty()) digits = "0"
            val k = digits.length
            val out = StringBuilder()
            if (negative) out.append('-')
            when {
                n in k..21 -> {
                    out.append(digits)
                    repeat(n - k) { out.append('0') }
                }
                n in 1..21 -> out.append(digits, 0, n).append('.').append(digits, n, k)
                n > -6 && n <= 0 -> {
                    out.append("0.")
                    repeat(-n) { out.append('0') }
                    out.append(digits)
                }
                else -> {
                    val e = n - 1
                    out.append(digits[0])
                    if (k > 1) out.append('.').append(digits, 1, k)
                    out.append('e').append(if (e < 0) '-' else '+').append(Math.abs(e))
                }
            }
            return out.toString()
        }

        // endregion

        // region parser

        private class ParseFailure : Exception() {
            override fun fillInStackTrace(): Throwable = this
        }

        private class Parser(private val s: String) {
            private var pos = 0

            fun atEnd(): Boolean = pos >= s.length

            fun skipWhitespace() {
                while (pos < s.length) {
                    val c = s[pos]
                    if (c == ' ' || c == '\n' || c == '\r' || c == '\t') pos++ else break
                }
            }

            private fun fail(): Nothing = throw ParseFailure()

            fun value(depth: Int): JsonValue {
                if (depth > MAX_DEPTH || pos >= s.length) fail()
                return when (val c = s[pos]) {
                    '{' -> objectValue(depth)
                    '[' -> arrayValue(depth)
                    '"' -> Str(string())
                    't' -> literal("true", Bool(true))
                    'f' -> literal("false", Bool(false))
                    'n' -> literal("null", Null)
                    else -> if (c == '-' || c in '0'..'9') number() else fail()
                }
            }

            private fun literal(word: String, v: JsonValue): JsonValue {
                if (!s.startsWith(word, pos)) fail()
                pos += word.length
                return v
            }

            private fun objectValue(depth: Int): JsonValue {
                pos++ // {
                val out = LinkedHashMap<String, JsonValue>()
                skipWhitespace()
                if (pos < s.length && s[pos] == '}') {
                    pos++
                    return Obj(out)
                }
                while (true) {
                    skipWhitespace()
                    if (pos >= s.length || s[pos] != '"') fail()
                    val key = string()
                    skipWhitespace()
                    if (pos >= s.length || s[pos] != ':') fail()
                    pos++
                    skipWhitespace()
                    out[key] = value(depth + 1)
                    skipWhitespace()
                    if (pos >= s.length) fail()
                    when (s[pos++]) {
                        ',' -> continue
                        '}' -> return Obj(out)
                        else -> fail()
                    }
                }
            }

            private fun arrayValue(depth: Int): JsonValue {
                pos++ // [
                val out = ArrayList<JsonValue>()
                skipWhitespace()
                if (pos < s.length && s[pos] == ']') {
                    pos++
                    return Arr(out)
                }
                while (true) {
                    skipWhitespace()
                    out.add(value(depth + 1))
                    skipWhitespace()
                    if (pos >= s.length) fail()
                    when (s[pos++]) {
                        ',' -> continue
                        ']' -> return Arr(out)
                        else -> fail()
                    }
                }
            }

            private fun string(): String {
                pos++ // opening quote
                val sb = StringBuilder()
                while (true) {
                    if (pos >= s.length) fail()
                    val c = s[pos++]
                    when {
                        c == '"' -> return sb.toString()
                        c < ' ' -> fail()
                        c == '\\' -> {
                            if (pos >= s.length) fail()
                            when (s[pos++]) {
                                '"' -> sb.append('"')
                                '\\' -> sb.append('\\')
                                '/' -> sb.append('/')
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'u' -> {
                                    // Surrogate escapes are plain UTF-16 units: a valid pair joins, a lone one stays.
                                    if (pos + 4 > s.length) fail()
                                    var n = 0
                                    for (i in 0 until 4) {
                                        val h = hexDigit(s[pos + i])
                                        if (h < 0) fail()
                                        n = n * 16 + h
                                    }
                                    pos += 4
                                    sb.append(n.toChar())
                                }
                                else -> fail()
                            }
                        }
                        else -> sb.append(c)
                    }
                }
            }

            /** ASCII hex digits only: `Character.digit` also accepts fullwidth and other Unicode digits. */
            private fun hexDigit(c: Char): Int = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> -1
            }

            private fun number(): JsonValue {
                val start = pos
                if (s[pos] == '-') pos++
                if (pos >= s.length) fail()
                if (s[pos] == '0') {
                    pos++
                } else if (s[pos] in '1'..'9') {
                    while (pos < s.length && s[pos] in '0'..'9') pos++
                } else {
                    fail()
                }
                if (pos < s.length && s[pos] == '.') {
                    pos++
                    digits()
                }
                if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                    pos++
                    if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                    digits()
                }
                val d = s.substring(start, pos).toDouble()
                if (d.isInfinite()) fail()
                return Number(d)
            }

            private fun digits() {
                val from = pos
                while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos == from) fail()
            }
        }

        // endregion
    }
}
