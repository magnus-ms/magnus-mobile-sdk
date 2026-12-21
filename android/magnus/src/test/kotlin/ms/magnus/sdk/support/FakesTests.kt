package ms.magnus.sdk.support

import ms.magnus.sdk.core.getJson
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.putJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FakesTests {
    @Test
    fun manualSchedulerOrderAndNesting() {
        val s = ManualScheduler(time = 0.0)
        val log = ArrayList<String>()
        s.after(2.0) { log.add("b") }
        s.after(1.0) {
            log.add("a")
            s.after(0.5) { log.add("a2") }
            s.after(5.0) { log.add("late") }
        }
        val c = s.after(1.5) { log.add("cancelled") }
        c.cancel()
        s.advance(3.0)
        assertEquals(listOf("a", "a2", "b"), log)
        assertEquals(3000.0, s.time, 0.0)
        s.advance(5.0)
        assertEquals(listOf("a", "a2", "b", "late"), log)
    }

    @Test
    fun inMemoryStoreJson() {
        val st = InMemoryStore()
        val v = JsonValue.Obj(mapOf("x" to JsonValue.Number(1.0)))
        st.putJson(v, "k")
        assertEquals(v, st.getJson("k"))
        st.putJson(null, "k")
        assertNull(st.data("k"))
    }
}
