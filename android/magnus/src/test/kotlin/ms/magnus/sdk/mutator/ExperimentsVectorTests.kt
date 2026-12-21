package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.Js
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.JsonValue.Null
import ms.magnus.sdk.core.JsonValue.Number
import ms.magnus.sdk.core.JsonValue.Str
import ms.magnus.sdk.support.SequenceRandom
import ms.magnus.sdk.support.Vectors
import ms.magnus.sdk.support.arrayValue
import ms.magnus.sdk.support.configValues
import ms.magnus.sdk.support.configValuesDiff
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.sameConfigValue
import ms.magnus.sdk.support.stringValue
import ms.magnus.sdk.support.vectorCounters
import ms.magnus.sdk.support.vectorObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExperimentsVectorTests {
    private fun <T> list(v: JsonValue?, parse: (JsonValue?) -> T?): List<T> {
        val arr = (v as? JsonValue.Arr)?.value ?: return emptyList()
        return arr.map { parse(it) ?: throw IllegalStateException("undecodable vector element") }
    }

    /** `[T]?`: null for a missing or null value. */
    private fun <T> optionalList(v: JsonValue?, parse: (JsonValue?) -> T?): List<T>? =
        if (v == null || v == Null) null else list(v, parse)

    /** `strat` mirrors the generator: `setStats`, `setSuggestion`, then `setParams(params ?? {})` over all-null params. */
    private fun stratification(v: JsonValue?): Stratification {
        if (v == null) return Stratification()
        val params = vectorObject(v["params"])
        return Stratification(
            params = StratParams.of(
                country = params["country"].stringValue,
                source = params["source"].stringValue,
                campaignId = params["campaign_id"].stringValue,
            ),
            stats = optionalList(v["stats"], StratificationItem::fromJson),
            suggestion = optionalList(v["suggestion"], SelectedVariant::fromJson),
        )
    }

    private fun savedVariants(v: JsonValue?): Map<Long, SavedVariant>? {
        val obj = (v as? JsonValue.Obj)?.value ?: return null
        val out = LinkedHashMap<Long, SavedVariant>()
        for ((k, x) in obj) {
            out[k.toLong()] = SavedVariant.fromJson(x) ?: throw IllegalStateException("undecodable saved variant")
        }
        return out
    }

    private fun selectedJson(selected: Map<Long, SavedVariant>): JsonValue {
        val out = LinkedHashMap<String, JsonValue>()
        for ((id, s) in selected) out[id.toString()] = s.toJson()
        return JsonValue.Obj(out)
    }

    @Test
    fun experiments() {
        val cases = Vectors.cases("experiments")
        assertEquals(96, cases.size)
        val failures = ArrayList<String>()
        for (c in cases) {
            val i = c.input
            val random = SequenceRandom((i["random"].arrayValue ?: emptyList()).map { Js.number(it) }, c.name)
            val wantsError = c.output["error"] == JsonValue.Bool(true)
            // Decode before the try: an undecodable vector must fail the test, not pass as the expected throw.
            val experiments = list(i["experiments"], Experiment::fromJson)
            val parameters = list(i["parameters"], Parameter::fromJson)
            val saved = savedVariants(i["savedVariants"])
            val strat = stratification(i["strat"])
            try {
                val r = Experiments.activate(
                    experiments, parameters, vectorObject(i["props"]), vectorCounters(i["counters"]),
                    saved, strat, random,
                )
                if (wantsError) {
                    failures.add("${c.name}: expected a throw")
                    continue
                }
                val diff = configValuesDiff(configValues(r.parameters), c.output["values"])
                if (diff != null) failures.add("${c.name}: values $diff")
                val selected = selectedJson(r.selected)
                if (selected != c.output["selectedVariants"]) {
                    failures.add(
                        "${c.name}: selectedVariants got ${Js.stringify(selected)}, " +
                            "want ${c.output["selectedVariants"]?.let { Js.stringify(it) } ?: "missing"}",
                    )
                }
                if (Number(random.consumed.toDouble()) != c.output["randomConsumed"]) {
                    failures.add(
                        "${c.name}: randomConsumed got ${random.consumed}, " +
                            "want ${c.output["randomConsumed"]?.let { Js.stringify(it) } ?: "missing"}",
                    )
                }
            } catch (e: InvalidJsonError) {
                if (!wantsError) failures.add("${c.name}: threw $e")
            }
        }
        assertEquals("${failures.size} of ${cases.size} failed", emptyList<String>(), failures)
    }

    @Test
    fun savedVariantCoding() {
        val saved = listOf("11", "\"skipped\"").map { SavedVariant.fromJson(JsonValue.parse(it)) }
        assertEquals(listOf<SavedVariant?>(SavedVariant.Variant(11), SavedVariant.Skipped), saved)
        assertEquals(
            """[11,"skipped"]""",
            JsonValue.Arr(listOf(SavedVariant.Variant(11).toJson(), SavedVariant.Skipped.toJson())).toJson(),
        )
        assertNull(SavedVariant.fromJson(JsonValue.parse("\"other\"")))
        assertNull(SavedVariant.fromJson(JsonValue.parse("1.5")))
        assertNull(SavedVariant.fromJson(JsonValue.parse("true")))
        assertEquals(SavedVariant.Variant(2147483648L), SavedVariant.fromJson(JsonValue.parse("2147483648")))
        assertTrue(SavedVariant.Skipped.isTruthy)
        assertFalse(SavedVariant.Variant(0).isTruthy)
    }

    /**
     * lodash `_merge(true, x)` boxes `true` and assigns onto the box, so after a plain value and a merge on the same
     * key, the merged keys still take part in later conflict checks (checked against lodash 4.18.1 in node).
     */
    @Test
    fun mergeAfterPlainValueKeepsMergedKeysForConflicts() {
        fun experiment(id: Long, value: String, merge: Boolean) = Experiment(
            id = id, status = "running", percentage = 100.0,
            variants = listOf(
                Variant(
                    id = id * 10 + 1, percentage = 100.0,
                    parameters = listOf(VariantParameter(key = "cfg", value = Str(value), mergeValue = merge)),
                ),
            ),
        )
        val random = SequenceRandom(listOf(0.3, 0.5, 0.3, 0.5, 0.3), "merge")
        val r = Experiments.activate(
            listOf(experiment(1, """{"a":5}""", false), experiment(2, """{"b":1}""", true), experiment(3, """{"b":2}""", true)),
            listOf(Parameter(key = "cfg", value = Str("""{"a":1}"""))),
            emptyMap(), emptyMap(), null, Stratification(), random,
        )
        assertEquals(mapOf<Long, SavedVariant>(1L to SavedVariant.Variant(11), 2L to SavedVariant.Variant(21)), r.selected)
        assertEquals(5, random.consumed)
        assertTrue(sameConfigValue(r.parameters[0].value, Str("""{"a":5,"b":1}""")))
    }

    @Test
    fun sampleOutOfRangeRandomPicksNothing() {
        // `_sample` reads `list[floor(random * n)]`; a random of 1 (outside [0, 1)) reads past the end: undefined.
        val a = Variant(id = 1, percentage = 50.0)
        val b = Variant(id = 2, percentage = 50.0)
        fun row(id: Double) = mapOf<String, JsonValue>(
            "variant_id" to Number(id), "count" to Number(1.0), "country" to Null, "source" to Null, "campaign_id" to Null,
        )
        val strat = Stratification(
            params = StratParams(),
            stats = listOf(StratificationItem(experimentId = 7, stratification = listOf(row(1.0), row(2.0)))),
        )
        val random = SequenceRandom(listOf(1.0), "sample")
        val variants = listOf(WeightedVariant(a, 50.0), WeightedVariant(b, 50.0))
        assertNull(strat.chooseVariant(7, variants, random))
        assertEquals(1, random.consumed)
    }

    @Test
    fun largeIdsDoNotCollideWithZero() {
        // Experiment 2^31 and 0 are different experiments; the saved variant of one must not apply to the other.
        val e = Experiment(
            id = 2147483648L, status = "running", percentage = 100.0,
            variants = listOf(
                Variant(
                    id = 4294967297L, percentage = 100.0,
                    parameters = listOf(VariantParameter(key = "k", value = Str("v"))),
                ),
            ),
        )
        val r = Experiments.activate(
            listOf(e), listOf(Parameter(key = "k", value = Str("d"))), emptyMap(), emptyMap(),
            mapOf(0L to SavedVariant.Variant(4294967297L)), Stratification(), SequenceRandom(listOf(0.1, 0.1), "big"),
        )
        assertEquals(mapOf<Long, SavedVariant>(2147483648L to SavedVariant.Variant(4294967297L)), r.selected)
        assertEquals(Str("v"), r.parameters[0].value)
        assertNotNull(r)
    }
}
