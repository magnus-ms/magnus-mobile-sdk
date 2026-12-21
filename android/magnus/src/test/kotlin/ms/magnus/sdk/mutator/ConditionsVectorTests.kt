package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.JsonValue.Number
import ms.magnus.sdk.core.JsonValue.Str
import ms.magnus.sdk.support.Vectors
import ms.magnus.sdk.support.configValues
import ms.magnus.sdk.support.configValuesDiff
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.vectorCounters
import ms.magnus.sdk.support.vectorObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConditionsVectorTests {
    private fun <T> list(v: JsonValue?, parse: (JsonValue?) -> T?): List<T> {
        val arr = (v as? JsonValue.Arr)?.value ?: return emptyList()
        return arr.map { parse(it) ?: throw IllegalStateException("undecodable vector element") }
    }

    @Test
    fun conditions() {
        val cases = Vectors.cases("conditions")
        assertEquals(27, cases.size)
        val failures = ArrayList<String>()
        for (c in cases) {
            val result = Conditions.activate(
                conditions = list(c.input["conditions"], Condition::fromJson),
                parameters = list(c.input["parameters"], Parameter::fromJson),
                props = vectorObject(c.input["props"]),
                counters = vectorCounters(c.input["counters"]),
            )
            val diff = configValuesDiff(configValues(result), c.output["values"])
            if (diff != null) failures.add("${c.name}: $diff")
        }
        assertEquals("${failures.size} of ${cases.size} failed", emptyList<String>(), failures)
    }

    /** lodash `orderBy(priority, desc)`: missing first, then null, then numbers descending; ties keep array order. */
    @Test
    fun priorityOrderSortsMissingNullAndNumbers() {
        val fit = Segment(type = "string", option = "geo_country", condition = "=", value = listOf(Str("US")))
        val conditions = listOf(
            Condition(id = 1, priority = Number(1.0), segments = listOf(fit)),
            Condition(id = 2, priority = JsonValue.Null, segments = listOf(fit)),
            Condition(id = 3, priority = null, segments = listOf(fit)),
            Condition(id = 4, priority = Number(7.0), segments = listOf(fit)),
        )
        fun winner(ids: List<Long>): JsonValue {
            val p = Parameter(
                key = "k",
                value = Str("default"),
                conditions = ids.map { ParameterCondition(conditionId = it, value = Number(it.toDouble())) },
            )
            return Conditions.activate(conditions, listOf(p), mapOf("geo_country" to Str("US")), emptyMap())[0].value
        }
        assertEquals(Number(3.0), winner(listOf(1, 2, 3, 4)))
        assertEquals(Number(2.0), winner(listOf(1, 2, 4)))
        assertEquals(Number(4.0), winner(listOf(1, 4)))
    }

    /** `priority: null` and a missing priority sort differently, so decoding must keep them apart. */
    @Test
    fun priorityNullIsKeptApartFromMissing() {
        val nul = Condition.fromJson(JsonValue.parse("""{"id":1,"priority":null}"""))!!
        val missing = Condition.fromJson(JsonValue.parse("""{"id":1}"""))!!
        val string = Condition.fromJson(JsonValue.parse("""{"id":1,"priority":"10"}"""))!!
        assertEquals(JsonValue.Null, nul.priority)
        assertNull(missing.priority)
        assertEquals(Str("10"), string.priority)
    }

    /** Ids above 2^31 must not collide: 2147483648 is a different condition from 0. */
    @Test
    fun conditionIdsAboveIntRangeAreDistinct() {
        val p = Parameter(
            key = "k",
            value = Str("default"),
            conditions = listOf(ParameterCondition(conditionId = 2147483648L, value = Str("big"))),
        )
        val zero = Condition(id = 0)
        val big = Condition(id = 2147483648L)
        assertEquals(Str("default"), Conditions.activate(listOf(zero), listOf(p), emptyMap(), emptyMap())[0].value)
        assertEquals(Str("big"), Conditions.activate(listOf(big), listOf(p), emptyMap(), emptyMap())[0].value)
    }
}
