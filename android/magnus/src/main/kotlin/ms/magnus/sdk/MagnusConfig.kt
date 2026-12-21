package ms.magnus.sdk

import ms.magnus.sdk.core.JavaNull
import ms.magnus.sdk.core.Js
import ms.magnus.sdk.core.JsonValue
import java.util.Collections
import java.util.Objects

/**
 * Typed access to the remote config values, for the keys of the app's `defaults` only.
 * Values are already normalized to the types of the defaults.
 */
public class MagnusConfig internal constructor(private val values: Map<String, JsonValue>) {
    /** A string as is; a number or a boolean as its JS string; anything else, and a missing key, is "". */
    public fun getString(key: String): String = when (val v = values[key]) {
        is JsonValue.Str -> v.value
        is JsonValue.Number -> Js.numberToString(v.value)
        is JsonValue.Bool -> if (v.value) "true" else "false"
        else -> ""
    }

    /** `true` or `false` as is, otherwise JS truthiness; a missing key is false. */
    public fun getBoolean(key: String): Boolean = when (val v = values[key]) {
        null -> false
        is JsonValue.Bool -> v.value
        else -> Js.truthy(v)
    }

    /**
     * A number (truncated toward zero, clamped to the `Int` range) or a numeric string; anything else, NaN and
     * infinities are 0.
     */
    public fun getInt(key: String): Int {
        val d = getDouble(key)
        if (d.isNaN() || d.isInfinite()) return 0
        if (d >= Int.MAX_VALUE.toDouble()) return Int.MAX_VALUE
        if (d <= Int.MIN_VALUE.toDouble()) return Int.MIN_VALUE
        return d.toInt()
    }

    /** A number or a numeric string; anything else is 0. */
    public fun getDouble(key: String): Double = when (val v = values[key]) {
        is JsonValue.Number -> if (v.value.isNaN() || v.value.isInfinite()) 0.0 else v.value
        is JsonValue.Str -> parseDouble(v.value)
        else -> 0.0
    }

    /**
     * The value as plain Kotlin objects: `Map<String, Any?>`, `List<Any?>`, `String`, `Double`, `Boolean`, or null
     * for a JSON null and for a key that is not in the defaults.
     */
    public fun getValue(key: String): Any? = values[key]?.let { toPlain(it) }

    /** The JSON text of the value; null for a key that is not in the defaults. */
    public fun getJson(key: String): String? = values[key]?.toJson()

    private fun toPlain(v: JsonValue): Any? = when (v) {
        JsonValue.Null -> null
        is JsonValue.Bool -> v.value
        is JsonValue.Number -> v.value
        is JsonValue.Str -> v.value
        is JsonValue.Arr -> v.value.map { toPlain(it) }
        is JsonValue.Obj -> v.value.mapValues { toPlain(it.value) }
    }

    private companion object {
        private val DECIMAL = Regex("[+-]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][+-]?[0-9]+)?")
        private val HEX = Regex("[+-]?0[xX]([0-9a-fA-F]+\\.?[0-9a-fA-F]*|\\.[0-9a-fA-F]+)([pP][+-]?[0-9]+)?")

        /** Swift `Double(String)` after trimming whitespace; a non-finite or unparseable result is 0. */
        fun parseDouble(raw: String): Double {
            val s = Js.trim(raw) // JS whitespace exactly: not U+001C..U+001F, as Swift
            val d = when {
                DECIMAL.matches(s) -> s.toDoubleOrNull()
                HEX.matches(s) -> (if (s.contains('p') || s.contains('P')) s else s + "p0").toDoubleOrNull()
                else -> null
            } ?: return 0.0
            return if (d.isNaN() || d.isInfinite()) 0.0 else d
        }
    }
}
