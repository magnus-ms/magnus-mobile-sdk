package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.Js
import ms.magnus.sdk.core.JsonValue

/** Line-by-line port of `@magnus-ms/react-native-segment-utils` 11.0.0. TS quirks are reproduced on purpose. */
internal object SegmentUtils {
    /** A TS exception inside the segment check. */
    private class Thrown : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    /**
     * `isFitUserProps`: true when no segment is unfit.
     * A TS exception inside one segment check is caught there and counts as "fits"; here every such
     * place ([Thrown]) makes that segment fit.
     */
    fun isFitUserProps(segments: List<Segment>, props: Map<String, JsonValue>): Boolean =
        !segments.any { s ->
            try {
                isUnfit(s, props)
            } catch (e: Thrown) {
                false
            }
        }

    /** `isFitEventCounters`. A counter of 0 or a missing counter is unfit for every comparison. */
    fun isFitEventCounters(conditions: List<PerformedEvent>, counters: Map<String, Long>): Boolean =
        !conditions.any { s ->
            val c = counters[s.name]
            val count = s.count
            if (s.condition == "not_set") {
                c != null
            } else if (s.condition.isNotEmpty() && count != null && Js.truthy(count)) {
                if (c == null || c == 0L) {
                    true
                } else {
                    !compareNumeric(JsonValue.Number(c.toDouble()), s.condition, listOf(JsonValue.Number(Js.number(count))))
                }
            } else {
                false
            }
        }

    /** `isFitIDFM`: the filter applies only when both `condition` and `value` are truthy. */
    fun isFitIdfm(filter: IdfmFilter?, idfm: String): Boolean {
        val condition = filter?.condition
        val value = filter?.value
        if (condition.isNullOrEmpty() || value.isNullOrEmpty()) return true
        return try {
            compareString(JsonValue.Str(idfm), condition, listOf(JsonValue.Str(value)))
        } catch (e: Thrown) {
            false
        }
    }

    // region segment check

    /** The body of the `find` callback: true means the segment is unfit. */
    private fun isUnfit(s: Segment, props: Map<String, JsonValue>): Boolean {
        val prop = props[s.option]
        val value = s.value
        if (s.condition == "set") {
            return prop == null
        } else if (s.condition == "not_set") {
            return prop != null
        } else if (s.condition.isNotEmpty() && value != null && value.isNotEmpty()) {
            if (prop == null) return true
            if (s.type == "version" && isOperator(s.condition)) {
                return !compareVersion(prop, s.condition, value)
            } else if (s.type == "numeric") {
                return !compareNumeric(prop, s.condition, value)
            } else if (s.type == "string") {
                return !compareString(prop, s.condition, value)
            }
        }
        return false
    }

    private fun isOperator(c: String): Boolean =
        c in listOf("===", "!==", "", "=", "==", "!=", ">", ">=", "<", "<=")

    private fun compareVersion(prop: JsonValue, condition: String, values: List<JsonValue>): Boolean {
        // The whole TS function sits in try/catch returning false.
        val pv = SemverLite.clean(Js.string(prop)) ?: SemverLite.coerce(prop)
        if (pv == null || pv.isEmpty()) return false
        val value = if (condition != "=" && condition != "!=") values.take(1) else values
        for (v in value) {
            // `semver.clean(v)` calls `v.trim()`: a non-string element throws, which fails the whole comparison
            // (elements before it were already tried by `some`, which stops at the first true).
            val str = (v as? JsonValue.Str)?.value ?: return false
            val vv = SemverLite.clean(str) ?: SemverLite.coerce(v)
            if (vv == null || vv.isEmpty()) continue
            val r = SemverLite.cmp(pv, condition, vv) ?: return false // semver.cmp threw
            if (r) return true
        }
        return false
    }

    /** `compareNumeric`: values are not coerced, `=` / `!=` use SameValueZero (`Array.includes`). */
    private fun compareNumeric(prop: JsonValue, condition: String, value: List<JsonValue>): Boolean {
        val p = JsonValue.Number(Js.number(prop))
        val first = value.firstOrNull() ?: return false
        return when (condition) {
            "<", "<=", ">", ">=" -> Js.compare(p, condition, first)
            "=" -> value.any { Js.sameValueZero(it, p) }
            "!=" -> !value.any { Js.sameValueZero(it, p) }
            else -> false
        }
    }

    /** `compareString`: throws when a value is not a string (`i.toLowerCase()` on a number or null). */
    private fun compareString(prop: JsonValue, condition: String, value: List<JsonValue>): Boolean {
        val p = Js.string(prop).lowercase()
        val v = ArrayList<String>(value.size)
        for (i in value) {
            val s = (i as? JsonValue.Str)?.value ?: throw Thrown()
            v.add(s.lowercase())
        }
        val first = v.firstOrNull() ?: return false
        return when (condition) {
            "<", "<=", ">", ">=" -> Js.compare(JsonValue.Str(p), condition, JsonValue.Str(first))
            "=" -> v.any { Js.stringEquals(it, p) }
            "!=" -> !v.any { Js.stringEquals(it, p) }
            "contains" -> containsFound(p, v)
            "not_contains" -> !containsFound(p, v)
            else -> false
        }
    }

    /**
     * Boolean of `v.find(i => p.includes(i))`: `find` returns the first matching string, so an empty string
     * (always included) that comes first is found and is falsy. `String.contains` is by UTF-16 code units.
     */
    private fun containsFound(p: String, v: List<String>): Boolean {
        for (i in v) {
            if (p.contains(i)) return i.isNotEmpty()
        }
        return false
    }

    // endregion
}
