package ms.magnus.sdk.support

import ms.magnus.sdk.core.JsonValue

// Port of Support/VectorValues.swift.

/** The members of an object value, empty for anything else. */
internal fun vectorObject(v: JsonValue?): Map<String, JsonValue> = (v as? JsonValue.Obj)?.value ?: emptyMap()

/** Number members of an object as longs (the counters of the vectors); other members are skipped. */
internal fun vectorCounters(v: JsonValue?): Map<String, Long> {
    val out = LinkedHashMap<String, Long>()
    for ((k, x) in vectorObject(v)) {
        if (x is JsonValue.Number) out[k] = x.value.toLong()
    }
    return out
}

/** `_mapValues(_keyBy(parameters, 'key'), 'value')`: with duplicate keys the last one wins. */
internal fun configValues(parameters: List<ms.magnus.sdk.mutator.Parameter>): Map<String, JsonValue> {
    val out = LinkedHashMap<String, JsonValue>()
    for (p in parameters) out[p.key] = p.value
    return out
}

/**
 * Equal, or both strings parse as a JSON object/array and the parsed values are equal
 * (`JSON.stringify` key order is not compared).
 */
internal fun sameConfigValue(a: JsonValue?, b: JsonValue?): Boolean {
    if (a == b) return true
    if (a !is JsonValue.Str || b !is JsonValue.Str) return false
    val px = ms.magnus.sdk.core.Js.parse(a.value) ?: return false
    val py = ms.magnus.sdk.core.Js.parse(b.value) ?: return false
    return (px is JsonValue.Obj || px is JsonValue.Arr) && px == py
}

/** Differences between two `values` maps, null when they match. */
internal fun configValuesDiff(got: Map<String, JsonValue>, want: JsonValue?): String? {
    val w = vectorObject(want)
    val keys = (got.keys + w.keys).toSortedSet()
    val bad = keys.filter { !sameConfigValue(got[it], w[it]) }
    if (bad.isEmpty()) return null
    return bad.joinToString("; ") { k ->
        "$k: got ${got[k]?.let { ms.magnus.sdk.core.Js.stringify(it) } ?: "missing"}, " +
            "want ${w[k]?.let { ms.magnus.sdk.core.Js.stringify(it) } ?: "missing"}"
    }
}
