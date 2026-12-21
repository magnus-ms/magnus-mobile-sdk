package ms.magnus.sdk.core

import ms.magnus.sdk.core.JsonValue.Arr
import ms.magnus.sdk.core.JsonValue.Bool
import ms.magnus.sdk.core.JsonValue.Null
import ms.magnus.sdk.core.JsonValue.Number
import ms.magnus.sdk.core.JsonValue.Obj
import ms.magnus.sdk.core.JsonValue.Str
import ms.magnus.sdk.mutator.Segment
import ms.magnus.sdk.mutator.SegmentUtils
import ms.magnus.sdk.mutator.StratParams
import ms.magnus.sdk.mutator.Stratification
import ms.magnus.sdk.mutator.StratificationItem
import ms.magnus.sdk.mutator.Variant
import ms.magnus.sdk.mutator.WeightedVariant
import ms.magnus.sdk.support.SequenceRandom
import ms.magnus.sdk.support.Vectors
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.stringValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsTests {
    private fun obj(vararg p: Pair<String, JsonValue>) = Obj(linkedMapOf(*p))

    @Test
    fun values() {
        var count = 0
        for (c in Vectors.cases("js").filter { it.input["kind"] == Str("value") }) {
            count++
            val v = c.input["v"] ?: Null
            assertEquals(c.name, c.output["string"].stringValue, Js.string(v))
            val n = Js.number(v)
            val e = c.output["number"]
            if (e == Null) assertTrue(c.name, n.isNaN()) else assertEquals(c.name, e, Number(n))
            assertEquals(c.name, c.output["truthy"], Bool(Js.truthy(v)))
        }
        assertTrue(count > 40)
    }

    @Test
    fun compare() {
        var count = 0
        for (c in Vectors.cases("js").filter { it.input["kind"] == Str("compare") }) {
            count++
            val a = c.input["a"] ?: Null
            val b = c.input["b"] ?: Null
            assertEquals(c.name, c.output["lt"], Bool(Js.compare(a, "<", b)))
            assertEquals(c.name, c.output["le"], Bool(Js.compare(a, "<=", b)))
            assertEquals(c.name, c.output["gt"], Bool(Js.compare(a, ">", b)))
            assertEquals(c.name, c.output["ge"], Bool(Js.compare(a, ">=", b)))
            assertEquals(c.name, c.output["strictEq"], Bool(Js.strictEquals(a, b)))
            assertEquals(c.name, c.output["sameValueZero"], Bool(Js.sameValueZero(a, b)))
        }
        assertEquals(36, count)
    }

    @Test
    fun merge() {
        val cases = Vectors.cases("merge")
        assertEquals(41, cases.size)
        for (c in cases) {
            assertEquals(c.name, c.output, Js.merge(c.input["target"], c.input["source"] ?: Null))
        }
    }

    @Test
    fun nanAndStringify() {
        assertEquals("NaN", Js.string(Number(Double.NaN)))
        assertTrue(Js.sameValueZero(Number(Double.NaN), Number(Double.NaN)))
        assertFalse(Js.strictEquals(Number(Double.NaN), Number(Double.NaN)))
        assertEquals(
            "{\"a\":\"x\\\"\\n\",\"b\":[1.5,null]}",
            Js.stringify(obj("b" to Arr(listOf(Number(1.5), Null)), "a" to Str("x\"\n"))),
        )
        assertEquals(
            "{\"2\":3,\"10\":2,\"b\":1}",
            Js.stringify(obj("b" to Number(1.0), "10" to Number(2.0), "2" to Number(3.0))),
        )
        assertEquals(
            obj("a" to Arr(listOf(Number(1.0), Number(2.0), obj("b" to Null)))),
            Js.parse("{\"a\":[1,2,{\"b\":null}]}"),
        )
        assertEquals(Number(5.0), Js.parse("5"))
        assertNull(Js.parse("{bad"))
    }

    // JS compares strings by UTF-16 code units; a Unicode-normalising comparison would treat NFC and NFD as equal.
    private val nfc = "\u00E9"
    private val nfd = "e\u0301"

    @Test
    fun nfcAndNfdAreDifferentStrings() {
        assertFalse(Js.stringEquals(nfc, nfd))
        assertFalse(Js.strictEquals(Str(nfc), Str(nfd)))
        assertFalse(Js.sameValueZero(Str(nfc), Str(nfd)))
        assertTrue(Js.strictEquals(Str(nfc), Str(nfc)))
    }

    @Test
    fun segmentStringEquals() {
        fun fit(condition: String, prop: String): Boolean =
            SegmentUtils.isFitUserProps(
                listOf(Segment(type = "string", option = "k", condition = condition, value = listOf(Str(nfc)))),
                mapOf("k" to Str(prop)),
            )
        assertTrue(fit("=", nfc))
        assertFalse(fit("=", nfd))
        assertTrue(fit("!=", nfd))
        assertFalse(fit("!=", nfc))
    }

    @Test
    fun stratificationRowFilter() {
        val row = mapOf<String, JsonValue>(
            "variant_id" to Number(1.0), "count" to Number(1.0), "country" to Str(nfd), "source" to Null, "campaign_id" to Null,
        )
        val variants = listOf(WeightedVariant(Variant(id = 1, percentage = 100.0), 100.0))
        fun pick(country: String): Variant? =
            Stratification(
                params = StratParams.of(country = country),
                stats = listOf(StratificationItem(experimentId = 7, stratification = listOf(row))),
            ).chooseVariant(7, variants, SequenceRandom(listOf(0.0), "stratificationRowFilter"))
        assertNotNull(pick(nfd))
        assertNull(pick(nfc))
    }

    @Test
    fun undefinedStratCountryMatchesNoRow() {
        val variants = listOf(WeightedVariant(Variant(id = 1, percentage = 100.0), 100.0))
        val withKey = mapOf<String, JsonValue>(
            "variant_id" to Number(1.0), "count" to Number(1.0), "country" to Null, "source" to Null, "campaign_id" to Null,
        )
        val noKey = withKey - "country"
        fun pick(row: Map<String, JsonValue>, country: JsonValue?): Variant? =
            Stratification(
                params = StratParams(country = country),
                stats = listOf(StratificationItem(experimentId = 7, stratification = listOf(row))),
            ).chooseVariant(7, variants, SequenceRandom(listOf(0.0), "undefinedStratCountryMatchesNoRow"))
        assertNull(pick(withKey, null))
        assertNull(pick(noKey, null)) // lodash: `undefined` param vs a row without the key does not match either
        assertNotNull(pick(withKey, Null))
        assertNull(pick(noKey, Null))
    }

    @Test
    fun relationalStringsCompareByUtf16Units() {
        // U+1F600 (surrogates D83D DE00) sorts before U+FF5E by code units, after it by code points
        assertTrue(Js.compare(Str("\uD83D\uDE00"), "<", Str("\uFF5E")))
        assertTrue(Js.compare(Str("a"), "<=", Str("a")))
        assertFalse(Js.compare(Str("b"), "<", Str("a")))
    }

    @Test
    fun trimUsesJsWhitespace() {
        assertEquals("a", Js.trim("\u00A0\uFEFF a \u2028\u3000"))
        assertEquals("\u180Ea", Js.trim("\u180Ea")) // U+180E is not whitespace in current JS
    }

    @Test
    fun controlCodes1CTo1FAreNotWhitespace() {
        for (c in listOf('\u001C', '\u001D', '\u001E', '\u001F', '\u0085')) {
            assertTrue(Js.number(Str("${c}7")).isNaN())
            assertTrue(Js.number(Str("7$c")).isNaN())
            assertEquals("${c}a", Js.trim("${c}a"))
        }
        assertEquals(7.0, Js.number(Str("\t\u000B\u000C \u00A0\uFEFF\u2028\u2029\u2003 7")), 0.0)
    }

    @Test
    fun mergeEdgeCases() {
        assertEquals(Number(1.0), Js.merge(Number(1.0), obj("a" to Null)))
        assertEquals(obj("a" to Null), Js.merge(null, obj("a" to Null)))
        assertEquals(obj("0" to Str("x")), Js.merge(Null, Str("x")))
    }
}
