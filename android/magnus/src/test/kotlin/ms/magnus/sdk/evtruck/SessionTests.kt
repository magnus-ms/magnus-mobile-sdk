package ms.magnus.sdk.evtruck

import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.getJson
import ms.magnus.sdk.support.FakeLifecycle
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.harness
import ms.magnus.sdk.support.Harness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

private fun s(x: String) = JsonValue.Str(x)

class SessionTests {
    private fun session(h: Harness) = Session(h.store, h.ev, h.sched)

    @Test
    fun firstSession() {
        val h = harness()
        val n = session(h).begin()
        assertEquals(1, n)
        assertEquals(listOf("session_first", "session_started"), h.queuedEventNames)
        val day = Session.utcDay(h.sched.time)
        assertEquals(s(day), h.queuedItems.first { it["event_name"] == s("session_first") }["event_params"]?.get("cohort_date"))
        assertEquals(s("1"), h.queuedProps["session_number"])
        assertEquals(s(day), h.queuedProps["cohort_date"])
    }

    @Test
    fun secondProcessCountsUp() {
        val h = harness()
        session(h).begin()
        val before = h.queuedEventNames.size
        val n = session(h).begin()
        assertEquals(2, n)
        assertEquals(before + 1, h.queuedEventNames.size)
        assertEquals("session_started", h.queuedEventNames.last())
        assertEquals(s("2"), h.queuedProps["session_number"])
    }

    @Test
    fun cohortDateKeptFromFirstSession() {
        val h = harness()
        session(h).begin()
        val first = Session.utcDay(h.sched.time)
        h.sched.time += 5 * 86_400_000.0
        session(h).begin()
        assertEquals(s(first), h.store.getJson("session/cohort_date"))
        assertEquals(1, h.queuedEventNames.count { it == "session_first" })
    }

    @Test
    fun numberPersistedBeforeEvents() {
        val h = harness()
        session(h).begin()
        assertEquals(JsonValue.Number(1.0), h.store.getJson("session/number"))
        session(h).begin()
        assertEquals(JsonValue.Number(2.0), h.store.getJson("session/number"))
    }

    @Test
    fun corruptStoredNumberStartsOver() {
        val h = harness()
        h.store.set("garbage".toByteArray(), "session/number")
        assertEquals(1, session(h).begin())
    }

    @Test
    fun utcDayHelper() {
        assertEquals("1970-01-01", Session.utcDay(0.0))
        assertEquals("2023-11-14", Session.utcDay(1_700_000_000_000.0))
        assertEquals("1999-12-31", Session.utcDay(946_684_799_999.0))
        assertEquals("2000-01-01", Session.utcDay(946_684_800_000.0))
        assertEquals("2024-02-29", Session.utcDay(1_709_164_800_000.0))
    }

    @Test
    fun utcDayIsAsciiUnderAnArabicIndicLocale() {
        val saved = Locale.getDefault()
        try {
            for (tag in listOf("fa", "ar-SA", "hi-IN")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                val day = Session.utcDay(1_700_000_000_000.0)
                assertEquals(tag, "2023-11-14", day)
                assertTrue(day.all { it in '0'..'9' || it == '-' })
            }
            Locale.setDefault(Locale("fa"))
            val h = harness()
            session(h).begin()
            assertEquals(s(Session.utcDay(h.sched.time)), h.queuedProps["cohort_date"])
            assertTrue((h.queuedProps["cohort_date"] as JsonValue.Str).value.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))
        } finally {
            Locale.setDefault(saved)
        }
    }

    @Test
    fun fakeLifecycleFirstOnce() {
        val lc = FakeLifecycle()
        val seen = ArrayList<Boolean>()
        var bg = 0
        lc.onForeground = { seen.add(it) }
        lc.onBackground = { done -> bg += 1; done() }
        lc.foreground(); lc.background(); lc.foreground()
        assertEquals(listOf(true, false), seen)
        assertEquals(1, bg)
        assertEquals(1, lc.backgroundDone)
    }
}
