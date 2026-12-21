package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.JsonValue.Arr
import ms.magnus.sdk.core.JsonValue.Bool
import ms.magnus.sdk.core.JsonValue.Null
import ms.magnus.sdk.core.JsonValue.Number
import ms.magnus.sdk.core.JsonValue.Obj
import ms.magnus.sdk.core.JsonValue.Str
import ms.magnus.sdk.support.Vectors
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.stringValue
import ms.magnus.sdk.support.vectorCounters
import ms.magnus.sdk.support.vectorObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentVectorTests {
    private fun <T> list(v: JsonValue?, parse: (JsonValue?) -> T?): List<T> {
        val arr = (v as? Arr)?.value ?: return emptyList()
        return arr.map { parse(it) ?: throw IllegalStateException("undecodable vector element") }
    }

    private fun report(failures: MutableList<String>, name: String, got: Boolean, want: JsonValue) {
        if (Bool(got) != want) failures.add("$name: got $got, want $want")
    }

    @Test
    fun segments() {
        val cases = Vectors.cases("segments")
        assertEquals(224, cases.size)
        val failures = ArrayList<String>()
        for (c in cases) {
            // `segments: null` is the TS `(segments || [])` case.
            val segments = list(c.input["segments"], Segment::fromJson)
            report(failures, c.name, SegmentUtils.isFitUserProps(segments, vectorObject(c.input["props"])), c.output)
        }
        assertEquals("${failures.size} of ${cases.size} failed", emptyList<String>(), failures)
    }

    private companion object {
        /** Native event counters are Long, so a string counter cannot reach the SDK; the case stays in the TS corpus only. */
        val SKIPPED_EVENT_COUNTER_CASES = setOf("counter as numeric string")
    }

    @Test
    fun eventCounters() {
        val cases = Vectors.cases("event-counters")
        assertEquals(34, cases.size)
        assertTrue("skip list names no case in the file", cases.any { it.name in SKIPPED_EVENT_COUNTER_CASES })
        val failures = ArrayList<String>()
        for (c in cases) {
            if (c.name in SKIPPED_EVENT_COUNTER_CASES) continue
            val conditions = list(c.input["conditions"], PerformedEvent::fromJson)
            report(failures, c.name, SegmentUtils.isFitEventCounters(conditions, vectorCounters(c.input["counters"])), c.output)
        }
        assertEquals("${failures.size} of ${cases.size} failed", emptyList<String>(), failures)
    }

    @Test
    fun idfm() {
        val cases = Vectors.cases("idfm")
        assertEquals(27, cases.size)
        val failures = ArrayList<String>()
        for (c in cases) {
            val filter = IdfmFilter.fromJson(c.input["condition"])
            report(failures, c.name, SegmentUtils.isFitIdfm(filter, c.input["idfm"].stringValue ?: ""), c.output)
        }
        assertEquals("${failures.size} of ${cases.size} failed", emptyList<String>(), failures)
    }

    // region model decoding

    @Test
    fun modelsDecodeServerJson() {
        val json = """
        {"country":"US","ip":"1.2.3.4",
         "remote_config":{"version":3,"groups":[],
           "conditions":[{"id":7,"name":"c","priority":2,"color":null,
             "segments":[{"id":1,"type":"version","option":"app_version","condition":">=","value":["1.2.3"]}],
             "performed_events":[{"id":1,"name":"purchase","condition":">=","count":"3","when":null,"where":null}],
             "idfm":{"id":1,"condition":"not_set","value":""}}],
           "parameters":[{"id":1,"key":"k","value":{"a_b":1},"conditions":[{"condition_id":7,"value":false}]}]},
         "experiments":[{"id":5,"name":"e","status":"running","new_users_only":true,"percentage":50,
           "segments":[],"performed_events":[],"idfm":null,
           "variants":[{"id":9,"name":"A","percentage":null,"parameters":[
             {"key":"k","value":1,"merge_value":true,"use_default_value":false}]}]}],
         "active_experiments":[{"experiment_id":5,"variant_id":9}],
         "experiments_stratification":[{"experiment_id":5,"stratification":[{"variant_id":9,"count":2,"country":"US","source":null}]}],
         "experiments_stratification_suggestion":[{"experiment_id":5,"variant_id":9}]}
        """
        val r = FetchConfigResponse.fromJson(JsonValue.parse(json))
        assertNotNull(r)
        r!!
        assertEquals("US", r.country)
        val cond = r.remoteConfig.conditions.first()
        assertEquals(Number(2.0), cond.priority)
        assertEquals(listOf<JsonValue>(Str("1.2.3")), cond.segments.first().value)
        assertEquals(Str("3"), cond.performedEvents.first().count)
        assertEquals(IdfmFilter("not_set", ""), cond.idfm)
        // Object keys inside values keep their snake_case.
        assertEquals(Obj(mapOf("a_b" to Number(1.0))), r.remoteConfig.parameters.first().value)
        assertEquals(listOf(ParameterCondition(7, Bool(false))), r.remoteConfig.parameters.first().conditions)
        val e = r.experiments.first()
        assertTrue(e.newUsersOnly)
        assertNull(e.idfm)
        assertNull(e.variants.first().percentage)
        assertTrue(e.variants.first().parameters.first().mergeValue)
        assertEquals(listOf(SelectedVariant(5, 9)), r.activeExperiments)
        assertEquals(listOf(SelectedVariant(5, 9)), r.experimentsStratificationSuggestion)
        // Raw rows keep a null distinct from an absent key.
        val row = r.experimentsStratification!!.first().stratification.first()
        assertEquals(Null, row["source"])
        assertFalse(row.containsKey("campaign_id"))
        // raw is the whole response, keys untouched, and round-trips.
        assertEquals(Str("1.2.3.4"), r.raw["ip"])
        assertEquals(r, FetchConfigResponse.fromJson(JsonValue.parse(r.toJson().toJson())))
        assertEquals(Str("US"), r.countryValue)
    }

    @Test
    fun missingFieldsAreLenient() {
        val r = FetchConfigResponse.fromJson(JsonValue.parse("""{"remote_config":{}}"""))!!
        assertNull(r.country)
        assertNull(r.countryValue)
        assertEquals(emptyList<Experiment>(), r.experiments)
        assertEquals(emptyList<Condition>(), r.remoteConfig.conditions)
        assertNull(r.experimentsStratification)
        val c = Condition.fromJson(JsonValue.parse("""{"id":1}"""))!!
        assertNull(c.priority)
        assertEquals(emptyList<Segment>(), c.segments)
        // explicit null priority differs from a missing one; explicit null country is kept as the tri-state
        assertEquals(Null, Condition.fromJson(JsonValue.parse("""{"id":1,"priority":null}"""))!!.priority)
        assertEquals(Null, FetchConfigResponse.fromJson(JsonValue.parse("""{"country":null,"remote_config":{}}"""))!!.countryValue)
    }

    @Test
    fun malformedElementDropsItsArray() {
        // Swift: one undecodable element fails the whole `[T]`, which `lenient` turns into the default.
        val c = Condition.fromJson(JsonValue.parse("""{"id":1,"segments":[{"type":"string"},5]}"""))!!
        assertEquals(emptyList<Segment>(), c.segments)
        val ok = Condition.fromJson(JsonValue.parse("""{"id":1,"segments":[{"type":"string"},{}]}"""))!!
        assertEquals(2, ok.segments.size)
        // wrong field types fall back to defaults
        val s = Segment.fromJson(JsonValue.parse("""{"type":1,"option":null,"condition":true,"value":"x"}"""))!!
        assertEquals(Segment(), s)
        // a response whose suggestion list has a broken element has no suggestion
        val r = FetchConfigResponse.fromJson(
            JsonValue.parse("""{"remote_config":{},"experiments_stratification_suggestion":[{"experiment_id":1}]}"""),
        )!!
        assertNull(r.experimentsStratificationSuggestion)
    }

    @Test
    fun responseWithoutRemoteConfigFails() {
        assertNull(FetchConfigResponse.fromJson(JsonValue.parse("""{"experiments":[]}""")))
        assertNull(FetchConfigResponse.fromJson(JsonValue.parse("""{"remote_config":5}""")))
        assertNull(FetchConfigResponse.fromJson(JsonValue.parse("[]")))
    }

    @Test
    fun truthyFlagsAndSelectedVariantEncoding() {
        val v = VariantParameter.fromJson(JsonValue.parse("""{"key":"k","merge_value":1,"use_default_value":"x"}"""))!!
        assertTrue(v.mergeValue)
        assertTrue(v.useDefaultValue)
        assertEquals(Null, v.value)
        assertEquals("""{"experiment_id":5,"variant_id":9}""", SelectedVariant(5, 9).toJson().toJson())
    }

    @Test
    fun idsAreSixtyFourBit() {
        // 2^31 does not fit an Int; it must decode intact, not to 0.
        val c = Condition.fromJson(JsonValue.parse("""{"id":2147483648}"""))!!
        assertEquals(2147483648L, c.id)
        assertEquals(4294967296L, Variant.fromJson(JsonValue.parse("""{"id":4294967296}"""))!!.id)
        assertEquals(2147483648L, Experiment.fromJson(JsonValue.parse("""{"id":2147483648}"""))!!.id)
        assertEquals(
            SelectedVariant(2147483648L, 2147483649L),
            SelectedVariant.fromJson(JsonValue.parse("""{"experiment_id":2147483648,"variant_id":2147483649}""")),
        )
        assertEquals("""{"experiment_id":2147483648,"variant_id":1}""", SelectedVariant(2147483648L, 1L).toJson().toJson())
        assertEquals(2147483648L, ParameterCondition.fromJson(JsonValue.parse("""{"condition_id":2147483648}"""))!!.conditionId)
        // 1.0 accepted, 1.5 / numeric string / bool rejected (id falls back to 0)
        assertEquals(1L, Condition.fromJson(JsonValue.parse("""{"id":1.0}"""))!!.id)
        assertEquals(0L, Condition.fromJson(JsonValue.parse("""{"id":1.5}"""))!!.id)
        assertEquals(0L, Condition.fromJson(JsonValue.parse("""{"id":"7"}"""))!!.id)
        assertEquals(0L, Condition.fromJson(JsonValue.parse("""{"id":true}"""))!!.id)
        // 2^63 is out of range
        assertEquals(0L, Condition.fromJson(JsonValue.parse("""{"id":9223372036854775808}"""))!!.id)
        // event counters above 2^31
        val counters = mapOf("e" to 3000000000L)
        assertTrue(SegmentUtils.isFitEventCounters(listOf(PerformedEvent("e", ">=", Number(2999999999.0))), counters))
        assertFalse(SegmentUtils.isFitEventCounters(listOf(PerformedEvent("e", ">", Number(3000000000.0))), counters))
    }

    // endregion
}
