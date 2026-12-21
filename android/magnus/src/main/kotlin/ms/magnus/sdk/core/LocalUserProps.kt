package ms.magnus.sdk.core

import ms.magnus.sdk.mutator.asLong

/**
 * User properties set through the SDK and per-event counters, kept locally so Mutator segments (`user props`) and
 * `performed_events` can read them. Values keep their JSON type. Keys: `user_props/props`, `user_props/counters`.
 * Not thread-safe: the core thread only.
 */
internal class LocalUserProps(private val store: KeyValueStore) {
    var all: Map<String, JsonValue>
        private set
    var counters: Map<String, Long>
        private set

    init {
        all = (store.getJson(PROPS_KEY) as? JsonValue.Obj)?.value ?: emptyMap()
        counters = decodeCounters(store.getJson(COUNTERS_KEY))
    }

    fun set(name: String, value: JsonValue) {
        val next = LinkedHashMap(all)
        next[name] = value
        all = next
        store.putJson(JsonValue.Obj(next), PROPS_KEY)
    }

    fun increment(event: String) {
        val next = LinkedHashMap(counters)
        next[event] = (next[event] ?: 0L) + 1L
        counters = next
        store.putJson(JsonValue.Obj(next.mapValues { JsonValue.Number(it.value.toDouble()) }), COUNTERS_KEY)
    }

    private companion object {
        const val PROPS_KEY = "user_props/props"
        const val COUNTERS_KEY = "user_props/counters"

        /** Like a failed `[String: Int]` decode: one bad value empties the whole map. */
        fun decodeCounters(v: JsonValue?): Map<String, Long> {
            val obj = (v as? JsonValue.Obj)?.value ?: return emptyMap()
            val out = LinkedHashMap<String, Long>()
            for ((k, n) in obj) {
                val n64 = asLong(n) ?: return emptyMap()
                out[k] = n64
            }
            return out
        }
    }
}
