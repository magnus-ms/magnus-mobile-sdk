package ms.magnus.sdk.support

import ms.magnus.sdk.core.JsonValue
import org.junit.Assert.fail

/** Parses a JSON fixture (a test failure when it does not parse). */
internal fun json(text: String): JsonValue {
    val v = JsonValue.parse(text)
    if (v == null) {
        fail("bad JSON fixture: $text")
        return JsonValue.Null
    }
    return v
}
