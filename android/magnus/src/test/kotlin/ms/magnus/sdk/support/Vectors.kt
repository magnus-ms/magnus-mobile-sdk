package ms.magnus.sdk.support

import ms.magnus.sdk.core.JsonValue
import java.io.File

/** Loads `test-vectors/<name>.json` from the directory in the `magnus.vectors` system property. */
internal object Vectors {
    class Case(val name: String, val input: JsonValue, val output: JsonValue)

    /** The parsed file `test-vectors/<name>.json` (name without extension). */
    fun load(name: String): JsonValue {
        val dir = System.getProperty("magnus.vectors")
            ?: throw IllegalStateException("system property magnus.vectors is not set")
        val text = File(dir, "$name.json").readText(Charsets.UTF_8)
        return JsonValue.parse(text) ?: throw IllegalStateException("test-vectors/$name.json is not valid JSON")
    }

    /** The `cases` of `test-vectors/<name>.json`. */
    fun cases(name: String): List<Case> {
        val arr = load(name)["cases"].arrayValue
            ?: throw IllegalStateException("test-vectors/$name.json has no cases array")
        return arr.map { Case(it["name"].stringValue ?: "", it["input"] ?: JsonValue.Null, it["output"] ?: JsonValue.Null) }
    }
}

internal operator fun JsonValue?.get(key: String): JsonValue? = (this as? JsonValue.Obj)?.value?.get(key)

internal val JsonValue?.stringValue: String? get() = (this as? JsonValue.Str)?.value

internal val JsonValue?.arrayValue: List<JsonValue>? get() = (this as? JsonValue.Arr)?.value
