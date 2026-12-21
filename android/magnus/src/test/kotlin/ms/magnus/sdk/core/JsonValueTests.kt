package ms.magnus.sdk.core

import ms.magnus.sdk.core.JsonValue.Arr
import ms.magnus.sdk.core.JsonValue.Bool
import ms.magnus.sdk.core.JsonValue.Null
import ms.magnus.sdk.core.JsonValue.Number
import ms.magnus.sdk.core.JsonValue.Obj
import ms.magnus.sdk.core.JsonValue.Str
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class JsonValueTests {
    private fun obj(vararg p: Pair<String, JsonValue>) = Obj(linkedMapOf(*p))

    @Test
    fun anyBridging() {
        assertEquals(Bool(true), JsonValue.fromAny(true))
        assertEquals(Number(1.0), JsonValue.fromAny(1))
        assertEquals(Number(3.0), JsonValue.fromAny(3))
        assertEquals(
            obj("a" to Arr(listOf(Number(1.0), Str("x"), Null))),
            JsonValue.fromAny(mapOf("a" to listOf(1, "x", null))),
        )
        assertNull(JsonValue.fromAny(Date()))
        assertNull(JsonValue.fromAny(Double.NaN))
        assertNull(JsonValue.fromAny(mapOf("a" to Date())))
    }

    @Test
    fun nullAndNonFinite() {
        assertEquals(Null, JsonValue.fromAny(null))
        assertNull(JsonValue.fromAny(Double.POSITIVE_INFINITY))
        assertNull(JsonValue.fromAny(Double.NEGATIVE_INFINITY))
        assertNull(JsonValue.fromAny(listOf(Double.NaN)))
    }

    @Test
    fun fromAnyRejectsNaNAndForeignTypes() {
        assertNull(JsonValue.fromAny(Float.NaN))
        assertNull(JsonValue.fromAny(Float.POSITIVE_INFINITY))
        assertNull(JsonValue.fromAny(Object()))
        assertNull(JsonValue.fromAny(StringBuilder("x")))
        assertNull(JsonValue.fromAny('c'))
        assertNull(JsonValue.fromAny(mapOf(1 to "x")))
        assertNull(JsonValue.fromAny(listOf("ok", Date())))
        assertNull(JsonValue.fromAny(arrayOf<Any?>(1, Double.NaN)))
        assertNull(JsonValue.fromAny(mapOf("a" to mapOf("b" to Double.NaN))))
    }

    @Test
    fun numericTypes() {
        assertEquals(Number(1.0), JsonValue.fromAny(1.toByte()))
        assertEquals(Number(2.0), JsonValue.fromAny(2.toShort()))
        assertEquals(Number(3.0), JsonValue.fromAny(3L))
        assertEquals(Number(1.5), JsonValue.fromAny(1.5f))
        assertEquals(Number(2.5), JsonValue.fromAny(2.5))
        assertEquals(
            Arr(listOf(Number(1.0), Str("a"))),
            JsonValue.fromAny(arrayOf<Any?>(1, "a")),
        )
        assertEquals(Str("é"), JsonValue.fromAny("é"))
    }

    @Test
    fun booleanStaysBoolean() {
        assertEquals(Bool(true), JsonValue.fromAny(true))
        assertEquals(Bool(false), JsonValue.fromAny(false))
        assertEquals(Bool(true), JsonValue.fromAny(java.lang.Boolean.TRUE))
        assertEquals(Number(1.0), JsonValue.fromAny(1))
        assertEquals(Number(0.0), JsonValue.fromAny(0))
        assertEquals("[true,1,false,0]", JsonValue.fromAny(listOf(true, 1, false, 0))?.toJson())
    }

    @Test
    fun boolNumberDistinctionAfterParsing() {
        assertEquals(
            obj("t" to Bool(true), "f" to Bool(false), "one" to Number(1.0), "zero" to Number(0.0)),
            JsonValue.parse("{\"t\":true,\"f\":false,\"one\":1,\"zero\":0}"),
        )
    }

    @Test
    fun roundTrip() {
        val v = obj("k" to Arr(listOf(Number(1.5), Bool(false), Null, Str("é"))))
        assertEquals(v, JsonValue.parse(v.toJson()))
    }

    @Test
    fun parseTypesInOrder() {
        assertEquals(
            Arr(listOf(Bool(true), Number(1.0), Str("s"), Null, obj("a" to Bool(false)))),
            JsonValue.parse("[true,1,\"s\",null,{\"a\":false}]"),
        )
    }

    @Test
    fun parseInvalid() {
        assertNull(JsonValue.parse("{"))
        assertNull(JsonValue.parse(""))
        assertNull(JsonValue.parse("[1,]"))
        assertNull(JsonValue.parse("{\"a\":1,}"))
        assertNull(JsonValue.parse("{a:1}"))
        assertNull(JsonValue.parse("'x'"))
        assertNull(JsonValue.parse("[1] x"))
        assertNull(JsonValue.parse("01"))
        assertNull(JsonValue.parse("+1"))
        assertNull(JsonValue.parse("1."))
        assertNull(JsonValue.parse(".5"))
        assertNull(JsonValue.parse("NaN"))
        assertNull(JsonValue.parse("\"a\nb\""))
        assertNull(JsonValue.parse("\"\\x\""))
        assertNull(JsonValue.parse("\"\\u12\""))
        assertNull(JsonValue.parse("\"abc"))
        assertNull(JsonValue.parse("tru"))
        assertNull(JsonValue.parse("1e999"))
    }

    @Test
    fun parseFragmentsAndWhitespace() {
        assertEquals(Number(5.0), JsonValue.parse(" 5 "))
        assertEquals(Null, JsonValue.parse("null"))
        assertEquals(Str("x"), JsonValue.parse("\n\t\"x\"\r"))
        assertEquals(Arr(emptyList()), JsonValue.parse("[ ]"))
        assertEquals(Obj(LinkedHashMap()), JsonValue.parse("{ }"))
    }

    @Test
    fun parseNumbers() {
        assertEquals(Number(-0.0), JsonValue.parse("-0"))
        assertEquals(Number(1500.0), JsonValue.parse("1.5E3"))
        assertEquals(Number(0.001), JsonValue.parse("1e-3"))
        assertEquals(Number(12345678901234567890.0), JsonValue.parse("12345678901234567890"))
    }

    @Test
    fun parseDeepNestingFailsInsteadOfOverflowing() {
        assertNull(JsonValue.parse("[".repeat(100_000)))
        assertNotNull(JsonValue.parse("[".repeat(100) + "]".repeat(100)))
    }

    @Test
    fun unicodeEscapesAndSurrogatePairs() {
        assertEquals(Str("A"), JsonValue.parse("\"\\u0041\""))
        assertEquals(Str("\uD83D\uDE00"), JsonValue.parse("\"\\ud83d\\ude00\""))
        assertEquals(Str("\uD83D\uDE00"), JsonValue.parse("\"\uD83D\uDE00\""))
        assertEquals(Str("\"\\/\b\u000C\n\r\t"), JsonValue.parse("\"\\\"\\\\\\/\\b\\f\\n\\r\\t\""))
        // A lone surrogate escape parses (as JS does) and is written back as an escape.
        val lone = JsonValue.parse("\"\\ud800\"")
        assertEquals(Str("\uD800"), lone)
        assertEquals("\"\\ud800\"", lone?.toJson())
        // Characters outside the BMP are written as they are.
        assertEquals("\"\uD83D\uDE00\"", Str("\uD83D\uDE00").toJson())
    }

    @Test
    fun stringEscaping() {
        assertEquals("\"a\\\"b\\\\c\\nd\\re\\tf\\bg\\fh\"", Str("a\"b\\c\nd\re\tf\bg\u000Ch").toJson())
        assertEquals("\"\\u0001\\u001f\"", Str("\u0001\u001F").toJson())
        assertEquals("\"/ \u007f \u2028\"", Str("/ \u007F \u2028").toJson())
    }

    @Test
    fun numberFormattingMatchesJs() {
        fun s(d: Double) = Number(d).toJson()
        assertEquals("1", s(1.0))
        assertEquals("0", s(-0.0))
        assertEquals("0", s(0.0))
        assertEquals("0.1", s(0.1))
        assertEquals("1e+21", s(1e21))
        assertEquals("1.5e-7", s(1.5e-7))
        assertEquals("123456789012345680000", s(123456789012345680000.0))
        assertEquals("-1.5", s(-1.5))
        assertEquals("100", s(100.0))
        assertEquals("1e-7", s(1e-7))
        assertEquals("0.000001", s(1e-6))
        assertEquals("1e+23", s(1e23))
        assertEquals("5e-324", s(Double.MIN_VALUE))
        assertEquals("1.7976931348623157e+308", s(Double.MAX_VALUE))
        assertEquals("1000000000000000", s(1e15))
        assertEquals("999999999999999900000", s(999999999999999900000.0))
        assertEquals("0.30000000000000004", s(0.1 + 0.2))
        assertEquals("123456.789", s(123456.789))
        assertEquals("-1e-7", s(-1e-7))
    }

    @Test
    fun nonFiniteNumbersWriteNull() {
        assertEquals("null", Number(Double.NaN).toJson())
        assertEquals("[null]", Arr(listOf(Number(Double.POSITIVE_INFINITY))).toJson())
    }

    @Test
    fun objectKeepsInsertionOrder() {
        val v = obj("b" to Number(1.0), "a" to Number(2.0))
        assertEquals("{\"b\":1,\"a\":2}", v.toJson())
        assertEquals(listOf("b", "a"), (JsonValue.parse("{\"b\":1,\"a\":2}") as Obj).value.keys.toList())
    }

    @Test
    fun sortedKeysUseUtf16Order() {
        val v = obj(
            "b" to Number(1.0), "a" to obj("z" to Null, "y" to Null), "\uFF5E" to Null, "\uD83D\uDE00" to Null, "B" to Null,
        )
        assertEquals(
            "{\"B\":null,\"a\":{\"y\":null,\"z\":null},\"b\":1,\"\uD83D\uDE00\":null,\"\uFF5E\":null}",
            v.toJson(sortedKeys = true),
        )
    }

    @Test
    fun duplicateKeysLastWins() {
        assertEquals(obj("a" to Number(2.0)), JsonValue.parse("{\"a\":1,\"a\":2}"))
    }

    @Test
    fun emptyContainers() {
        assertEquals("[]", Arr(emptyList()).toJson())
        assertEquals("{}", Obj(LinkedHashMap()).toJson())
        assertEquals("[[],{}]", Arr(listOf(Arr(emptyList()), Obj(LinkedHashMap()))).toJson())
    }

    @Test
    fun vectorsFileParses() {
        val v = ms.magnus.sdk.support.Vectors.cases("js")
        assertTrue(v.isNotEmpty())
        assertTrue(v.all { it.name.isNotEmpty() })
    }

    @Test
    fun unicodeEscapeAcceptsOnlyAsciiHexDigits() {
        assertEquals(Str("A"), JsonValue.parse("\"\\u0041\""))
        assertEquals(Str("\u00AB"), JsonValue.parse("\"\\u00aB\""))
        // fullwidth digits U+FF10..: Character.digit accepts them, JSON does not
        assertNull(JsonValue.parse("\"\\u\uFF10\uFF10\uFF14\uFF11\""))
        assertNull(JsonValue.parse("\"\\u004\u0661\""))
    }

    @Test
    fun fromAnyGuardsDepthAndCycles() {
        val cyclic = mutableListOf<Any?>()
        cyclic.add(cyclic)
        assertNull(JsonValue.fromAny(cyclic))
        val cyclicMap = mutableMapOf<String, Any?>()
        cyclicMap["self"] = cyclicMap
        assertNull(JsonValue.fromAny(cyclicMap))
        // nesting within the cap still converts
        var ok: Any? = 1
        repeat(500) { ok = listOf(ok) }
        assertNotNull(JsonValue.fromAny(ok))
        var deep: Any? = 1
        repeat(600) { deep = listOf(deep) }
        assertNull(JsonValue.fromAny(deep))
    }
}
