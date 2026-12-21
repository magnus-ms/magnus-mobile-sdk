package ms.magnus.sdk.core

import ms.magnus.sdk.support.InMemoryStore
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalUserPropsTests {
    @Test
    fun countersAndPropsPersist() {
        val store = InMemoryStore()
        val p = LocalUserProps(store)
        p.increment("a"); p.increment("a"); p.increment("b")
        p.set("age", JsonValue.Number(30.0)); p.set("plan", JsonValue.Str("pro")); p.set("flag", JsonValue.Bool(true))
        val q = LocalUserProps(store)
        assertEquals(mapOf("a" to 2L, "b" to 1L), q.counters)
        assertEquals(JsonValue.Number(30.0), q.all["age"])
        assertEquals(JsonValue.Str("pro"), q.all["plan"])
        assertEquals(JsonValue.Bool(true), q.all["flag"])
        q.increment("a")
        assertEquals(3L, LocalUserProps(store).counters["a"])
        q.set("age", JsonValue.Number(31.0))
        assertEquals(JsonValue.Number(31.0), LocalUserProps(store).all["age"])
    }

    @Test
    fun unreadableStoredValuesStartEmpty() {
        val store = InMemoryStore()
        store.putJson(JsonValue.Str("x"), "user_props/props")
        store.putJson(JsonValue.Obj(mapOf("a" to JsonValue.Str("x"))), "user_props/counters")
        val p = LocalUserProps(store)
        assertEquals(emptyMap<String, JsonValue>(), p.all)
        assertEquals(emptyMap<String, Long>(), p.counters)
    }

    @Test
    fun counterAbove32BitsDecodesAndIncrementsIntact() {
        val store = InMemoryStore()
        store.putJson(JsonValue.Obj(mapOf("a" to JsonValue.Number(3_000_000_000.0))), "user_props/counters")
        val p = LocalUserProps(store)
        assertEquals(3_000_000_000L, p.counters["a"])
        p.increment("a")
        assertEquals(3_000_000_001L, LocalUserProps(store).counters["a"])
    }
}
