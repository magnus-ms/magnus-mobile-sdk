package ms.magnus.sdk.purchases

import java.io.File
import ms.magnus.sdk.core.FileQueue
import ms.magnus.sdk.core.HttpError
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.KeyValueStore
import ms.magnus.sdk.core.LocalUserProps
import ms.magnus.sdk.core.Log
import ms.magnus.sdk.core.MagnusVersion
import ms.magnus.sdk.core.getJson
import ms.magnus.sdk.evtruck.EvTruck
import ms.magnus.sdk.support.CapturingLogSink
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.http200
import ms.magnus.sdk.support.testPurchase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Port of `PurchasesTests.swift`; the StoreKit test of revoked (refunded) transactions has no Android equivalent. */
class PurchasesTests {
    private val sink = CapturingLogSink()
    private var oldSink = Log.sink

    @Before
    fun captureLog() {
        oldSink = Log.sink
        Log.sink = sink
    }

    @After
    fun restoreLog() {
        Log.sink = oldSink
    }

    private fun s(v: String) = JsonValue.Str(v)
    private fun n(v: Double) = JsonValue.Number(v)

    /** The EvTruck events keep the time of the public call, like `track`. */
    @Test
    fun evTruckEventsKeepTheGivenTime() {
        val f = PFix()
        f.purchases.track(sub(), 1_234_567.8)
        val times = f.h.queuedItems.filter { it["kind"] == s("event") }.map { it["event_time_ms"] }
        assertEquals(listOf<JsonValue?>(n(1_234_567.0), n(1_234_567.0)), times)
    }

    @Test
    fun subTruckBody() {
        val f = PFix()
        f.h.identity.uid = "user-1"
        f.h.identity.adjustId = "adj-1"
        f.purchases.track(sub())
        val r = f.h.http.requests.last()
        assertEquals("POST", r.method)
        assertEquals("https://subtruck.magnus.ms/api/v2/transaction/", r.url)
        assertNull(r.headers["Authorization"])
        assertEquals("application/json", r.headers["Content-Type"])
        assertEquals(30_000, r.timeoutMs)
        val b = f.bodyOf(r)!!
        assertEquals(s("TOKEN"), b["token"])
        val t = b["transaction"] as JsonValue.Obj
        assertEquals(s("GPA.2000001"), t["orderId"])
        assertEquals(s("pro.month"), t["productId"])
        assertEquals(s(""), b["firebase_instance_id"])
        assertEquals(s(""), b["fcm_token"])
        assertEquals(s(f.h.identity.idfm), b["idfm"])
        assertEquals(s("IDFV"), b["idfv"])
        assertEquals(s(""), b["idfa"])
        assertEquals(s("user-1"), b["uid"])
        assertEquals(s("adj-1"), b["adjust_uid"])
        assertEquals(s("1.2.3"), b["app_version"])
        assertEquals(s("14"), b["os_version"])
        assertEquals(s(MagnusVersion.CURRENT), b["sdk_version"])
        assertNull(b["appsflyer_uid"])
        assertEquals(
            setOf(
                "token", "app_version", "os_version", "sdk_version", "idfm", "idfa", "idfv", "uid", "adjust_uid",
                "firebase_instance_id", "fcm_token", "transaction",
            ),
            (b as JsonValue.Obj).value.keys,
        )
    }

    @Test
    fun unsetIdsAndAppsFlyer() {
        val f = PFix()
        f.purchases.track(sub())
        val b = f.bodyOf(f.h.http.requests.last())!!
        assertEquals(JsonValue.Null, b["uid"])
        assertEquals(s(""), b["adjust_uid"])
        assertNull(b["appsflyer_uid"])
        f.h.http.respondAll(http200)
        f.h.identity.appsFlyerId = "af-1"
        f.purchases.track(sub("GPA.2000002", "tok-2"))
        assertEquals(s("af-1"), f.bodyOf(f.h.http.requests.last())!!["appsflyer_uid"])
    }

    @Test
    fun headerIdsReadAtSendTime() {
        val f = PFix()
        f.purchases.track(sub())
        f.h.http.respond(0, PFix.fail(500))
        f.h.identity.uid = "late"
        f.h.sched.advance(8.0)
        assertEquals(s("late"), f.bodyOf(f.h.http.requests.last())!!["uid"])
    }

    @Test
    fun evTruckEvents() {
        val f = PFix()
        f.purchases.track(sub())
        val events = f.events
        assertEquals(listOf("ecommerce_purchase", "subscription_success"), events.map { it.name })
        assertEquals(
            mapOf(
                "item_id" to s("pro.month"), "item_name" to s("pro.month"),
                "value" to n(9.99), "price" to n(9.99), "currency" to s("USD"),
                "transaction_id" to s("GPA.2000001"), "is_promo_product" to JsonValue.Bool(false),
            ),
            events[0].params,
        )
        assertEquals(emptyMap<String, JsonValue>(), events[1].params)

        val f2 = PFix()
        f2.purchases.track(testPurchase("GPA.9", "coins", "t", 1.0, "EUR", false))
        assertEquals(listOf("ecommerce_purchase", "in_app_success"), f2.events.map { it.name })
    }

    @Test
    fun duplicateTransactionIgnoredAcrossRestart() {
        val f = PFix()
        f.purchases.track(sub())
        f.purchases.track(sub())
        assertEquals(1, f.subTruckRequests.size)
        assertEquals(2, f.events.size)
        f.h.http.respondAll(http200)

        val again = f.remake()
        again.track(sub())
        assertEquals(1, f.subTruckRequests.size)
        assertEquals(2, f.events.size)
        assertEquals(0, f.queueCount)

        again.track(sub("GPA.2000002", "tok-2"))
        assertEquals(2, f.subTruckRequests.size)
        assertEquals(4, f.events.size)
    }

    @Test
    fun seenKeepsLastThousand() {
        val f = PFix()
        for (i in 0 until 1001) f.purchases.track(testPurchase("t$i", "p", "tok$i", 1.0, "USD", false))
        val seen = (f.h.store.getJson("purchases/seen") as JsonValue.Arr).value
        assertEquals(1000, seen.size)
        assertFalse(seen.contains(s("t0")))
        assertTrue(seen.contains(s("t1000")))
        assertEquals("purchases/seen", Purchases.SEEN_KEY)
    }

    @Test
    fun retriedUntilAccepted() {
        val f = PFix()
        f.purchases.track(sub())
        assertEquals(1, f.subTruckRequests.size)
        f.h.http.respond(0, PFix.fail(500))
        f.h.sched.advance(7.0)
        assertEquals(1, f.subTruckRequests.size)
        f.h.sched.advance(1.0)
        assertEquals(2, f.subTruckRequests.size)
        f.h.http.respond(1, ms.magnus.sdk.core.HttpResult.Failure(HttpError.Transport("offline")))
        f.h.sched.advance(16.0)
        assertEquals(3, f.subTruckRequests.size)
        f.h.http.respond(2, http200)
        assertEquals(0, f.queueCount)
    }

    @Test
    fun permanentRejectionRemoved() {
        val f = PFix()
        f.purchases.track(sub())
        f.h.http.respond(0, PFix.fail(400))
        assertEquals(0, f.queueCount)
        f.h.sched.advance(60.0)
        assertEquals(1, f.subTruckRequests.size)
    }

    @Test
    fun startSendsLeftoversFromPreviousRun() {
        val f = PFix()
        f.purchases.track(sub()) // never answered: the process is "killed"
        assertEquals(1, f.subTruckRequests.size)
        val next = f.remake()
        next.start()
        assertEquals(2, f.subTruckRequests.size)
        val t = f.bodyOf(f.h.http.requests.last())!!["transaction"] as JsonValue.Obj
        assertEquals(s("GPA.2000001"), t["orderId"])
        assertEquals(s("pro.month"), t["productId"])
    }

    @Test
    fun invalidPurchasesIgnored() {
        val f = PFix()
        f.purchases.track(testPurchase("", "p", "", 1.0, "USD", true))
        f.purchases.track(testPurchase("1", "", "tok", 1.0, "USD", true))
        f.purchases.track(testPurchase("2", "p", "tok", Double.NaN, "USD", true))
        f.purchases.track(testPurchase("3", "p", "tok", Double.POSITIVE_INFINITY, "USD", true))
        assertTrue(f.h.http.requests.isEmpty())
        assertTrue(f.events.isEmpty())
        assertEquals(4, sink.warnings.size)
        // A rejected purchase is not marked as seen: a corrected retry goes through.
        f.purchases.track(testPurchase("2", "p", "tok", 1.0, "USD", true))
        assertEquals(1, f.subTruckRequests.size)
    }

    @Test
    fun failedEnqueueDoesNotMarkSeenOrLogEvents() {
        val f = PFix()
        f.dir.deleteRecursively()
        assertTrue(f.dir.createNewFile()) // a file where the queue directory should be
        f.purchases.track(sub())
        assertTrue(f.subTruckRequests.isEmpty())
        assertTrue(f.events.isEmpty())
        assertNull(f.h.store.getJson(Purchases.SEEN_KEY))

        // The queue works again; the same transaction delivered later is processed.
        assertTrue(f.dir.delete())
        f.remake().track(sub())
        assertEquals(1, f.subTruckRequests.size)
        assertEquals(2, f.events.size)
        assertEquals(JsonValue.Arr(listOf(s("GPA.2000001"))), f.h.store.getJson(Purchases.SEEN_KEY))
    }

    @Test
    fun itemIsQueuedBeforeIdIsMarkedSeen() {
        val f = PFix()
        var queueCountAtSeenWrite: Int? = null
        val spy = object : KeyValueStore {
            override fun data(key: String): ByteArray? = f.h.store.data(key)
            override fun set(data: ByteArray?, key: String) {
                if (key == Purchases.SEEN_KEY) queueCountAtSeenWrite = FileQueue(f.dir, 10_000).count
                f.h.store.set(data, key)
            }
        }
        f.make(store = spy).track(sub())
        assertEquals(1, queueCountAtSeenWrite)
    }

    // Android-specific hardening

    @Test
    fun unbuildableItemIsDroppedNotCrashing() {
        val f = PFix()
        assertTrue(FileQueue(f.dir, 10_000).enqueue("not json".toByteArray()))
        f.remake().start()
        assertTrue(f.subTruckRequests.isEmpty())
        assertEquals(0, f.queueCount)
    }

    @Test
    fun throwingEvTruckStoreDoesNotEscape() {
        val f = PFix()
        val boom = object : KeyValueStore {
            override fun data(key: String): ByteArray? = f.h.store.data(key)
            override fun set(data: ByteArray?, key: String) {
                throw IllegalStateException("disk")
            }
        }
        f.make(store = boom).track(sub()) // must not throw
        assertNotNull(sink.warnings.firstOrNull { it.contains("trackPurchase") })
    }

    /** A store that cannot remember the transaction must not cost the EvTruck events or the immediate send. */
    @Test
    fun failingSeenWriteKeepsEventsAndKick() {
        val f = PFix()
        val boom = object : KeyValueStore {
            override fun data(key: String): ByteArray? = f.h.store.data(key)
            override fun set(data: ByteArray?, key: String) {
                if (key == Purchases.SEEN_KEY) throw IllegalStateException("disk")
                f.h.store.set(data, key)
            }
        }
        f.make(store = boom).track(sub())
        assertEquals(listOf("ecommerce_purchase", "subscription_success"), f.events.map { it.name })
        assertEquals("sent at once, not at the next tick", 1, f.subTruckRequests.size)
        assertEquals(1, sink.warnings.count { it.contains("trackPurchase") })
    }

    /**
     * `evtruck.track` throws (here: its local event counters cannot be written, after the event is queued). The second
     * event and the immediate send still happen, and the call does not throw.
     */
    @Test
    fun throwingEvTruckTrackKeepsTheSecondEventAndKick() {
        val f = PFix()
        val boom = object : KeyValueStore {
            override fun data(key: String): ByteArray? = f.h.store.data(key)
            override fun set(data: ByteArray?, key: String) {
                if (key == "user_props/counters") throw IllegalStateException("disk")
                f.h.store.set(data, key)
            }
        }
        val ev = EvTruck(
            "TOKEN", f.h.store, f.h.queue, f.h.http, f.h.sched, f.h.identity, f.h.device, LocalUserProps(boom), 42, 0,
        )
        Purchases("TOKEN", f.h.store, FileQueue(f.dir, 10_000), f.h.http, f.h.sched, f.h.identity, f.h.device, ev)
            .track(sub()) // must not throw
        assertEquals(listOf("ecommerce_purchase", "subscription_success"), f.events.map { it.name })
        assertEquals("sent at once, not at the next tick", 1, f.subTruckRequests.size)
        assertEquals(2, sink.warnings.count { it.contains("not tracked") })
    }

    @Test
    fun logsNeverContainTheTokenOrReceipt() {
        val f = PFix()
        val p = testPurchase("", "p", "SECRET-TOKEN", Double.NaN, "USD", true, "US", "SECRET-JSON")
        f.purchases.track(p)
        f.purchases.track(testPurchase("", "p", "SECRET-TOKEN", 1.0, "USD", true, "US", "SECRET-JSON"))
        f.purchases.track(testPurchase("", "p", "SECRET-TOKEN", 1.0, "USD", true, "US", "SECRET-JSON"))
        val all = sink.warnings + sink.debugs + listOf(p.toString())
        assertTrue(all.none { it.contains("SECRET") })
    }
}
