package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.Js
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.JsonValue.Number
import ms.magnus.sdk.support.SequenceRandom
import ms.magnus.sdk.support.Vectors
import ms.magnus.sdk.support.arrayValue
import ms.magnus.sdk.support.configValuesDiff
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.stringValue
import ms.magnus.sdk.support.vectorCounters
import ms.magnus.sdk.support.vectorObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivationVectorTests {
    private fun savedVariants(v: JsonValue?): Map<Long, SavedVariant>? {
        val obj = (v as? JsonValue.Obj)?.value ?: return null
        val out = LinkedHashMap<Long, SavedVariant>()
        for ((k, x) in obj) {
            out[k.toLong()] = SavedVariant.fromJson(x) ?: throw IllegalStateException("undecodable saved variant")
        }
        return out
    }

    private fun idsString(v: JsonValue?): String = v.stringValue ?: ""

    /** `attribution` absent = `setAttribution` never called = both params stay null = JS `null`, never `undefined`. */
    private fun attribution(v: JsonValue?): Attribution? {
        if (v !is JsonValue.Obj) return null
        return Attribution(v["source"].stringValue, v["campaign_id"].stringValue)
    }

    private fun input(i: JsonValue): ActivationInput {
        val ids = i["ids"]
        val deviceProps = LinkedHashMap<String, String>()
        for ((k, x) in vectorObject(i["deviceProps"])) x.stringValue?.let { deviceProps[k] = it }
        return ActivationInput(
            cache = FetchConfigResponse.fromJson(i["cache"]) ?: throw IllegalStateException("undecodable cache"),
            deviceProps = deviceProps,
            userProps = vectorObject(i["userProps"]),
            idfa = idsString(ids["idfa"]), idfv = idsString(ids["idfv"]), idfm = idsString(ids["idfm"]),
            counters = vectorCounters(i["counters"]),
            saved = savedVariants(i["savedVariants"]),
            attribution = attribution(i["attribution"]),
        )
    }

    private fun savedJson(all: Map<Long, SavedVariant>): JsonValue {
        val out = LinkedHashMap<String, JsonValue>()
        for ((id, s) in all) out[id.toString()] = s.toJson()
        return JsonValue.Obj(out)
    }

    @Test
    fun activation() {
        val cases = Vectors.cases("activation")
        assertTrue(cases.size >= 26)
        val failures = ArrayList<String>()
        for (c in cases) {
            val random = SequenceRandom((c.input["random"].arrayValue ?: emptyList()).map { Js.number(it) }, c.name)
            val wantsError = c.output["error"] == JsonValue.Bool(true)
            // Decode before the try: an undecodable vector must fail the test, not pass as the expected throw.
            val inp = input(c.input)
            try {
                val r = Activation.run(inp, random)
                if (wantsError) {
                    failures.add("${c.name}: expected a throw")
                    continue
                }
                configValuesDiff(r.values, c.output["values"])?.let { failures.add("${c.name}: values $it") }
                val newVariants = JsonValue.Arr(r.newVariants.map { it.toJson() })
                if (newVariants != c.output["newVariants"]) {
                    failures.add("${c.name}: newVariants got ${Js.stringify(newVariants)}")
                }
                val all = savedJson(r.allVariants)
                if (all != c.output["allVariants"]) failures.add("${c.name}: allVariants got ${Js.stringify(all)}")
                if (Number(random.consumed.toDouble()) != c.output["randomConsumed"]) {
                    failures.add("${c.name}: randomConsumed got ${random.consumed}")
                }
            } catch (e: InvalidJsonError) {
                if (!wantsError) failures.add("${c.name}: threw $e")
            }
        }
        assertEquals("${failures.size} of ${cases.size} failed", emptyList<String>(), failures)
    }
}

class NormalizeVectorTests {
    @Test
    fun normalize() {
        val cases = Vectors.cases("normalize")
        assertTrue(cases.size >= 56)
        val failures = ArrayList<String>()
        for (c in cases) {
            val got = Normalize.run(vectorObject(c.input["values"]), vectorObject(c.input["defaults"]))
            if (got != vectorObject(c.output)) {
                failures.add("${c.name}: got ${Js.stringify(JsonValue.Obj(got))}")
            }
        }
        assertEquals("${failures.size} of ${cases.size} failed", emptyList<String>(), failures)
    }
}
