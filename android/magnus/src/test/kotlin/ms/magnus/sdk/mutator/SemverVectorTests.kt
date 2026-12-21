package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.JsonValue.Null
import ms.magnus.sdk.core.JsonValue.Str
import ms.magnus.sdk.support.Vectors
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.stringValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SemverVectorTests {
    @Test
    fun semver() {
        val cases = Vectors.cases("semver")
        assertEquals(4498, cases.size)
        val failures = ArrayList<String>()
        for (c in cases) {
            val want: JsonValue
            val got: JsonValue
            when (c.input["fn"].stringValue) {
                "clean" -> {
                    got = SemverLite.clean(c.input["v"].stringValue ?: "")?.let { Str(it) } ?: Null
                    want = c.output
                }
                "coerce" -> {
                    got = SemverLite.coerce(c.input["v"] ?: Null)?.let { Str(it) } ?: Null
                    want = c.output
                }
                "cmp" -> {
                    val r = SemverLite.cmp(
                        c.input["a"].stringValue ?: "", c.input["op"].stringValue ?: "", c.input["b"].stringValue ?: "",
                    )
                    got = r?.let { JsonValue.Bool(it) } ?: JsonValue.Obj(linkedMapOf("error" to JsonValue.Bool(true)))
                    want = c.output
                }
                else -> {
                    failures.add("${c.name}: unknown fn")
                    continue
                }
            }
            if (got != want) failures.add("${c.name}: got $got, want $want")
        }
        assertTrue("${failures.size} failed: ${failures.take(20)}", failures.isEmpty())
    }

    private val nfc = "\u00E9"
    private val nfd = "e\u0301"

    @Test
    fun strictEqualsIsByCodeUnits() {
        assertEquals(false, SemverLite.cmp(nfc, "===", nfd))
        assertEquals(true, SemverLite.cmp(nfc, "!==", nfd))
        assertFalse(SemverLite.cmp(nfc, "===", nfd)!!)
    }
}
