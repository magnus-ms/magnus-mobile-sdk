package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.Js
import ms.magnus.sdk.core.JsonValue

/**
 * Coerces config values to the types of the app's defaults, as the Magnus Web SDK does.
 * Only keys of `defaults` survive.
 */
internal object Normalize {
    fun run(values: Map<String, JsonValue>, defaults: Map<String, JsonValue>): Map<String, JsonValue> {
        val out = LinkedHashMap<String, JsonValue>()
        for ((key, def) in defaults) out[key] = convertType(values[key], def)
        return out
    }

    /** `convertType(value, def)`; null is JS `undefined`. */
    private fun convertType(value: JsonValue?, def: JsonValue): JsonValue {
        if (value == null || value == JsonValue.Null) return def
        return when (def) {
            // `value || def`
            is JsonValue.Str -> if (Js.truthy(value)) value else def
            // `JSON.parse(value as string)`: a non-string goes through String() first; failure gives the default
            is JsonValue.Obj, is JsonValue.Arr -> Js.parse(Js.string(value)) ?: def
            is JsonValue.Bool -> JsonValue.Bool(Js.truthy(value))
            else -> value
        }
    }
}
