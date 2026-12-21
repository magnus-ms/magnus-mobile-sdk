package ms.magnus.sdk

import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.JsonValue.Arr
import ms.magnus.sdk.core.JsonValue.Bool
import ms.magnus.sdk.core.JsonValue.Null
import ms.magnus.sdk.core.JsonValue.Number
import ms.magnus.sdk.core.JsonValue.Obj
import ms.magnus.sdk.core.JsonValue.Str
import ms.magnus.sdk.mutator.FetchConfigResponse
import ms.magnus.sdk.mutator.Normalize
import ms.magnus.sdk.mutator.SavedVariant
import ms.magnus.sdk.mutator.appliedExperiments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MagnusConfigTests {
    @Test
    fun gettersFollowDefaults() {
        val c = MagnusConfig(
            Normalize.run(
                mapOf("n" to Str("5"), "b" to Str("false"), "s" to Number(3.0)),
                mapOf("n" to Number(1.0), "b" to Bool(true), "s" to Str("x"), "o" to Obj(emptyMap())),
            ),
        )
        assertEquals(5, c.getInt("n"))
        assertEquals(5.0, c.getDouble("n"), 0.0)
        assertTrue(c.getBoolean("b"))
        assertEquals("3", c.getString("s"))
        assertTrue(c.getValue("o") is Map<*, *>)
        assertEquals("", c.getString("missing"))
        assertEquals(0, c.getInt("missing"))
        assertEquals(0.0, c.getDouble("missing"), 0.0)
        assertFalse(c.getBoolean("missing"))
        assertNull(c.getValue("missing"))
    }

    @Test
    fun gettersOnOtherTypes() {
        val c = MagnusConfig(
            mapOf(
                "t" to Bool(true), "f" to Number(2.5), "x" to Str("abc"), "z" to Number(0.0),
                "n" to Null, "arr" to Arr(listOf(Number(1.0))),
            ),
        )
        assertEquals("true", c.getString("t"))
        assertEquals("2.5", c.getString("f"))
        assertEquals(2, c.getInt("f"))
        assertEquals(2.5, c.getDouble("f"), 0.0)
        assertEquals(0, c.getInt("x"))
        assertEquals("", c.getString("n"))
        assertFalse(c.getBoolean("z"))
        assertTrue(c.getBoolean("x"))
        assertTrue(c.getBoolean("arr"))
        assertEquals(0, c.getInt(" 7 ")) // missing key
        assertEquals("", c.getString("arr"))
        assertNull(c.getValue("n"))
        assertFalse(c.getBoolean("n"))
    }

    @Test
    fun getIntBoundaries() {
        fun int(v: JsonValue) = MagnusConfig(mapOf("k" to v)).getInt("k")
        assertEquals(-2, int(Number(-2.9)))
        assertEquals(2, int(Number(2.9)))
        assertEquals(0, int(Number(-0.5)))
        assertEquals(Int.MAX_VALUE, int(Number(2147483647.0)))
        assertEquals(Int.MAX_VALUE, int(Number(2147483648.0)))
        assertEquals(Int.MAX_VALUE, int(Number(1e300)))
        assertEquals(Int.MIN_VALUE, int(Number(-2147483648.0)))
        assertEquals(Int.MIN_VALUE, int(Number(-1e300)))
        assertEquals(2147483646, int(Number(2147483646.5)))
        assertEquals(0, int(Number(Double.NaN)))
        assertEquals(0, int(Number(Double.POSITIVE_INFINITY)))
        assertEquals(0, int(Str("Infinity")))
        assertEquals(0, int(Str("nan")))
        assertEquals(12, int(Str(" 12.7\n")))
        assertEquals(1000, int(Str("1e3")))
        assertEquals(Int.MAX_VALUE, int(Str("99999999999")))
        assertEquals(0, int(Str("")))
        assertEquals(0, int(Str("1d")))
        assertEquals(0, int(Str("1f")))
        assertEquals(0, int(Str("1,5")))
        assertEquals(16, int(Str("0x10")))
        assertEquals(0, int(Bool(true)))
        assertEquals(0.0, MagnusConfig(mapOf("k" to Number(Double.NaN))).getDouble("k"), 0.0)
        assertEquals(0.0, MagnusConfig(mapOf("k" to Str("-Infinity"))).getDouble("k"), 0.0)
        assertEquals(-0.5, MagnusConfig(mapOf("k" to Str("-.5"))).getDouble("k"), 0.0)
        assertEquals(5.0, MagnusConfig(mapOf("k" to Str("5."))).getDouble("k"), 0.0)
    }

    @Test
    fun getValueIsPlainKotlin() {
        val c = MagnusConfig(
            mapOf(
                "o" to Obj(linkedMapOf("a" to Number(1.0), "n" to Null, "l" to Arr(listOf(Str("x"), Bool(true))))),
                "s" to Str("v"), "d" to Number(2.0), "b" to Bool(false),
            ),
        )
        assertEquals(mapOf("a" to 1.0, "n" to null, "l" to listOf("x", true)), c.getValue("o"))
        assertEquals("v", c.getValue("s"))
        assertEquals(2.0, c.getValue("d"))
        assertEquals(false, c.getValue("b"))
    }

    @Test
    fun getJsonRoundTrips() {
        val obj = Obj(linkedMapOf("a" to Number(1.0), "b" to Arr(listOf(Str("é\"x"), Null, Bool(true))), "c" to Obj(emptyMap())))
        val c = MagnusConfig(mapOf("o" to obj, "s" to Str("hi"), "n" to Null, "d" to Number(2.5)))
        assertEquals(obj, JsonValue.parse(c.getJson("o") ?: ""))
        assertEquals("\"hi\"", c.getJson("s"))
        assertEquals("null", c.getJson("n"))
        assertEquals("2.5", c.getJson("d"))
        assertNull(c.getJson("missing"))
    }

    @Test
    fun appliedExperimentsSkipsStoppedAndUnknown() {
        fun exp(id: Int, status: String, variants: List<Int>): String =
            """{"id":$id,"status":"$status","variants":[${variants.joinToString(",") { """{"id":$it}""" }}]}"""
        val json = """{"country":"US","experiments":[${exp(1, "running", listOf(11, 12))},${exp(2, "collecting", listOf(21))},""" +
            """${exp(3, "skipped", listOf(31))},${exp(4, "completed", listOf(41))},${exp(5, "running", listOf(51))}],""" +
            """"remote_config":{"conditions":[],"parameters":[]}}"""
        val cache = FetchConfigResponse.fromJson(JsonValue.parse(json))
        assertNotNull(cache)
        val all = mapOf<Long, SavedVariant>(
            5L to SavedVariant.Variant(99), 3L to SavedVariant.Variant(31), 2L to SavedVariant.Variant(21),
            1L to SavedVariant.Variant(12), 4L to SavedVariant.Variant(41), 6L to SavedVariant.Variant(61),
            7L to SavedVariant.Skipped,
        )
        assertEquals(
            listOf(AppliedExperiment(1, 12), AppliedExperiment(2, 21)),
            appliedExperiments(cache!!, all),
        )
    }

    @Test
    fun configMetaIsPublicShape() {
        val m = ConfigMeta(ConfigMeta.Source.NETWORK, listOf(AppliedExperiment(1, 2)))
        assertEquals(ConfigMeta.Source.NETWORK, m.source)
        assertEquals(1, m.experiments.size)
        assertEquals(listOf("NETWORK", "CACHE", "DEFAULTS"), ConfigMeta.Source.values().map { it.name })
    }

    /** A list the caller changes later (or casts to a mutable one) does not change the meta. */
    @Test
    fun configMetaKeepsItsOwnCopy() {
        val list = arrayListOf(AppliedExperiment(1, 2))
        val m = ConfigMeta(ConfigMeta.Source.NETWORK, list)
        list.add(AppliedExperiment(3, 4))
        list[0] = AppliedExperiment(9, 9)
        assertEquals(listOf(AppliedExperiment(1, 2)), m.experiments)
        @Suppress("UNCHECKED_CAST")
        val asMutable = m.experiments as? MutableList<AppliedExperiment>
        val changed = try {
            asMutable?.add(AppliedExperiment(5, 6))
            true
        } catch (e: UnsupportedOperationException) {
            false
        }
        assertFalse("the experiments cannot be changed through the meta", changed)
        assertEquals(1, m.experiments.size)
    }

    @Test
    fun configMetaEquality() {
        val a = ConfigMeta(ConfigMeta.Source.CACHE, listOf(AppliedExperiment(1, 2)))
        assertEquals(a, ConfigMeta(ConfigMeta.Source.CACHE, arrayListOf(AppliedExperiment(1, 2))))
        assertEquals(a.hashCode(), ConfigMeta(ConfigMeta.Source.CACHE, listOf(AppliedExperiment(1, 2))).hashCode())
        assertNotEquals(a, ConfigMeta(ConfigMeta.Source.NETWORK, listOf(AppliedExperiment(1, 2))))
        assertNotEquals(a, ConfigMeta(ConfigMeta.Source.CACHE, emptyList()))
    }

    @Test
    fun appliedExperimentEqualityAndToString() {
        assertEquals(AppliedExperiment(1, 2), AppliedExperiment(1, 2))
        assertEquals(AppliedExperiment(1, 2).hashCode(), AppliedExperiment(1, 2).hashCode())
        assertNotEquals(AppliedExperiment(1, 2), AppliedExperiment(1, 3))
        assertNotEquals(AppliedExperiment(1, 2), AppliedExperiment(2, 2))
        assertEquals("AppliedExperiment(experimentId=1, variantId=2)", AppliedExperiment(1, 2).toString())
        val m = ConfigMeta(ConfigMeta.Source.CACHE, listOf(AppliedExperiment(1, 2)))
        assertEquals("ConfigMeta(source=CACHE, experiments=[AppliedExperiment(experimentId=1, variantId=2)])", m.toString())
    }

    @Test
    fun getDoubleUsesJsWhitespaceOnly() {
        for (c in listOf('\u001C', '\u001D', '\u001E', '\u001F')) {
            assertEquals(0.0, MagnusConfig(mapOf("k" to JsonValue.Str("${c}7"))).getDouble("k"), 0.0)
        }
        assertEquals(7.0, MagnusConfig(mapOf("k" to JsonValue.Str("\u00A0\uFEFF7\u2028"))).getDouble("k"), 0.0)
    }
}
