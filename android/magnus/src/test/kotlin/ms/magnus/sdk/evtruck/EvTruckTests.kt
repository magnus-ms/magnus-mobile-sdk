package ms.magnus.sdk.evtruck

import ms.magnus.sdk.core.MagnusVersion
import ms.magnus.sdk.core.Cancellable
import ms.magnus.sdk.core.FileQueue
import ms.magnus.sdk.core.HttpError
import ms.magnus.sdk.core.HttpResult
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.Scheduler
import ms.magnus.sdk.core.getJson
import ms.magnus.sdk.support.ManualScheduler
import ms.magnus.sdk.support.harness
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.http200
import ms.magnus.sdk.support.items
import ms.magnus.sdk.support.tempDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

private fun s(x: String) = JsonValue.Str(x)
private fun n(x: Double) = JsonValue.Number(x)
private fun n(x: Int) = JsonValue.Number(x.toDouble())
private fun obj(vararg p: Pair<String, JsonValue>) = JsonValue.Obj(linkedMapOf(*p))
private fun fail(e: HttpError) = HttpResult.Failure(e)

private const val EVENT = "/collector/event"
private const val PROPS = "/collector/user-property"

class EvTruckTests {
    @Test
    fun eventBatchShape() {
        val h = harness()
        h.ev.start(); h.ev.track("paywall_open", mapOf("p" to n(1))); h.sched.advance(4.0)
        val body = h.http.bodies(EVENT).last()
        assertEquals(s("android"), body["platform"]); assertEquals(n(42), body["session_id"])
        assertEquals(s(h.identity.idfm), body["idfm"])
        assertEquals(s(""), body["idfa"]); assertEquals(s("IDFV"), body["idfv"])
        assertEquals(JsonValue.Null, body["uid"]); assertEquals(s(""), body["adjust_uid"])
        assertNull(body["appsflyer_uid"])
        assertEquals(s("1.2.3"), body["app_version"]); assertEquals(s("14"), body["os_version"])
        assertEquals(s(MagnusVersion.CURRENT), body["sdk_version"])
        val e = body["events"].items().first()
        assertEquals(1, body["events"].items().size)
        assertEquals(s("paywall_open"), e["event_name"]); assertNotNull(e["event_time_ms"])
        assertEquals(obj("p" to n(1)), e["event_params"])
        assertNull("the queue's own field is not sent", e["kind"])
        assertEquals(setOf("event_name", "event_time_ms", "event_params"), (e as JsonValue.Obj).value.keys)
        assertEquals(
            setOf("platform", "idfm", "idfa", "idfv", "uid", "adjust_uid", "app_version", "os_version", "sdk_version", "session_id", "events"),
            (body as JsonValue.Obj).value.keys,
        )
        val r = h.http.requests[h.http.indices(EVENT)[0]]
        assertEquals("https://evtruck.magnus.ms/collector/event", r.url)
        assertEquals("POST", r.method)
        assertEquals("application/json", r.headers["Content-Type"])
        assertEquals("Bearer TOKEN", h.http.requests.last().headers["Authorization"])
        assertEquals(30_000, r.timeoutMs)
    }

    @Test
    fun eventTimeIsWholeMillisecondsAtTrack() {
        val h = harness()
        h.sched.time = 1_700_000_000_123.75
        h.ev.track("e", emptyMap())
        assertEquals(n(1_700_000_000_123.0), h.queuedItems.first()["event_time_ms"])
        assertEquals(obj(), h.queuedItems.first()["event_params"])
    }

    /** The facade passes the time of the public call; it is stored as whole milliseconds. */
    @Test
    fun eventTimeGivenByTheCaller() {
        val h = harness()
        h.ev.track("e", emptyMap(), 1_600_000_000_456.7)
        assertEquals(n(1_600_000_000_456.0), h.queuedItems.first()["event_time_ms"])
    }

    /** A null parameter stays JSON null. */
    @Test
    fun nullParamStaysNull() {
        val h = harness()
        h.ev.track("e", mapOf("a" to JsonValue.Null))
        h.ev.start(); h.sched.advance(4.0)
        assertEquals(obj("a" to JsonValue.Null), h.http.bodies(EVENT).last()["events"].items().first()["event_params"])
    }

    @Test
    fun nothingIsSentBeforeTheFirstTick() {
        val h = harness()
        h.ev.start(); h.ev.track("e", emptyMap())
        h.sched.advance(3.0)
        assertTrue(h.http.requests.isEmpty())
        h.sched.advance(1.0)
        assertEquals("events and user properties go out together", 2, h.http.requests.size)
    }

    @Test
    fun ticksEvery4Seconds() {
        val h = harness()
        h.ev.start(); h.sched.advance(4.0); h.http.respondAll(http200)
        h.ev.track("a", emptyMap())
        h.sched.advance(3.0); assertEquals(0, h.http.bodies(EVENT).size)
        h.sched.advance(1.0); assertEquals(1, h.http.bodies(EVENT).size)
        h.http.respondAll(http200)
        h.ev.track("b", emptyMap())
        h.sched.advance(3.0); assertEquals(1, h.http.bodies(EVENT).size)
        h.sched.advance(1.0); assertEquals(2, h.http.bodies(EVENT).size)
    }

    @Test
    fun userPropsSendOnlyDiffAndDeviceProps() {
        val h = harness()
        h.ev.start(); h.sched.advance(4.0)
        val first = h.http.bodies(PROPS)
        assertEquals(1, first.size)
        assertTrue("no events part without events", h.http.bodies(EVENT).isEmpty())
        val up = (first.first()["user_properties"] as JsonValue.Obj).value
        assertEquals(s("1700000000000"), up["__last_session__"])
        assertEquals(s(MagnusVersion.CURRENT), up["__sdk_version__"])
        assertEquals(s("magnus-android"), up["__sdk_name__"])
        val device = mapOf(
            "__app_version__" to "1.2.3", "__os_version__" to "14", "__device_type__" to "phone",
            "__device_vendor__" to "Google", "__device_model__" to "Pixel 8", "__device_vid__" to "shiba",
            "__device_locale__" to "en", "__device_country__" to "US",
        )
        for ((k, v) in device) assertEquals(k, s(v), up[k])
        assertEquals(device.size + 3, up.size)
        assertEquals(s("android"), first.first()["platform"])
        assertEquals(n(42), first.first()["session_id"])
        assertNull("the accepted set is saved only after a 2xx", h.store.data("evtruck/user_properties"))
        h.http.respondAll(http200)
        assertEquals(JsonValue.Obj(up), h.store.getJson("evtruck/user_properties"))

        h.ev.setUserProperty("plan", s("pro"))
        h.sched.advance(4.0)
        assertEquals(obj("plan" to s("pro")), h.http.bodies(PROPS).last()["user_properties"])
        h.http.respondAll(http200)

        h.ev.setUserProperty("plan", s("pro"))
        h.sched.advance(4.0)
        assertEquals("an unchanged value is not sent again", 2, h.http.bodies(PROPS).size)
        assertTrue("the item is consumed without a request", h.queuedItems.isEmpty())

        h.device.props["app_version"] = "1.2.4"
        h.ev.setUserProperty("plan", s("max"))
        h.sched.advance(4.0)
        assertEquals(obj("plan" to s("max"), "__app_version__" to s("1.2.4")), h.http.bodies(PROPS).last()["user_properties"])
    }

    @Test
    fun propsDiffAgainstAcceptedSetSurvivesRestart() {
        val h = harness()
        h.ev.start(); h.sched.advance(4.0); h.http.respondAll(http200)
        // A new process with the same store: only the new __last_session__ differs.
        val q = FileQueue(tempDir(), 10_000)
        val ev2 = EvTruck("TOKEN", h.store, q, h.http, h.sched, h.identity, h.device, h.userProps, 7, 0)
        h.sched.advance(10.0)
        ev2.start(); h.sched.advance(4.0)
        val last = h.http.bodies(PROPS).last()
        assertEquals(n(7), last["session_id"])
        assertEquals(obj("__last_session__" to s("1700000014000")), last["user_properties"])
    }

    @Test
    fun lastPropertyValueInABatchWins() {
        val h = harness()
        h.ev.setUserProperty("a", s("1"))
        h.ev.setUserProperty("a", s("2"))
        h.ev.start(); h.sched.advance(4.0)
        assertEquals(s("2"), h.http.bodies(PROPS).last()["user_properties"]["a"])
    }

    @Test
    fun propsNotAcceptedAreResentAndStoredSetUnchanged() {
        val h = harness()
        h.ev.start(); h.sched.advance(4.0)
        h.http.respondAll(fail(HttpError.Status(503)))
        assertNull(h.store.data("evtruck/user_properties"))
        assertEquals(listOf("__last_session__"), h.queuedProps.keys.sorted())
        h.sched.advance(8.0)
        assertEquals(2, h.http.bodies(PROPS).size)
        assertEquals(h.http.bodies(PROPS)[0]["user_properties"], h.http.bodies(PROPS)[1]["user_properties"])
    }

    @Test
    fun permanentlyRejectedPropsAreDroppedAndNotRecordedAsAccepted() {
        val h = harness()
        h.ev.start(); h.sched.advance(4.0)
        h.http.respondAll(fail(HttpError.Status(422)))
        assertTrue(h.queuedItems.isEmpty())
        assertNull(h.store.data("evtruck/user_properties"))
        h.ev.setUserProperty("a", s("x"))
        h.sched.advance(4.0)
        val up = (h.http.bodies(PROPS).last()["user_properties"] as JsonValue.Obj).value
        assertEquals(s("x"), up["a"])
        assertNotNull("device props are still unconfirmed, so they are sent again", up["__sdk_name__"])
    }

    @Test
    fun itemsRemovedOnlyAfterSuccess() {
        val h = harness()
        h.ev.start(); h.ev.track("e", emptyMap()); h.sched.advance(4.0)
        assertEquals(2, h.http.requests.size)
        assertEquals("in flight: still on disk", 2, FileQueue(h.queueDir, 10_000).count)
        h.http.respond(h.http.indices(EVENT)[0], http200)
        assertEquals(0, h.queuedEventNames.size)
        assertEquals("each part is removed on its own response", 1, h.queuedProps.size)
        h.http.respond(h.http.indices(PROPS)[0], http200)
        assertEquals(0, FileQueue(h.queueDir, 10_000).count)
    }

    @Test
    fun unconfirmedBatchIsResentByTheNextProcess() {
        val h = harness()
        h.ev.track("e", emptyMap()); h.ev.start(); h.sched.advance(4.0)
        assertEquals(1, h.http.bodies(EVENT).size)
        // The process dies here. The next one opens the same directory.
        val ev2 = EvTruck("TOKEN", h.store, FileQueue(h.queueDir, 10_000), h.http, h.sched, h.identity, h.device, h.userProps, 1, 0)
        ev2.start(); h.sched.advance(4.0)
        val events = h.http.bodies(EVENT)
        assertEquals(2, events.size)
        assertEquals(s("e"), events[1]["events"].items().first()["event_name"])
    }

    @Test
    fun oneSendInFlight() {
        val h = harness()
        h.ev.start(); h.ev.track("e", emptyMap()); h.sched.advance(4.0)
        assertEquals(2, h.http.requests.size)
        h.ev.track("f", emptyMap())
        h.sched.advance(60.0)
        assertEquals("nothing new while a batch is in flight", 2, h.http.requests.size)
        h.http.respond(h.http.indices(EVENT)[0], http200)
        h.sched.advance(60.0)
        assertEquals("the next tick waits for both parts", 2, h.http.requests.size)
        h.http.respond(h.http.indices(PROPS)[0], http200)
        h.sched.advance(3.0); assertEquals(2, h.http.requests.size)
        h.sched.advance(1.0); assertEquals(3, h.http.requests.size)
        assertEquals(s("f"), h.http.bodies(EVENT).last()["events"].items().first()["event_name"])
    }

    @Test
    fun backoffAndPermanentDrop() {
        val h = harness()
        h.ev.start(); h.ev.track("e", emptyMap()); h.sched.advance(4.0)
        h.http.respond(h.http.indices(PROPS)[0], http200)
        h.http.respond(h.http.indices(EVENT)[0], fail(HttpError.Status(500)))
        h.sched.advance(7.0); assertEquals(2, h.http.requests.size)
        h.sched.advance(1.0); assertEquals(3, h.http.requests.size)
        assertEquals(EVENT, h.http.pathOf(h.http.requests.last()))
        h.http.respond(2, fail(HttpError.Transport("offline")))
        h.sched.advance(15.0); assertEquals(3, h.http.requests.size)
        h.sched.advance(1.0); assertEquals(4, h.http.requests.size)
        h.http.respond(3, fail(HttpError.Status(400)))
        assertTrue("400: dropped", h.queuedItems.isEmpty())

        h.ev.track("g", emptyMap())
        h.sched.advance(4.0); assertEquals("the drop reset the counter: back to 4 s", 5, h.http.requests.size)
        h.http.respond(4, fail(HttpError.Status(429)))
        assertEquals("429: kept", listOf("g"), h.queuedEventNames)
        h.sched.advance(7.0); assertEquals(5, h.http.requests.size)
        h.sched.advance(1.0); assertEquals(6, h.http.requests.size)
        h.http.respond(5, fail(HttpError.Status(408)))
        assertEquals("408: kept", listOf("g"), h.queuedEventNames)
        h.sched.advance(16.0); assertEquals(7, h.http.requests.size)
        h.http.respond(6, http200)
        assertTrue(h.queuedItems.isEmpty())
    }

    @Test
    fun failureOfOnePartBacksOffBoth() {
        val h = harness()
        h.ev.start(); h.ev.track("e", emptyMap()); h.sched.advance(4.0)
        h.http.respond(h.http.indices(EVENT)[0], http200)
        h.http.respond(h.http.indices(PROPS)[0], fail(HttpError.Status(500)))
        h.ev.track("f", emptyMap())
        h.sched.advance(7.0); assertEquals(2, h.http.requests.size)
        h.sched.advance(1.0); assertEquals(4, h.http.requests.size)
        assertEquals(listOf(s("f")), h.http.bodies(EVENT).last()["events"].items().map { it["event_name"] })
    }

    @Test
    fun batchLimits() {
        val h = harness()
        for (i in 0 until 250) h.ev.track("e$i", emptyMap())
        h.ev.start(); h.sched.advance(4.0)
        assertEquals(1, h.http.requests.size)
        assertEquals(100, h.http.bodies(EVENT)[0]["events"].items().size)
        assertEquals(s("e0"), h.http.bodies(EVENT)[0]["events"].items().first()["event_name"])
        h.http.respondAll(http200)
        h.sched.advance(0.0)
        assertEquals("a backlog of a full batch or more is sent right away", 2, h.http.requests.size)
        h.http.respondAll(http200)
        h.sched.advance(3.0)
        assertEquals("less than a full batch left: wait for the tick", 2, h.http.requests.size)
        h.sched.advance(1.0)
        assertEquals(4, h.http.requests.size)
        val events = h.http.bodies(EVENT)
        assertEquals(listOf(100, 100, 50), events.map { it["events"].items().size })
        assertEquals(s("e249"), events[2]["events"].items().last()["event_name"])

        val big = harness()
        val chunk = "x".repeat(10_000)
        for (i in 0 until 5) big.ev.track("big$i", mapOf("s" to s(chunk)))
        big.ev.start(); big.sched.advance(4.0)
        assertEquals("at most 32 768 bytes per batch", 3, big.http.bodies(EVENT)[0]["events"].items().size)
    }

    @Test
    fun oversizedEventDropped() {
        val h = harness()
        h.ev.track("big", mapOf("s" to s("a".repeat(40_000))))
        assertTrue(h.queuedItems.isEmpty())
        assertNull(h.userProps.counters["big"])
        h.ev.track("almost", mapOf("s" to s("a".repeat(32_000))))
        assertEquals(listOf("almost"), h.queuedEventNames)
        assertFalse(h.ev.setUserProperty("big", s("a".repeat(40_000))))
        assertNull(h.queuedProps["big"])
        assertNull(h.userProps.all["big"])
    }

    @Test
    fun emptyEventNameIgnored() {
        val h = harness()
        h.ev.track("", mapOf("a" to n(1)))
        assertTrue(h.queuedItems.isEmpty())
        assertTrue(h.userProps.counters.isEmpty())
    }

    @Test
    fun setUserPropertyConversions() {
        val h = harness()
        assertTrue(h.ev.setUserProperty("s", s("v")))
        assertTrue(h.ev.setUserProperty("i", n(5)))
        assertTrue(h.ev.setUserProperty("d", n(1.5)))
        assertTrue(h.ev.setUserProperty("big", n(1e21)))
        assertTrue(h.ev.setUserProperty("t", JsonValue.Bool(true)))
        assertTrue(h.ev.setUserProperty("f", JsonValue.Bool(false)))
        assertTrue(h.ev.setUserProperty("n", JsonValue.Null))
        assertFalse(h.ev.setUserProperty("o", obj("a" to n(1))))
        assertFalse(h.ev.setUserProperty("a", JsonValue.Arr(listOf(n(1)))))
        assertFalse(h.ev.setUserProperty("", s("x")))
        assertEquals(
            mapOf("s" to s("v"), "i" to s("5"), "d" to s("1.5"), "big" to s("1e+21"), "t" to s("true"), "f" to s("false"), "n" to s("")),
            h.queuedProps,
        )
        // Local props (Mutator segments) keep numbers as numbers; bool and null are converted as in RN.
        assertEquals(n(5), h.userProps.all["i"])
        assertEquals(s("true"), h.userProps.all["t"])
        assertEquals(s(""), h.userProps.all["n"])
        assertNull(h.userProps.all["o"]); assertNull(h.userProps.all["a"])
    }

    @Test
    fun headerIsBuiltAtSendTime() {
        val h = harness()
        h.ev.track("e", emptyMap())
        h.identity.uid = "user-1"; h.identity.adjustId = "adj-1"; h.device.idfaValue = "IDFA-1"
        h.ev.start(); h.sched.advance(4.0)
        val body = h.http.bodies(EVENT).last()
        assertEquals(s("user-1"), body["uid"])
        assertEquals(s("adj-1"), body["adjust_uid"])
        assertEquals(s("IDFA-1"), body["idfa"])
        assertEquals(s("user-1"), h.http.bodies(PROPS).last()["uid"])
    }

    @Test
    fun waitsForMmpIdThenSendsWithout() {
        val h = harness(8000)
        h.ev.start(); h.ev.track("e", emptyMap())
        h.sched.advance(7.0); h.ev.flush()
        assertTrue("no request while waiting for an MMP id", h.http.requests.isEmpty())
        h.sched.advance(1.0)
        assertEquals(s(""), h.http.bodies(EVENT).last()["adjust_uid"])
        h.http.respondAll(http200)
        h.ev.track("f", emptyMap())
        h.sched.advance(4.0)
        assertEquals("then the normal 4 s ticks", 2, h.http.bodies(EVENT).size)
    }

    @Test
    fun mmpIdEndsTheWaitAtOnce() {
        val h = harness(8000)
        h.ev.start(); h.ev.track("e", emptyMap())
        h.sched.advance(3.0)
        h.ev.mmpIdChanged()
        assertTrue("a call without a stored id does not end the wait", h.http.requests.isEmpty())
        h.identity.adjustId = "adj"; h.ev.mmpIdChanged()
        assertEquals(s("adj"), h.http.bodies(EVENT).last()["adjust_uid"])
        assertEquals(2, h.http.requests.size)
        h.http.respondAll(http200)
        h.sched.advance(5.0)
        assertEquals("the timeout no longer fires a send", 2, h.http.requests.size)
    }

    @Test
    fun appsFlyerIdAlsoEndsTheWait() {
        val h = harness(8000)
        h.ev.start(); h.ev.track("e", emptyMap())
        h.sched.advance(1.0)
        h.identity.appsFlyerId = "af"; h.ev.mmpIdChanged()
        val body = h.http.bodies(EVENT).last()
        assertEquals(s("af"), body["appsflyer_uid"])
        assertEquals(s(""), body["adjust_uid"])
    }

    @Test
    fun noWaitWhenMmpIdStored() {
        val h = harness(8000)
        h.identity.adjustId = "adj"
        h.ev.start(); h.ev.track("e", emptyMap())
        h.sched.advance(4.0)
        assertEquals(s("adj"), h.http.bodies(EVENT).last()["adjust_uid"])
    }

    @Test
    fun appsflyerOnlyAfterSet() {
        val h = harness()
        h.ev.start(); h.ev.track("a", emptyMap()); h.sched.advance(4.0)
        assertNull(h.http.bodies(EVENT).last()["appsflyer_uid"])
        h.http.respondAll(http200)
        h.identity.appsFlyerId = "af"
        h.ev.track("b", emptyMap()); h.sched.advance(4.0)
        assertEquals(s("af"), h.http.bodies(EVENT).last()["appsflyer_uid"])
    }

    @Test
    fun flushSendsNow() {
        val h = harness()
        h.ev.flush()
        assertTrue("nothing before start", h.http.requests.isEmpty())
        h.ev.start(); h.ev.track("e", emptyMap())
        h.ev.flush()
        assertEquals(2, h.http.requests.size)
        h.http.respondAll(http200)
        h.ev.track("f", emptyMap())
        h.sched.advance(3.0); assertEquals(2, h.http.requests.size)
        h.sched.advance(1.0); assertEquals("the tick cycle continues after a flush", 3, h.http.requests.size)
    }

    @Test
    fun flushDuringInFlightSendsRightAfterIt() {
        val h = harness()
        h.ev.start(); h.ev.track("e", emptyMap()); h.sched.advance(4.0)
        h.ev.track("f", emptyMap())
        h.ev.flush()
        assertEquals("still one batch at a time", 2, h.http.requests.size)
        h.http.respondAll(http200)
        h.sched.advance(0.0)
        assertEquals(3, h.http.requests.size)
        assertEquals(s("f"), h.http.bodies(EVENT).last()["events"].items().first()["event_name"])
        h.http.respondAll(http200)
        h.ev.track("g", emptyMap())
        h.sched.advance(3.0); assertEquals("the request is used up: back to 4 s ticks", 3, h.http.requests.size)
        h.sched.advance(1.0); assertEquals(4, h.http.requests.size)
    }

    @Test
    fun flushDuringInFlightThenFailureBacksOff() {
        val h = harness()
        h.ev.start(); h.sched.advance(4.0)
        h.ev.flush()
        h.http.respondAll(fail(HttpError.Status(500)))
        h.sched.advance(7.0); assertEquals(1, h.http.requests.size)
        h.sched.advance(1.0); assertEquals(2, h.http.requests.size)
    }

    @Test
    fun flushDuringBackoffRetriesNow() {
        val h = harness()
        h.ev.start(); h.sched.advance(4.0)
        h.http.respondAll(fail(HttpError.Status(500)))
        h.ev.flush()
        assertEquals(2, h.http.requests.size)
    }

    @Test
    fun secondStartIgnored() {
        val h = harness()
        h.ev.start(); h.sched.advance(1.0); h.ev.start()
        assertEquals("one __last_session__", 1, h.queuedItems.size)
        h.sched.advance(3.0)
        assertEquals(1, h.http.requests.size)
        h.sched.advance(4.0)
        assertEquals(1, h.http.requests.size)
    }

    @Test
    fun corruptQueueItemsAreDropped() {
        val dir = tempDir()
        val q = FileQueue(dir, 10_000)
        q.enqueue("not json".toByteArray())
        q.enqueue("{\"kind\":\"other\"}".toByteArray())
        q.enqueue("{\"kind\":\"prop\",\"name\":\"a\"}".toByteArray())
        val h = harness()
        val ev = EvTruck("TOKEN", h.store, q, h.http, h.sched, h.identity, h.device, h.userProps, 1, 0)
        ev.track("e", emptyMap())
        ev.start(); h.sched.advance(4.0)
        assertEquals(1, h.http.bodies(EVENT).size)
        assertNull(h.http.bodies(PROPS).last()["user_properties"]["a"])
        h.http.respondAll(http200)
        assertEquals(0, q.count)
    }

    @Test
    fun countersAndLocalPropsUpdated() {
        val h = harness()
        h.ev.track("e", emptyMap()); h.ev.track("e", mapOf("x" to JsonValue.Bool(true)))
        assertEquals(2L, h.userProps.counters["e"])
        h.ev.setUserProperty("a", n(5))
        assertEquals(n(5), h.userProps.all["a"])
        assertEquals(s("5"), h.queuedProps["a"])
        h.ev.start()
        assertEquals(s("1700000000000"), h.userProps.all["__last_session__"])
    }

    /** An event or property that could not be queued is not counted and not stored locally. */
    @Test
    fun failedEnqueueLeavesCountersAndLocalPropsUnchanged() {
        val h = harness()
        assertTrue(h.queueDir.deleteRecursively())
        h.queueDir.writeBytes("x".toByteArray())
        h.ev.track("e", emptyMap())
        assertNull(h.userProps.counters["e"])
        assertFalse(h.ev.setUserProperty("p", s("v")))
        assertNull(h.userProps.all["p"])
        assertEquals(0, h.queue.count)

        // The queue can be written again.
        assertTrue(h.queueDir.delete())
        assertTrue(h.queueDir.mkdirs())
        h.ev.track("e", emptyMap())
        assertEquals(1L, h.userProps.counters["e"])
        assertTrue(h.ev.setUserProperty("p", s("v")))
        assertEquals(s("v"), h.userProps.all["p"])
        assertEquals(2, h.queue.count)
    }

    /**
     * While no queued item can be read (a device-wide failure) they are all kept and the send backs off
     * like a failure (no busy loop). A lone unreadable item is dropped once a later one reads: FileQueueTests.
     */
    @Test
    fun unreadableQueueIsKeptAndRetriedWithBackoff() {
        /** Runs timers on the harness clock, but stops a runaway loop of immediate re-ticks so it fails, not hangs. */
        class GuardedScheduler(val base: ManualScheduler) : Scheduler {
            var timers = 0
            override fun now(): Double = base.now()
            override fun after(seconds: Double, work: () -> Unit): Cancellable {
                timers += 1
                return if (timers > 1000) base.after(86_400.0) {} else base.after(seconds, work)
            }
        }

        val h = harness()
        val sched = GuardedScheduler(h.sched)
        val ev = EvTruck("TOKEN", h.store, h.queue, h.http, sched, h.identity, h.device, h.userProps, 1, 0)
        for (i in 0 until EvTruck.MAX_BATCH_ITEMS + 20) ev.track("e$i", emptyMap())
        val names = h.queueDir.list().orEmpty().sorted()
        val saved = names.associate { it to File(h.queueDir, it).readBytes() }
        for (name in names) {
            val file = File(h.queueDir, name)
            assertTrue(file.delete())
            assertTrue(file.mkdir())
        }

        val sink = ms.magnus.sdk.support.CapturingLogSink()
        val oldSink = ms.magnus.sdk.core.Log.sink
        ms.magnus.sdk.core.Log.sink = sink
        try {
            ev.start()
            h.sched.advance(4.0)
        } finally {
            ms.magnus.sdk.core.Log.sink = oldSink
        }
        assertEquals("one warning per peek, not one per item", 1, sink.warnings.count { it.contains("cannot be read now") })
        assertTrue("nothing can be read at the head: no request", h.http.requests.isEmpty())
        assertEquals("nothing dropped (+ __last_session__)", EvTruck.MAX_BATCH_ITEMS + 21, h.queue.count)
        assertTrue("no busy loop over the backlog", sched.timers < 10)

        for ((name, data) in saved) {
            val file = File(h.queueDir, name)
            assertTrue(file.delete())
            file.writeBytes(data)
        }
        h.sched.advance(7.9)
        assertTrue("the next try is after the 8 s backoff", h.http.requests.isEmpty())
        h.sched.advance(0.1)
        assertEquals(1, h.http.requests.size)
        val events = h.http.bodies(EVENT).first()["events"].items()
        assertEquals("the kept item goes first", s("e0"), events.first()["event_name"])
    }
}

/** Flush completion, non-finite properties, and edge cases around an in-flight batch, the MMP id wait and errors. */
class EvTruckFlushAndEdgeCaseTests {
    @Test
    fun flushCompletionAfterInFlightBatch() {
        val h = harness()
        h.ev.start(); h.ev.track("e", emptyMap()); h.sched.advance(4.0)
        assertEquals(2, h.http.requests.size)
        var done = 0
        h.ev.flush { done += 1 }
        assertEquals(0, done)
        h.http.respond(0, http200)
        assertEquals(0, done)
        h.http.respond(1, http200)
        assertEquals(1, done)
    }

    @Test
    fun flushStartedBatchCompletesAfterResponse() {
        val h = harness()
        h.ev.start(); h.ev.track("e", emptyMap())
        var done = 0
        h.ev.flush { done += 1 }
        assertEquals(2, h.http.requests.size)
        assertEquals(0, done)
        h.http.respondAll(http200)
        assertEquals(1, done)
    }

    @Test
    fun flushCompletionOnFailureAndPermanentDrop() {
        val h = harness()
        h.ev.start(); h.ev.track("e", emptyMap())
        var done = 0
        h.ev.flush { done += 1 }
        h.http.respond(h.http.indices(EVENT)[0], fail(HttpError.Status(500)))
        assertEquals(0, done)
        h.http.respond(h.http.indices(PROPS)[0], fail(HttpError.Status(400)))
        assertEquals(1, done)
    }

    @Test
    fun flushNothingToSendCompletesAtOnce() {
        val h = harness()
        h.ev.start()
        h.ev.flush { }   // __last_session__ is queued: drain it first
        h.http.respondAll(http200)
        var done = 0
        h.ev.flush { done += 1 }
        assertEquals(1, done)
    }

    @Test
    fun flushBeforeStartAndDuringMmpWaitCompleteAtOnce() {
        val h = harness(8000)
        var done = 0
        h.ev.flush { done += 1 }
        assertEquals(1, done)
        h.ev.start(); h.ev.track("e", emptyMap())
        h.ev.flush { done += 1 }
        assertEquals(2, done)
        assertEquals(0, h.http.requests.size)
    }

    @Test
    fun twoFlushesDuringOneBatchEachCompleteOnce() {
        val h = harness()
        h.ev.start(); h.ev.track("e", emptyMap()); h.sched.advance(4.0)
        var a = 0
        var b = 0
        h.ev.flush { a += 1 }
        h.ev.flush { b += 1 }
        h.http.respondAll(http200)
        assertEquals(listOf(1, 1), listOf(a, b))
        h.sched.advance(0.0)
        h.http.respondAll(http200)
        assertEquals(listOf(1, 1), listOf(a, b))
    }

    @Test
    fun nonFiniteUserPropertyRejected() {
        val h = harness()
        h.ev.setUserProperty("ok", s("1"))
        assertFalse(h.ev.setUserProperty("nan", n(Double.NaN)))
        assertFalse(h.ev.setUserProperty("inf", n(Double.POSITIVE_INFINITY)))
        h.ev.setUserProperty("later", s("x"))
        val persisted = h.store.getJson("user_props/props")
        assertEquals(s("x"), persisted["later"])
        assertNull(persisted["nan"])
        assertNull(h.queuedProps["nan"])
    }

    @Test
    fun propSetDuringInFlightPropsRequest() {
        val h = harness()
        h.ev.setUserProperty("plan", s("pro"))
        h.ev.start(); h.sched.advance(4.0)
        assertEquals(1, h.http.requests.size)
        h.ev.setUserProperty("plan", s("max"))
        h.http.respondAll(http200)
        assertEquals(s("pro"), h.store.getJson("evtruck/user_properties")["plan"])
        assertEquals(mapOf("plan" to s("max")), h.queuedProps)
        h.sched.advance(4.0)
        assertEquals(obj("plan" to s("max")), h.http.bodies(PROPS).last()["user_properties"])
        h.http.respondAll(http200)
        assertEquals(s("max"), h.store.getJson("evtruck/user_properties")["plan"])
        assertTrue(h.queuedItems.isEmpty())
    }

    @Test
    fun eventsOkPropsTransientRetriesPropsAlone() {
        val h = harness()
        h.ev.start(); h.ev.track("e", emptyMap()); h.sched.advance(4.0)
        h.http.respond(h.http.indices(PROPS)[0], fail(HttpError.Status(500)))
        h.http.respond(h.http.indices(EVENT)[0], http200)
        assertEquals(0, h.queuedEventNames.size)
        assertEquals(listOf("__last_session__"), h.queuedProps.keys.sorted())
        h.sched.advance(8.0)
        assertEquals(3, h.http.requests.size)
        assertEquals(PROPS, h.http.pathOf(h.http.requests.last()))
    }

    @Test
    fun mmpIdChangedAfterTimeoutDoesNothing() {
        val h = harness(8000)
        h.ev.start(); h.ev.track("e", emptyMap())
        h.sched.advance(8.0)
        assertEquals(2, h.http.requests.size)
        h.identity.adjustId = "adj"; h.ev.mmpIdChanged()
        assertEquals(2, h.http.requests.size)
        h.http.respondAll(http200)
        h.sched.advance(4.0)
        assertEquals(2, h.http.requests.size)
    }

    @Test
    fun flushDuringMmpWaitThenWaitEndsSendsOnce() {
        val h = harness(8000)
        h.ev.start(); h.ev.track("e", emptyMap()); h.ev.flush()
        h.identity.appsFlyerId = "af"; h.ev.mmpIdChanged()
        assertEquals(2, h.http.requests.size)
        h.sched.advance(8.0)
        assertEquals(2, h.http.requests.size)
    }

    @Test
    fun trimAtCapWhileInFlight() {
        val h = harness()
        val q = FileQueue(tempDir(), 3)
        val ev = EvTruck("T", h.store, q, h.http, h.sched, h.identity, h.device, h.userProps, 1, 0)
        ev.track("a", emptyMap()); ev.track("b", emptyMap())
        ev.start(); h.sched.advance(4.0)
        ev.track("c", emptyMap()); ev.track("d", emptyMap()); ev.track("e", emptyMap())
        assertEquals(3, q.count)
        h.http.respondAll(http200)
        assertEquals(3, q.count)
        h.sched.advance(4.0)
        assertEquals(listOf(s("c"), s("d"), s("e")), h.http.bodies(EVENT).last()["events"].items().map { it["event_name"] })
    }

    /** Device props are read once per send, not per property. */
    @Test
    fun devicePropsReadOncePerSend() {
        val h = harness()
        var reads = 0
        val counting = object : ms.magnus.sdk.core.DeviceInfoProvider {
            override fun idfa() = ""
            override fun idfv() = "IDFV"
            override val props: Map<String, String> get() { reads += 1; return h.device.props }
            override fun refreshAdvertisingId() {}
        }
        val ev = EvTruck("T", h.store, FileQueue(tempDir(), 100), h.http, h.sched, h.identity, counting, h.userProps, 1, 0)
        ev.setUserProperty("a", s("1")); ev.setUserProperty("b", s("2")); ev.track("e", emptyMap())
        ev.start(); h.sched.advance(4.0)
        assertEquals(1, reads)
    }

    private class FlakyStore : ms.magnus.sdk.core.KeyValueStore {
        val inner = ms.magnus.sdk.support.InMemoryStore()
        var failReads = false
        var failWrites = false
        override fun data(key: String): ByteArray? {
            if (failReads && key == "evtruck/user_properties") throw java.io.IOException("read")
            return inner.data(key)
        }
        override fun set(data: ByteArray?, key: String) {
            if (failWrites && key == "evtruck/user_properties") throw java.io.IOException("write")
            inner.set(data, key)
        }
    }

    private fun flaky(store: FlakyStore): Triple<ms.magnus.sdk.evtruck.EvTruck, ms.magnus.sdk.support.FakeHTTP, ManualScheduler> {
        val http = ms.magnus.sdk.support.FakeHTTP()
        val sched = ManualScheduler()
        val ev = ms.magnus.sdk.evtruck.EvTruck(
            "TOKEN", store, FileQueue(File(tempDir(), "q"), 10_000), http, sched,
            ms.magnus.sdk.core.Identity(store), ms.magnus.sdk.support.FakeDevice(),
            ms.magnus.sdk.core.LocalUserProps(store), 42, 0,
        )
        return Triple(ev, http, sched)
    }

    /** An exception inside tick() must not leave the send cycle without a timer. */
    @Test
    fun exceptionInTickKeepsTheTimer() {
        val store = FlakyStore()
        val (ev, http, sched) = flaky(store)
        ev.start()
        ev.setUserProperty("a", s("1"))
        store.failReads = true
        try { sched.advance(4.0) } catch (e: java.io.IOException) { /* logged by the core wrapper in production */ }
        assertTrue("a timer is pending", sched.pendingCount > 0)
        store.failReads = false
        sched.advance(10.0)
        assertEquals(1, http.indices(PROPS).size)
    }

    /** An exception while committing a 2xx must not leave inFlight = true. */
    @Test
    fun exceptionInCompletionDoesNotWedgeInFlight() {
        val store = FlakyStore()
        val (ev, http, sched) = flaky(store)
        ev.start()
        ev.setUserProperty("a", s("1"))
        sched.advance(4.0)
        store.failWrites = true
        try { http.respond(http.indices(PROPS)[0], http200) } catch (e: java.io.IOException) { /* expected */ }
        store.failWrites = false
        sched.advance(60.0)
        assertEquals("the part is sent again", 2, http.indices(PROPS).size)
    }

    /** `http.send` throwing an Error (not an Exception) must not wedge inFlight. */
    @Test
    fun errorFromHttpSendDoesNotWedgeInFlight() {
        val store = FlakyStore()
        var calls = 0
        val http = object : ms.magnus.sdk.core.HttpClient {
            override fun send(request: ms.magnus.sdk.core.HttpRequest, completion: (HttpResult) -> Unit) {
                calls += 1
                if (calls == 1) throw OutOfMemoryError("pthread_create failed")
                completion(http200)
            }
        }
        val sched = ManualScheduler()
        val ev = ms.magnus.sdk.evtruck.EvTruck(
            "TOKEN", store, FileQueue(File(tempDir(), "q"), 10_000), http, sched,
            ms.magnus.sdk.core.Identity(store), ms.magnus.sdk.support.FakeDevice(),
            ms.magnus.sdk.core.LocalUserProps(store), 42, 0,
        )
        ev.start()
        ev.track("e", emptyMap())
        sched.advance(4.0)
        sched.advance(60.0)
        assertTrue("the batch is sent again after the backoff", calls >= 2)
    }
}
