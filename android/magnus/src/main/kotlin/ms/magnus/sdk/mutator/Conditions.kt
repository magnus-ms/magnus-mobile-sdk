package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.Js
import ms.magnus.sdk.core.JsonValue

/** Line-by-line port of `@magnus-ms/react-native-mutator` 11.0.0 `conditions.ts` (`activate`). */
internal object Conditions {
    /**
     * Each parameter takes the value of the first fitting condition, in descending priority order,
     * that the parameter has a value for. Other parameters keep their value.
     */
    fun activate(
        conditions: List<Condition>,
        parameters: List<Parameter>,
        props: Map<String, JsonValue>,
        counters: Map<String, Long>,
    ): List<Parameter> {
        val fitting = orderByPriorityDesc(conditions).filter { condition ->
            SegmentUtils.isFitUserProps(condition.segments, props) &&
                SegmentUtils.isFitEventCounters(condition.performedEvents, counters) &&
                SegmentUtils.isFitIdfm(condition.idfm, props)
        }
        return parameters.map { parameter ->
            for (condition in fitting) {
                // _find(parameter.conditions, c => c.condition_id === condition.id); the first hit wins
                val c = parameter.conditions.firstOrNull { it.conditionId == condition.id }
                if (c != null) return@map parameter.copy(value = c.value)
            }
            parameter
        }
    }

    /**
     * `_orderBy(conditions, ['priority'], ['desc'])`: lodash `compareMultiple`, i.e. `compareAscending` negated,
     * then the original index, so equal priorities keep array order. Insertion sort, deterministic even for an
     * inconsistent comparator (mixed string and number priorities).
     */
    fun orderByPriorityDesc(conditions: List<Condition>): List<Condition> {
        fun precedes(aIndex: Int, a: Condition, bIndex: Int, b: Condition): Boolean {
            val r = compareAscending(a.priority, b.priority)
            if (r != 0) return -r < 0
            return aIndex < bIndex
        }
        val sorted = ArrayList<Pair<Int, Condition>>()
        for ((offset, element) in conditions.withIndex()) {
            var i = sorted.size
            while (i > 0 && precedes(offset, element, sorted[i - 1].first, sorted[i - 1].second)) i -= 1
            sorted.add(i, offset to element)
        }
        return sorted.map { it.second }
    }

    /** lodash `_compareAscending` on JSON values; null is `undefined`. */
    fun compareAscending(value: JsonValue?, other: JsonValue?): Int {
        // value !== other
        if (value == null && other == null) return 0
        if (value != null && other != null && Js.strictEquals(value, other)) return 0
        val valIsDefined = value != null
        val valIsNull = value == JsonValue.Null
        val valIsReflexive = isReflexive(value)
        val othIsDefined = other != null
        val othIsNull = other == JsonValue.Null
        val othIsReflexive = isReflexive(other)

        if ((!othIsNull && relational(value, ">", other)) ||
            (valIsNull && othIsDefined && othIsReflexive) ||
            (!valIsDefined && othIsReflexive) ||
            !valIsReflexive
        ) {
            return 1
        }
        if ((!valIsNull && relational(value, "<", other)) ||
            (othIsNull && valIsDefined && valIsReflexive) ||
            (!othIsDefined && valIsReflexive) ||
            !othIsReflexive
        ) {
            return -1
        }
        return 0
    }

    /** `v === v`: false only for NaN. */
    private fun isReflexive(v: JsonValue?): Boolean = !(v is JsonValue.Number && v.value.isNaN())

    /** JS relational operator; `undefined` on either side converts to NaN, so false. */
    private fun relational(a: JsonValue?, op: String, b: JsonValue?): Boolean {
        if (a == null || b == null) return false
        return Js.compare(a, op, b)
    }
}

/**
 * `isFitIDFM(filter, props.idfm)`. `compareString` applies `String()` to the prop, so a missing idfm
 * compares as "undefined" (only when the filter applies).
 */
internal fun SegmentUtils.isFitIdfm(filter: IdfmFilter?, props: Map<String, JsonValue>): Boolean =
    isFitIdfm(filter, props["idfm"]?.let { Js.string(it) } ?: "undefined")
