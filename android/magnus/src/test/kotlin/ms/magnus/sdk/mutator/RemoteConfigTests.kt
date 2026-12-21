package ms.magnus.sdk.mutator

import java.io.File
import ms.magnus.sdk.AppliedExperiment
import ms.magnus.sdk.ConfigMeta
import ms.magnus.sdk.MagnusConfig
import ms.magnus.sdk.RemoteConfigOptions
import ms.magnus.sdk.core.Cancellable
import ms.magnus.sdk.core.FileQueue
import ms.magnus.sdk.core.HttpError
import ms.magnus.sdk.core.HttpResult
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.Log
import ms.magnus.sdk.core.Scheduler
import ms.magnus.sdk.core.getJson
import ms.magnus.sdk.core.putJson
import ms.magnus.sdk.support.CapturingLogSink
import ms.magnus.sdk.support.Harness
import ms.magnus.sdk.support.ManualScheduler
import ms.magnus.sdk.support.SequenceRandom
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.harness
import ms.magnus.sdk.support.http200
import ms.magnus.sdk.support.json
import ms.magnus.sdk.support.tempDir
import ms.magnus.sdk.support.testRemoteConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// region Fixtures

/** A Mutator response: one `color` parameter, a country (null leaves the key out) and experiments. */
private fun config(
    color: String = "red",
    country: JsonValue? = JsonValue.Str("DE"),
    experiments: List<String> = emptyList(),
): JsonValue {
    val o = LinkedHashMap<String, JsonValue>()
    o["experiments"] = JsonValue.Arr(experiments.map { json(it) })
    o["remote_config"] = json("""{"conditions":[],"parameters":[{"key":"color","value":"$color","conditions":[]}]}""")
    if (country != null) o["country"] = country
    return JsonValue.Obj(o)
}

/**
 * Running experiment 10 for everyone: variant 101 (color green) or 102 (color yellow), 50 % each.
 * With randoms [0.1, 0.5]: variant 101, then 0.5 < percentage/100 decides enrolment.
 */
private fun exp10(percentage: Int = 100): String =
    """{"id":10,"status":"running","percentage":$percentage,"new_users_only":false,"segments":[],"performed_events":[],
       "variants":[{"id":101,"percentage":50,"parameters":[{"key":"color","value":"green"}]},
                   {"id":102,"percentage":50,"parameters":[{"key":"color","value":"yellow"}]}]}"""

/** Running new-users-only experiment 13 with one variant 131 (size L). */
private const val EXP13_NEW_USERS =
    """{"id":13,"status":"running","percentage":100,"new_users_only":true,
       "variants":[{"id":131,"percentage":100,"parameters":[{"key":"size","value":"L"}]}]}"""

private const val CONFIG_PATH = "/api/v2.0/config"
private const val VARIANT_PATH = "/api/v2.0/experiment-variant"

private val DEFAULT_OPTIONS = testRemoteConfig(mapOf("color" to "blue", "size" to "M"))

/** RemoteConfig wired to the EvTruck harness fakes (store, FakeHTTP, ManualScheduler, device, identity, user props). */
private class RC(
    private val options: RemoteConfigOptions? = DEFAULT_OPTIONS,
    private val attributionTimeoutMs: Long = 0,
    random: List<Double> = emptyList(),
    private val token: String = "TOKEN",
    scheduler: ((ManualScheduler) -> Scheduler)? = null,
    private val rcStore: ((ms.magnus.sdk.core.KeyValueStore) -> ms.magnus.sdk.core.KeyValueStore)? = null,
    private val normalize: (Map<String, JsonValue>, Map<String, JsonValue>) -> Map<String, JsonValue> = Normalize::run,
) {
    val h: Harness = harness()
    val random = SequenceRandom(random)

    /** The scheduler RemoteConfig reads (default: the harness's `ManualScheduler`). */
    private val scheduler: Scheduler = scheduler?.invoke(h.sched) ?: h.sched
    val variantDir = File(tempDir(), "variants")
    var rc: RemoteConfig = make()
    val results = ArrayList<ConfigResult>()

    private fun make(): RemoteConfig {
        val r = RemoteConfig(
            token, options, attributionTimeoutMs, rcStore?.invoke(h.store) ?: h.store, FileQueue(variantDir, 1000),
            MutatorApi(token, h.http), h.http, scheduler, h.identity, h.device, h.userProps, h.ev, this.random,
            normalize,
        )
        r.onReady { results.add(it) }
        return r
    }

    /** A new process on the same storage (the fakes' HTTP log continues). */
    fun restart() {
        h.sched.dropPending() // the old process is gone, with its timers
        results.clear()
        rc = make()
    }

    val configRequests: List<Int> get() = h.http.indices(CONFIG_PATH)
    val variantRequests: List<Int> get() = h.http.indices(VARIANT_PATH)
    val variantBodies: List<JsonValue> get() = h.http.bodies(VARIANT_PATH)
    fun query(index: Int): String? = java.net.URI(h.http.requests[index].url).rawQuery

    fun respond(index: Int, response: JsonValue) {
        h.http.respond(index, HttpResult.Success(response.toJson().toByteArray(Charsets.UTF_8)))
    }

    /** Writes the cache as `RemoteConfig` stores it, fetched [age] seconds ago (negative: in the future). */
    fun seedCache(response: JsonValue, age: Double, token: String = "TOKEN") {
        h.store.putJson(
            JsonValue.Obj(linkedMapOf("token_hash" to JsonValue.Str(RemoteConfig.tokenHash(token)), "response" to response)),
            RemoteConfig.CACHE_KEY,
        )
        h.store.putJson(JsonValue.Number(h.sched.time - age * 1000), RemoteConfig.FETCH_TIME_KEY)
    }

    val cachedResponse: JsonValue?
        get() = h.store.getJson(RemoteConfig.CACHE_KEY)["response"]

    val savedVariants: JsonValue? get() = h.store.getJson(RemoteConfig.VARIANTS_KEY)

    val fetchTime: Double? get() = (h.store.getJson(RemoteConfig.FETCH_TIME_KEY) as? JsonValue.Number)?.value

    /** Items on disk in the variant queue, read through a fresh `FileQueue` (as after a restart). */
    val queuedVariantItems: List<JsonValue>
        get() = FileQueue(variantDir, 1000).peek(Int.MAX_VALUE, Int.MAX_VALUE)
            .mapNotNull { JsonValue.parse(String(it.data, Charsets.UTF_8)) }

    val single: ConfigResult?
        get() {
            assertEquals("onReady must fire exactly once", 1, results.size)
            return results.firstOrNull()
        }
}

private fun experiments(r: ConfigResult?): List<AppliedExperiment> = r?.meta?.experiments ?: emptyList()

private fun ConfigResult?.color(): String? = this?.config?.getString("color")

/**
 * A clock that moves 1 ms forward after every `now()` read (timers run on the wrapped `ManualScheduler`):
 * two freshness reads of one decision can then disagree at the ttl boundary.
 */
private class TickingScheduler(private val base: ManualScheduler) : Scheduler {
    override fun now(): Double {
        val t = base.time
        base.time += 1
        return t
    }

    override fun after(seconds: Double, work: () -> Unit): Cancellable = base.after(seconds, work)
}

// endregion

class RemoteConfigTests {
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

    /** Anything that throws after `Activation.run` must still end in `ready` with the defaults. */
    @Test
    fun failedSaveStillDeliversTheActivatedConfig() {
        val t = RC(rcStore = { inner ->
            object : ms.magnus.sdk.core.KeyValueStore {
                override fun data(key: String): ByteArray? = inner.data(key)
                override fun set(data: ByteArray?, key: String) {
                    if (key == RemoteConfig.VARIANTS_KEY) throw IllegalStateException("disk")
                    inner.set(data, key)
                }
            }
        })
        t.seedCache(config(color = "cached"), 10.0)
        t.rc.start()
        t.rc.sessionBegan()
        // The result was built before the side effect failed, so the app gets it, not the defaults.
        assertEquals(ConfigMeta.Source.CACHE, t.single?.meta?.source)
        assertEquals("cached", t.single.color())
        assertTrue(sink.warnings.any { it.contains("saving or reporting the variants failed") })
    }

    @Test
    fun normalizationFailureSavesAndQueuesNothing() {
        val t = RC(random = listOf(0.1, 0.5), normalize = { _, _ -> throw IllegalStateException("normalize") })
        t.seedCache(config(experiments = listOf(exp10())), 10.0)
        t.rc.start()
        t.rc.sessionBegan()
        assertEquals("the app sees the defaults", ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
        assertEquals("blue", t.single.color())
        assertNull("no variant saved", t.savedVariants)
        assertEquals("no variant queued or sent", emptyList<Int>(), t.variantRequests)
        assertEquals("nothing in the variant queue", 0, FileQueue(t.variantDir, 1000).count)
        assertNull(t.h.queuedProps["__geo_country__"])
        assertTrue(sink.warnings.any { it.contains("activation failed") })
    }

    @Test
    fun freshCacheActivatesAtSessionWithoutNetwork() {
        val t = RC()
        t.seedCache(config(color = "cached"), 10.0)
        t.rc.start()
        t.h.sched.advance(30.0)
        assertTrue("no activation before the session", t.results.isEmpty())
        t.rc.sessionBegan()
        assertEquals(ConfigMeta.Source.CACHE, t.single?.meta?.source)
        assertEquals("cached", t.single.color())
        assertTrue(t.h.http.requests.isEmpty())
    }

    @Test
    fun networkWithinTimeout() {
        val t = RC()
        t.rc.start()
        assertEquals("the request starts at start(), before the session", listOf(0), t.configRequests)
        t.h.sched.advance(1.0)
        t.rc.sessionBegan()
        assertTrue(t.results.isEmpty())
        t.h.sched.advance(1.0)
        val respondedAt = t.h.sched.time
        t.respond(0, config(color = "net"))
        assertEquals(ConfigMeta.Source.NETWORK, t.single?.meta?.source)
        assertEquals("net", t.single.color())
        assertEquals("a key missing in the config keeps its default", "M", t.single?.config?.getString("size"))
        t.h.sched.advance(10.0)
        assertEquals(1, t.results.size)
        assertEquals(config(color = "net")["remote_config"], t.cachedResponse["remote_config"])
        assertEquals(respondedAt, t.fetchTime)
        assertEquals(RemoteConfig.REQUEST_TIMEOUT_MS, t.h.http.requests[0].timeoutMs)
    }

    /**
     * A response that came before the session is activated at the session, even when it came later than the timeout
     * after its sending.
     */
    @Test
    fun responseBeforeSessionIsActivatedAtSession() {
        val t = RC()
        t.rc.start()
        t.h.sched.advance(4.0)
        t.respond(0, config(color = "early"))
        t.h.sched.advance(10.0)
        assertTrue("activation waits for the session", t.results.isEmpty())
        t.rc.sessionBegan()
        assertEquals(ConfigMeta.Source.NETWORK, t.single?.meta?.source)
        assertEquals("early", t.single.color())
        assertEquals(1, t.h.http.requests.size)
    }

    /**
     * A response of this process is subject to the ttl at the session like any cache. Received at
     * a background launch, then 5 h of suspension (ttl 1 h): the first foreground sends a new request and waits
     * the timeout for it; without an answer the old response is the stale cache.
     */
    @Test
    fun oldPreSessionResponseIsRefetchedAtSession() {
        val t = RC()
        t.rc.start()
        t.respond(0, config(color = "early"))
        t.h.sched.advance(5 * 3600.0) // process suspended for 5 h, ttl is 1 h
        t.rc.sessionBegan()
        assertEquals("a new request at the session", listOf(0, 1), t.configRequests)
        assertTrue("the session waits for it", t.results.isEmpty())
        t.h.sched.advance(1.0)
        t.respond(1, config(color = "net"))
        assertEquals(ConfigMeta.Source.NETWORK, t.single?.meta?.source)
        assertEquals("net", t.single.color())

        val u = RC()
        u.rc.start()
        u.respond(0, config(color = "early"))
        u.h.sched.advance(5 * 3600.0)
        u.rc.sessionBegan()
        assertEquals(listOf(0, 1), u.configRequests)
        u.h.sched.advance(2.9)
        assertTrue(u.results.isEmpty())
        u.h.sched.advance(0.1)
        assertEquals("the deadline: the old response is the stale cache", ConfigMeta.Source.CACHE, u.single?.meta?.source)
        assertEquals("early", u.single.color())
        u.respond(1, config(color = "late"))
        assertEquals("a late answer only caches", 1, u.results.size)
        assertEquals(config(color = "late")["remote_config"], u.cachedResponse["remote_config"])
    }

    /**
     * A response of this process younger than the ttl at the session is activated as `NETWORK` without a request;
     * one exactly the ttl old is stale.
     */
    @Test
    fun preSessionResponseTtlBoundary() {
        val fresh = RC()
        fresh.rc.start()
        fresh.respond(0, config(color = "early"))
        fresh.h.sched.advance(3599.0)
        fresh.rc.sessionBegan()
        assertEquals(ConfigMeta.Source.NETWORK, fresh.single?.meta?.source)
        assertEquals("early", fresh.single.color())
        assertEquals(1, fresh.h.http.requests.size)

        val stale = RC()
        stale.rc.start()
        stale.respond(0, config(color = "early"))
        stale.h.sched.advance(3600.0)
        stale.rc.sessionBegan()
        assertEquals(listOf(0, 1), stale.configRequests)
        assertTrue(stale.results.isEmpty())
        stale.respond(1, config(color = "net"))
        assertEquals(ConfigMeta.Source.NETWORK, stale.single?.meta?.source)
        assertEquals("net", stale.single.color())
    }

    @Test
    fun timeoutWithStaleCache() {
        val t = RC()
        t.seedCache(config(color = "old"), 7200.0)
        t.rc.start()
        t.rc.sessionBegan()
        assertEquals(listOf(0), t.configRequests)
        t.h.sched.advance(2.9)
        assertTrue(t.results.isEmpty())
        t.h.sched.advance(0.1)
        assertEquals(ConfigMeta.Source.CACHE, t.single?.meta?.source)
        assertEquals("old", t.single.color())
    }

    @Test
    fun timeoutWithoutCacheGivesDefaultsAndNoExperiments() {
        val t = RC()
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(3.0)
        assertEquals(ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
        assertEquals(emptyList<AppliedExperiment>(), experiments(t.single))
        assertEquals("blue", t.single.color())
        assertNull("no activation, no variants", t.savedVariants)
        // The late response carries an experiment: still no assignment in this process.
        t.respond(0, config(experiments = listOf(exp10())))
        assertEquals(1, t.results.size)
        assertNull(t.savedVariants)
        assertEquals(emptyList<Int>(), t.variantRequests)
    }

    @Test
    fun fetchFailureFallsBackAtOnce() {
        val stale = RC()
        stale.seedCache(config(color = "old"), 7200.0)
        stale.rc.start()
        stale.rc.sessionBegan()
        stale.h.sched.advance(0.5)
        stale.h.http.respond(0, HttpResult.Failure(HttpError.Status(500)))
        assertEquals("a failed request does not wait for the timeout", ConfigMeta.Source.CACHE, stale.single?.meta?.source)
        assertEquals("old", stale.single.color())

        // A failure before the session is not final: the session requests again, see
        // `failureBeforeSessionIsRetriedAtSession`.
        val none = RC()
        none.rc.start()
        none.rc.sessionBegan()
        none.h.http.respond(0, HttpResult.Failure(HttpError.Transport("offline")))
        assertEquals(ConfigMeta.Source.DEFAULTS, none.single?.meta?.source)
        assertEquals(listOf(0), none.configRequests)
    }

    /** A background launch whose request failed; the user opens the app an hour later. */
    @Test
    fun failureBeforeSessionIsRetriedAtSession() {
        val t = RC()
        t.seedCache(config(color = "old"), 7200.0)
        t.rc.start()
        t.h.http.respond(0, HttpResult.Failure(HttpError.Transport("offline")))
        t.h.sched.advance(3600.0)
        assertTrue("activation waits for the session", t.results.isEmpty())
        t.rc.sessionBegan()
        assertEquals("a new request at the session", listOf(0, 1), t.configRequests)
        assertTrue(t.results.isEmpty())
        t.h.sched.advance(2.0)
        t.respond(1, config(color = "net"))
        assertEquals(ConfigMeta.Source.NETWORK, t.single?.meta?.source)
        assertEquals("net", t.single.color())

        // The new request gets a fresh timeout from the session; then the stale cache, a later answer only caches.
        val u = RC()
        u.seedCache(config(color = "old"), 7200.0)
        u.rc.start()
        u.h.http.respond(0, HttpResult.Failure(HttpError.Status(503)))
        u.h.sched.advance(3600.0)
        u.rc.sessionBegan()
        u.h.sched.advance(2.9)
        assertTrue(u.results.isEmpty())
        u.h.sched.advance(0.1)
        assertEquals(ConfigMeta.Source.CACHE, u.single?.meta?.source)
        assertEquals("old", u.single.color())
        u.respond(1, config(color = "late"))
        assertEquals(1, u.results.size)
        assertEquals(config(color = "late")["remote_config"], u.cachedResponse["remote_config"])
    }

    /**
     * A request still in flight from `start()` is not abandoned at the session, even if it was sent more than
     * the timeout ago: the session waits a fresh timeout.
     */
    @Test
    fun requestInFlightAtSessionGetsAFreshDeadline() {
        val t = RC()
        t.rc.start()
        t.h.sched.advance(5.0)
        t.rc.sessionBegan()
        assertTrue(t.results.isEmpty())
        t.h.sched.advance(2.9)
        assertTrue(t.results.isEmpty())
        t.respond(0, config(color = "slow"))
        assertEquals(ConfigMeta.Source.NETWORK, t.single?.meta?.source)
        assertEquals("no second request while one is in flight", 1, t.h.http.requests.size)

        val u = RC()
        u.seedCache(config(color = "old"), 7200.0)
        u.rc.start()
        u.h.sched.advance(5.0)
        u.rc.sessionBegan()
        u.h.sched.advance(2.9)
        assertTrue(u.results.isEmpty())
        u.h.sched.advance(0.1)
        assertEquals(ConfigMeta.Source.CACHE, u.single?.meta?.source)
        u.respond(0, config(color = "late"))
        assertEquals("after the deadline: cache only", 1, u.results.size)
        assertEquals(1, u.h.http.requests.size)
    }

    /** After the fallback the startup request is still in flight; a foreground does not start a second one. */
    @Test
    fun foregroundWhileStartupRequestStillInFlightAfterFallback() {
        val t = RC()
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(3.0)
        assertEquals(ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
        t.h.sched.advance(3600.0)
        t.rc.foregrounded()
        assertEquals("one request at a time", 1, t.h.http.requests.size)
        t.respond(0, config(color = "late"))
        assertEquals(1, t.results.size)
        t.rc.foregrounded()
        assertEquals("the late answer made the cache fresh", 1, t.h.http.requests.size)
        t.h.sched.advance(3600.0)
        t.rc.foregrounded()
        assertEquals(listOf(0, 1), t.configRequests)
    }

    @Test
    fun lateResponseOnlyCached() {
        val t = RC()
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(5.0)
        assertEquals(ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
        val lateAt = t.h.sched.time
        t.respond(0, config(color = "late"))
        assertEquals("no second activation", 1, t.results.size)
        assertEquals(config(color = "late")["remote_config"], t.cachedResponse["remote_config"])
        assertEquals(lateAt, t.fetchTime)

        // The next process starts from that cache without a request.
        t.h.sched.advance(10.0)
        t.restart()
        t.rc.start()
        t.rc.sessionBegan()
        assertEquals(ConfigMeta.Source.CACHE, t.single?.meta?.source)
        assertEquals("late", t.single.color())
        assertEquals(1, t.h.http.requests.size)
    }

    @Test
    fun waitsForAttributionOnFirstLaunch() {
        val t = RC(attributionTimeoutMs = 5000)
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(3.0)
        assertTrue("the request waits for setAttribution", t.h.http.requests.isEmpty())
        t.h.identity.attribution = Attribution("fb", "7")
        t.rc.attributionChanged()
        assertEquals(listOf(0), t.configRequests)
        assertEquals("with=experiments_stratification_suggestion,country&country&source=fb&campaign_id=7", t.query(0))
        // The timeout counts from the request (t = 3 s), not from start.
        t.h.sched.advance(2.9)
        assertTrue(t.results.isEmpty())
        t.h.sched.advance(0.1)
        assertEquals(ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
        t.h.sched.advance(10.0)
        assertEquals("the attribution timer does not send a second request", 1, t.h.http.requests.size)
    }

    @Test
    fun attributionWaitEndsAtTimeout() {
        val t = RC(attributionTimeoutMs = 5000)
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(4.9)
        assertTrue(t.h.http.requests.isEmpty())
        t.h.sched.advance(0.1)
        assertEquals(listOf(0), t.configRequests)
        assertEquals("with=experiments_stratification,country&country&source&campaign_id", t.query(0))
        t.h.sched.advance(2.9)
        assertTrue(t.results.isEmpty())
        t.h.sched.advance(0.1)
        assertEquals("worst case: attributionTimeout + timeout", ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
        // Attribution arriving later is stored and used by the next request only.
        t.h.identity.attribution = Attribution("fb", null)
        t.rc.attributionChanged()
        assertEquals(1, t.h.http.requests.size)
    }

    /** The attribution wait happens at most once per install, even if `setAttribution` is never called. */
    @Test
    fun attributionWaitOncePerInstall() {
        val t = RC(attributionTimeoutMs = 5000)
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(5.0)
        assertEquals(listOf(0), t.configRequests)
        assertEquals(JsonValue.Bool(true), t.h.store.getJson(RemoteConfig.ATTRIBUTION_WAIT_DONE_KEY))
        t.h.http.respond(0, HttpResult.Failure(HttpError.Transport("offline")))

        // Next process: still no attribution, no cache, but no wait.
        t.restart()
        t.rc.start()
        assertEquals(listOf(0, 1), t.configRequests)

        // The wait ended by an attribution counts too; and the fresh-at-start, stale-at-session path does not wait.
        val u = RC(attributionTimeoutMs = 5000)
        u.rc.start()
        u.h.identity.attribution = Attribution(null, null)
        u.rc.attributionChanged()
        assertEquals(JsonValue.Bool(true), u.h.store.getJson(RemoteConfig.ATTRIBUTION_WAIT_DONE_KEY))
        u.h.identity.attribution = null
        u.seedCache(config(), 3590.0)
        u.restart()
        u.rc.start()
        assertEquals(listOf(0), u.configRequests)
        u.h.sched.advance(20.0)
        u.rc.sessionBegan()
        assertEquals("requested at the session without waiting", listOf(0, 1), u.configRequests)
    }

    /** A process killed during the wait has not finished it: the next one waits again. */
    @Test
    fun attributionWaitInterruptedWaitsAgain() {
        val t = RC(attributionTimeoutMs = 5000)
        t.rc.start()
        t.h.sched.advance(2.0)
        assertNull(t.h.store.data(RemoteConfig.ATTRIBUTION_WAIT_DONE_KEY))
        t.restart()
        t.rc.start()
        assertTrue(t.h.http.requests.isEmpty())
        t.h.sched.advance(5.0)
        assertEquals(listOf(0), t.configRequests)
    }

    /** The attribution that ends the wait is in the request, the activation and the POST. */
    @Test
    fun attributionWaitThenResponseActivatesWithThatSource() {
        val t = RC(attributionTimeoutMs = 5000, random = listOf(0.1, 0.5))
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(1.0)
        t.h.identity.attribution = Attribution("fb", "7")
        t.rc.attributionChanged()
        assertEquals("with=experiments_stratification_suggestion,country&country&source=fb&campaign_id=7", t.query(0))
        t.h.sched.advance(1.0)
        t.respond(0, config(experiments = listOf(exp10())))
        assertEquals(ConfigMeta.Source.NETWORK, t.single?.meta?.source)
        assertEquals(listOf(AppliedExperiment(10, 101)), experiments(t.single))
        assertEquals(JsonValue.Str("fb"), t.variantBodies.first()["source"])
        assertEquals(JsonValue.Str("7"), t.variantBodies.first()["campaign_id"])
    }

    /**
     * Activation reads the attribution at activation time (RN module state), even when `setAttribution`
     * landed while the request was in flight; the POST carries the same params. Stratification rows exist only
     * for `tt`, where variant 102 is lacking: `fb` would fall back to the random choice (variant 101).
     */
    @Test
    fun activationUsesAttributionAtActivationTime() {
        val t = RC(random = listOf(0.1, 0.5))
        t.h.identity.attribution = Attribution("fb", null)
        t.rc.start()
        t.rc.sessionBegan()
        assertEquals("with=experiments_stratification_suggestion,country&country&source=fb&campaign_id", t.query(0))
        t.h.identity.attribution = Attribution("tt", null)
        t.rc.attributionChanged()
        val base = (config(experiments = listOf(exp10())) as JsonValue.Obj).value
        val response = JsonValue.Obj(
            base + ("experiments_stratification" to json(
                """[{"experiment_id":10,"stratification":[
                     {"variant_id":101,"count":10,"country":"DE","source":"tt","campaign_id":null},
                     {"variant_id":102,"count":0,"country":"DE","source":"tt","campaign_id":null}]}]""",
            )),
        )
        t.respond(0, response)
        assertEquals(listOf(AppliedExperiment(10, 102)), experiments(t.single))
        assertEquals("yellow", t.single.color())
        assertEquals(JsonValue.Str("tt"), t.variantBodies.first()["source"])
        assertEquals(json("""[{"experiment_id":10,"variant_id":102}]"""), t.variantBodies.first()["variants"])
    }

    @Test
    fun organicAttributionEndsWait() {
        val t = RC(attributionTimeoutMs = 5000)
        t.rc.start()
        t.h.sched.advance(1.0)
        t.h.identity.attribution = Attribution(null, null)
        t.rc.attributionChanged()
        assertEquals(listOf(0), t.configRequests)
        assertEquals("with=experiments_stratification,country&country&source&campaign_id", t.query(0))
    }

    @Test
    fun attributionChangeThatClearsItKeepsWaiting() {
        val t = RC(attributionTimeoutMs = 5000)
        t.rc.start()
        t.rc.attributionChanged()
        assertTrue("nothing stored yet: keep waiting", t.h.http.requests.isEmpty())
    }

    @Test
    fun noWaitWhenAttributionStored() {
        val t = RC(attributionTimeoutMs = 5000)
        t.h.identity.attribution = Attribution("fb", "7")
        t.rc.start()
        assertEquals(listOf(0), t.configRequests)
        assertEquals("with=experiments_stratification_suggestion,country&country&source=fb&campaign_id=7", t.query(0))
    }

    @Test
    fun queryCountryComesFromTheCache() {
        val cases = listOf(
            JsonValue.Str("DE") to "with=experiments_stratification,country&country=DE&source&campaign_id",
            JsonValue.Null to "with=experiments_stratification,country&country&source&campaign_id",
            null to "with=experiments_stratification,country&source&campaign_id",
        )
        for ((country, expected) in cases) {
            val t = RC()
            t.seedCache(config(country = country), 7200.0)
            t.rc.start()
            assertEquals("cache country $country", expected, t.query(0))
        }
    }

    @Test
    fun futureFetchTimeIsStale() {
        val t = RC()
        t.seedCache(config(color = "future"), -60.0)
        t.rc.start()
        assertEquals(listOf(0), t.configRequests)
        t.rc.sessionBegan()
        t.h.sched.advance(3.0)
        assertEquals("still usable as a stale cache", ConfigMeta.Source.CACHE, t.single?.meta?.source)
    }

    @Test
    fun corruptCacheFallsBackToFetch() {
        for (garbage in listOf("garbage", """{"token_hash":"x"}""")) {
            val t = RC()
            t.h.store.set(garbage.toByteArray(), RemoteConfig.CACHE_KEY)
            t.h.store.putJson(JsonValue.Number(t.h.sched.time - 10_000), RemoteConfig.FETCH_TIME_KEY)
            t.rc.start()
            assertEquals(listOf(0), t.configRequests)
            t.rc.sessionBegan()
            t.h.sched.advance(3.0)
            assertEquals(ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
        }
        // A cached response without remote_config is no cache either.
        val t = RC()
        t.seedCache(JsonValue.Obj(mapOf("country" to JsonValue.Str("DE"))), 10.0)
        t.rc.start()
        assertEquals(listOf(0), t.configRequests)
    }

    @Test
    fun cacheOfAnotherTokenIgnored() {
        val t = RC()
        t.seedCache(config(color = "other"), 10.0, token = "OTHER")
        t.rc.start()
        assertEquals(listOf(0), t.configRequests)
        assertEquals(
            "its country is not used either",
            "with=experiments_stratification,country&country&source&campaign_id",
            t.query(0),
        )
        t.rc.sessionBegan()
        t.h.sched.advance(3.0)
        assertEquals(ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
        assertNotEquals(RemoteConfig.tokenHash("TOKEN"), RemoteConfig.tokenHash("OTHER"))
        assertEquals(RemoteConfig.tokenHash("TOKEN"), RemoteConfig.tokenHash("TOKEN"))
    }

    /** FNV-1a 64: the empty string is the offset basis; "a" is a published test vector. Same values as the Swift port. */
    @Test
    fun tokenHashIsFnv1a() {
        assertEquals("cbf29ce484222325", RemoteConfig.tokenHash(""))
        assertEquals("af63dc4c8601ec8c", RemoteConfig.tokenHash("a"))
        assertEquals(16, RemoteConfig.tokenHash("TOKEN").length)
    }

    @Test
    fun cacheFormatRoundTrip() {
        val t = RC(random = listOf(0.1, 0.5))
        t.rc.start()
        t.rc.sessionBegan()
        val response = config(color = "net", experiments = listOf(exp10()))
        t.respond(0, response)
        t.h.http.respond(1, http200)
        val stored = t.h.store.getJson(RemoteConfig.CACHE_KEY)
        assertEquals(JsonValue.Str(RemoteConfig.tokenHash("TOKEN")), stored["token_hash"])
        assertEquals(response, stored["response"])
        t.h.sched.advance(3599.0)
        t.restart()
        t.rc.start()
        t.rc.sessionBegan()
        assertEquals(ConfigMeta.Source.CACHE, t.single?.meta?.source)
        assertEquals("ids survive the cache", listOf(AppliedExperiment(10, 101)), experiments(t.single))
        assertEquals("green", t.single.color())
        assertEquals(2, t.h.http.requests.size)
    }

    @Test
    fun refreshOnForegroundOnlyCaches() {
        val t = RC()
        t.seedCache(config(color = "cached"), 10.0)
        t.rc.start()
        t.rc.sessionBegan()
        assertEquals(ConfigMeta.Source.CACHE, t.single?.meta?.source)
        t.rc.foregrounded()
        assertTrue("the cache is still fresh", t.h.http.requests.isEmpty())

        t.h.sched.advance(3600.0)
        t.rc.foregrounded()
        assertEquals(listOf(0), t.configRequests)
        t.rc.foregrounded()
        assertEquals("one request at a time", 1, t.h.http.requests.size)
        t.respond(0, config(color = "refreshed", experiments = listOf(exp10())))
        assertEquals("no second onReady", 1, t.results.size)
        assertEquals(config(color = "refreshed")["remote_config"], t.cachedResponse["remote_config"])
        assertEquals("no re-activation, so no assignment", json("{}"), t.savedVariants)
        t.rc.foregrounded()
        assertEquals("fresh again", 1, t.h.http.requests.size)
    }

    @Test
    fun foregroundRefreshAfterFailedRefresh() {
        val t = RC()
        t.rc.start()
        t.rc.sessionBegan()
        t.h.http.respond(0, HttpResult.Failure(HttpError.Status(503)))
        assertEquals(ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
        t.rc.foregrounded()
        assertEquals("no cache at all counts as older than ttl", listOf(0, 1), t.configRequests)
    }

    @Test
    fun newVariantsPostedDurablyAndSaved() {
        val t = RC(random = listOf(0.1, 0.5))
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments = listOf(exp10())))
        assertEquals(ConfigMeta.Source.NETWORK, t.single?.meta?.source)
        assertEquals(listOf(AppliedExperiment(10, 101)), experiments(t.single))
        assertEquals("green", t.single.color())
        assertEquals("saved as soon as assigned", json("""{"10":101}"""), t.savedVariants)
        assertEquals(2, t.random.consumed)

        assertEquals(listOf(1), t.variantRequests)
        val request = t.h.http.requests[1]
        assertEquals("POST", request.method)
        assertEquals("https://mutator.magnus.ms/api/v2.0/experiment-variant", request.url)
        assertEquals(
            json(
                """{"idfm":"${t.h.identity.idfm}","idfa":"","idfv":"IDFV","uid":null,
                   "variants":[{"experiment_id":10,"variant_id":101}],"source":null,"campaign_id":null,"country":"DE"}""",
            ),
            t.variantBodies.first(),
        )

        t.h.http.respond(1, HttpResult.Failure(HttpError.Status(500)))
        assertEquals("kept on disk until the server accepts it", 1, t.queuedVariantItems.size)
        t.h.sched.advance(7.9)
        assertEquals(listOf(1), t.variantRequests)
        t.h.sched.advance(0.1)
        assertEquals("retried after the backoff", listOf(1, 2), t.variantRequests)
        t.h.http.respond(2, http200)
        assertEquals(0, t.queuedVariantItems.size)
        assertEquals(json("""{"10":101}"""), t.savedVariants)
    }

    @Test
    fun variantPostFreezesStratParamsAndReadsIdsAtSendTime() {
        val t = RC(random = listOf(0.1, 0.5))
        t.h.identity.attribution = Attribution("fb", "7")
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments = listOf(exp10())))
        t.h.http.respond(1, HttpResult.Failure(HttpError.Transport("offline")))

        t.h.identity.attribution = Attribution("tt", null)
        t.h.identity.uid = "U1"
        t.h.device.idfaValue = "IDFA-1"
        t.h.sched.advance(8.0)
        assertEquals(
            json(
                """{"idfm":"${t.h.identity.idfm}","idfa":"IDFA-1","idfv":"IDFV","uid":"U1",
                   "variants":[{"experiment_id":10,"variant_id":101}],"source":"fb","campaign_id":"7","country":"DE"}""",
            ),
            t.variantBodies.last(),
        )
        assertEquals(
            listOf(json("""{"variants":[{"experiment_id":10,"variant_id":101}],"source":"fb","campaign_id":"7","country":"DE"}""")),
            t.queuedVariantItems,
        )
    }

    @Test
    fun variantPostDroppedOn4xxKeptOn429() {
        val t = RC(random = listOf(0.1, 0.5))
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments = listOf(exp10())))
        t.h.http.respond(1, HttpResult.Failure(HttpError.Status(429)))
        assertEquals(1, t.queuedVariantItems.size)
        t.h.sched.advance(8.0)
        assertEquals(listOf(1, 2), t.variantRequests)
        t.h.http.respond(2, HttpResult.Failure(HttpError.Status(400)))
        assertEquals("rejected for good: dropped", 0, t.queuedVariantItems.size)
        assertEquals("the user keeps the variant", json("""{"10":101}"""), t.savedVariants)
        t.h.sched.advance(60.0)
        assertEquals(listOf(1, 2), t.variantRequests)
    }

    @Test
    fun undefinedCountryLeftOutOfVariantPost() {
        val t = RC(random = listOf(0.1, 0.5))
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(country = null, experiments = listOf(exp10())))
        assertEquals(listOf(1), t.variantRequests)
        assertNull(t.variantBodies.first()["country"])
        assertEquals(JsonValue.Null, t.variantBodies.first()["source"])
    }

    @Test
    fun variantQueueLeftoversSentAtStart() {
        val t = RC()
        FileQueue(t.variantDir, 1000).enqueue(
            """{"variants":[{"experiment_id":10,"variant_id":101}],"source":null,"campaign_id":null}""".toByteArray(),
        )
        t.seedCache(config(), 10.0)
        t.restart() // the item was left by an earlier process
        t.rc.start()
        assertEquals(listOf(0), t.variantRequests)
        assertEquals(json("""[{"experiment_id":10,"variant_id":101}]"""), t.variantBodies.first()["variants"])
        t.h.http.respond(0, http200)
        assertEquals(0, t.queuedVariantItems.size)

        // An unreadable item is dropped instead of blocking the queue.
        FileQueue(t.variantDir, 1000).enqueue("junk".toByteArray())
        t.restart()
        t.rc.start()
        assertEquals("nothing sent for it", listOf(0), t.variantRequests)
        assertEquals(0, t.queuedVariantItems.size)
    }

    @Test
    fun skippedVariantSavedNotPosted() {
        val t = RC(random = listOf(0.1, 0.5))
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments = listOf(exp10(percentage = 10))))
        assertEquals(json("""{"10":"skipped"}"""), t.savedVariants)
        assertEquals(emptyList<AppliedExperiment>(), experiments(t.single))
        assertEquals("red", t.single.color())
        assertEquals(emptyList<Int>(), t.variantRequests)
    }

    @Test
    fun firstLaunchIsWhenNoVariantsAreSaved() {
        val t = RC(random = listOf(0.1, 0.9))
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments = listOf(EXP13_NEW_USERS)))
        assertEquals(listOf(AppliedExperiment(13, 131)), experiments(t.single))

        // A later process: an empty saved map is not a first launch either.
        val u = RC()
        u.h.store.set("{}".toByteArray(), RemoteConfig.VARIANTS_KEY)
        u.seedCache(config(experiments = listOf(EXP13_NEW_USERS)), 10.0)
        u.rc.start()
        u.rc.sessionBegan()
        assertEquals("new-users-only experiments do not enroll", emptyList<AppliedExperiment>(), experiments(u.single))
        assertEquals(0, u.random.consumed)
    }

    /** One bad saved entry is dropped, the rest are kept, and the user is not treated as new. */
    @Test
    fun savedVariantsDecodedEntryByEntry() {
        val t = RC()
        t.h.store.set("""{"10":101,"11":"bogus","12":1.5,"x":3,"14":true}""".toByteArray(), RemoteConfig.VARIANTS_KEY)
        t.seedCache(config(experiments = listOf(exp10(), EXP13_NEW_USERS)), 10.0)
        t.rc.start()
        t.rc.sessionBegan()
        assertEquals(listOf(AppliedExperiment(10, 101)), experiments(t.single))
        assertEquals("green", t.single.color())
        assertEquals("no re-enrolment", 0, t.random.consumed)
        assertEquals(json("""{"10":101}"""), t.savedVariants)
        assertEquals("a saved variant is not posted again", emptyList<Int>(), t.variantRequests)

        // An unreadable map is not a first launch either.
        val u = RC()
        u.h.store.set("garbage".toByteArray(), RemoteConfig.VARIANTS_KEY)
        u.seedCache(config(experiments = listOf(EXP13_NEW_USERS)), 10.0)
        u.rc.start()
        u.rc.sessionBegan()
        assertEquals(emptyList<AppliedExperiment>(), experiments(u.single))
        assertEquals(0, u.random.consumed)
    }

    @Test
    fun geoCountryUserProperty() {
        val cases: List<Pair<JsonValue?, String?>> = listOf(
            JsonValue.Str("DE") to "DE", JsonValue.Str("ZZ") to null, JsonValue.Str("XX") to null,
            JsonValue.Str("T1") to null, JsonValue.Str("") to null, JsonValue.Null to null, null to null,
            JsonValue.Number(1.0) to null,
        )
        for ((country, expected) in cases) {
            val t = RC()
            t.seedCache(config(country = country), 10.0)
            t.rc.start()
            assertNull("written at activation, not before", t.h.queuedProps["__geo_country__"])
            t.rc.sessionBegan()
            assertEquals("country $country", expected, (t.h.queuedProps["__geo_country__"] as? JsonValue.Str)?.value)
        }
    }

    private val brokenExperiment =
        """{"id":10,"status":"running","percentage":100,
           "variants":[{"id":101,"parameters":[{"key":"color","value":"{bad","merge_value":true}]}]}"""

    @Test
    fun activationErrorGivesDefaults() {
        val t = RC()
        t.h.store.set("""{"10":101}""".toByteArray(), RemoteConfig.VARIANTS_KEY)
        t.seedCache(config(experiments = listOf(brokenExperiment)), 10.0)
        t.rc.start()
        t.rc.sessionBegan()
        assertEquals(ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
        assertEquals(emptyList<AppliedExperiment>(), experiments(t.single))
        assertEquals("blue", t.single.color())
        assertEquals("saved variants untouched", json("""{"10":101}"""), t.savedVariants)
        assertEquals(emptyList<Int>(), t.variantRequests)
        assertNull(t.h.queuedProps["__geo_country__"])
        assertTrue("one warning, nothing thrown", sink.warnings.any { it.contains("activation failed") })
    }

    @Test
    fun networkActivationErrorGivesDefaultsNotCache() {
        val t = RC()
        t.h.store.set("""{"10":101}""".toByteArray(), RemoteConfig.VARIANTS_KEY)
        t.seedCache(config(color = "old"), 7200.0)
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments = listOf(brokenExperiment)))
        assertEquals("never activate twice", ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
    }

    @Test
    fun noRemoteConfigOptionGivesEmptyDefaults() {
        val t = RC(options = null)
        t.seedCache(config(), 7200.0)
        t.rc.start()
        assertTrue(t.results.isEmpty())
        t.rc.sessionBegan()
        assertEquals(ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
        assertEquals(emptyList<AppliedExperiment>(), experiments(t.single))
        assertEquals("", t.single.color())
        assertNull(t.single?.config?.getValue("color"))
        t.rc.foregrounded()
        t.h.sched.advance(100.0)
        assertTrue(t.h.http.requests.isEmpty())
    }

    @Test
    fun defaultsAreNormalized() {
        val t = RC(
            options = testRemoteConfig(
                mapOf("color" to "blue", "flag" to false, "n" to 1, "obj" to mapOf("a" to 1)),
            ),
        )
        t.seedCache(
            JsonValue.Obj(
                mapOf(
                    "remote_config" to json(
                        """{"conditions":[],"parameters":[{"key":"flag","value":1},{"key":"n","value":"7"},
                           {"key":"obj","value":"{\"a\":2}"},{"key":"extra","value":"x"}]}""",
                    ),
                ),
            ),
            10.0,
        )
        t.rc.start()
        t.rc.sessionBegan()
        val c = t.single?.config
        assertEquals("blue", c?.getString("color"))
        assertEquals(true, c?.getBoolean("flag"))
        assertEquals(7, c?.getInt("n"))
        assertEquals("""{"a":2}""", c?.getJson("obj"))
        assertNull("only keys of the defaults", c?.getValue("extra"))
    }

    private fun disabledByDefaults(defaults: Map<String, Any?>) {
        val t = RC(options = testRemoteConfig(defaults), random = listOf(0.1, 0.5))
        t.seedCache(config(experiments = listOf(exp10())), 7200.0)
        t.rc.start()
        assertTrue(t.results.isEmpty())
        t.rc.sessionBegan()
        assertEquals(ConfigMeta.Source.DEFAULTS, t.single?.meta?.source)
        assertEquals(emptyList<AppliedExperiment>(), experiments(t.single))
        assertNull(t.single?.config?.getValue("color"))
        assertNull(t.savedVariants)
        assertNull(t.h.queuedProps["__geo_country__"])
        t.rc.foregrounded()
        t.h.sched.advance(100.0)
        assertTrue(t.h.http.requests.isEmpty())
        assertEquals(0, t.random.consumed)
        assertEquals(1, sink.warnings.count { it.contains("not JSON") })
    }

    /** Defaults that are not JSON disable Mutator: no request, no assignment, empty config, `DEFAULTS`. */
    @Test
    fun unconvertibleDefaultsDisableRemoteConfig() = disabledByDefaults(mapOf("color" to "blue", "when" to Any()))

    @Test
    fun nonFiniteDefaultsDisableRemoteConfig() = disabledByDefaults(mapOf("color" to "blue", "n" to Double.NaN))

    @Test
    fun nonStringKeyDefaultsDisableRemoteConfig() {
        @Suppress("UNCHECKED_CAST")
        disabledByDefaults(mapOf<Any?, Any?>(1 to "x") as Map<String, Any?>)
    }

    @Test
    fun veryDeepDefaultsDisableRemoteConfig() {
        var nested: Any? = "leaf"
        repeat(100_000) { nested = listOf(nested) }
        disabledByDefaults(mapOf("color" to "blue", "deep" to nested))
    }

    @Test
    fun selfContainingDefaultsDisableRemoteConfig() {
        val loop = ArrayList<Any?>()
        loop.add(loop)
        disabledByDefaults(mapOf("loop" to loop))
    }

    @Test
    fun jsonCompatibleDefaultsKeepMutatorEnabled() {
        val t = RC(options = testRemoteConfig(mapOf("a" to null, "b" to listOf(1, "x", true, null), "c" to mapOf("d" to 1.5))))
        t.rc.start()
        assertEquals(listOf(0), t.configRequests)
        assertTrue(sink.warnings.none { it.contains("not JSON") })
    }

    @Test
    fun optionDefaults() {
        val o = RemoteConfigOptions.Builder(emptyMap()).build() // the SDK's own defaults
        assertEquals(3000L, o.timeoutMs)
        assertEquals(3_600_000L, o.ttlMs)
    }

    @Test
    fun optionsBuilder() {
        val defaults = mapOf<String, Any?>("a" to 1)
        val plain = RemoteConfigOptions.Builder(defaults).build()
        assertEquals(defaults, plain.defaults)
        assertEquals(3000L, plain.timeoutMs)
        assertEquals(3_600_000L, plain.ttlMs)
        val custom = RemoteConfigOptions.Builder(defaults).timeoutMs(500).ttlMs(60_000).build()
        assertEquals(500L, custom.timeoutMs)
        assertEquals(60_000L, custom.ttlMs)
    }

    @Test
    fun customTimeoutAndTtl() {
        val t = RC(options = testRemoteConfig(emptyMap(), timeoutMs = 1000, ttlMs = 60_000))
        t.seedCache(config(), 61.0)
        t.rc.start()
        assertEquals(listOf(0), t.configRequests)
        t.rc.sessionBegan()
        t.h.sched.advance(1.0)
        assertEquals(ConfigMeta.Source.CACHE, t.single?.meta?.source)
    }

    @Test
    fun onReadyAfterReadyGetsTheStoredResult() {
        val t = RC()
        var early = 0
        t.rc.onReady { early += 1 }
        t.seedCache(config(color = "cached"), 10.0)
        t.rc.start()
        t.rc.sessionBegan()
        t.rc.sessionBegan()
        assertEquals(1, early)
        val late = ArrayList<ConfigResult>()
        t.rc.onReady { late.add(it) }
        assertEquals(1, late.size)
        assertEquals(ConfigMeta.Source.CACHE, late.first().meta.source)
        assertEquals("cached", late.first().config.getString("color"))
        assertEquals(1, early)
        assertEquals(1, t.results.size)
    }

    @Test
    fun throwingOnReadyCallbackDoesNotAffectOthers() {
        val t = RC()
        val seen = ArrayList<String>()
        t.rc.onReady { throw IllegalStateException("app bug") }
        t.rc.onReady { seen.add("second") }
        t.seedCache(config(color = "cached"), 10.0)
        t.rc.start()
        t.rc.sessionBegan()
        assertEquals(listOf("second"), seen)
        assertEquals(ConfigMeta.Source.CACHE, t.single?.meta?.source)
        t.rc.onReady { throw IllegalStateException("late app bug") }
        assertTrue(sink.warnings.any { it.contains("config callback failed") })
    }

    @Test
    fun startTwiceIgnored() {
        val t = RC()
        t.rc.start()
        t.rc.start()
        assertEquals(1, t.h.http.requests.size)
    }

    @Test
    fun cacheFreshAtStartButStaleAtSessionFetches() {
        val t = RC()
        t.seedCache(config(color = "cached"), 3590.0)
        t.rc.start()
        assertTrue(t.h.http.requests.isEmpty())
        t.h.sched.advance(20.0)
        t.rc.sessionBegan()
        assertEquals("the cache expired before the session", listOf(0), t.configRequests)
        assertTrue(t.results.isEmpty())
        t.respond(0, config(color = "net"))
        assertEquals(ConfigMeta.Source.NETWORK, t.single?.meta?.source)
    }

    /**
     * Freshness is decided once at the session: a cache aged ttl - 1 ms when the session begins activates as
     * `CACHE`, even if the clock crosses the ttl while the session is being set up (onReady must fire).
     */
    @Test
    fun cacheAtTtlBoundaryActivatesOnce() {
        val t = RC(scheduler = { TickingScheduler(it) })
        val ttlMs = 3600.0 * 1000
        t.seedCache(config(color = "cached"), 10.0)
        t.rc.start()
        assertTrue("fresh at start: no request", t.h.http.requests.isEmpty())
        // The next clock read sees the cache aged ttl - 1 ms; every later read is past the ttl.
        t.h.sched.time = (t.fetchTime ?: 0.0) + ttlMs - 1
        t.rc.sessionBegan()
        assertEquals(ConfigMeta.Source.CACHE, t.single?.meta?.source)
        assertEquals("cached", t.single.color())
        assertTrue(t.h.http.requests.isEmpty())
    }

    /**
     * `start()` may come after `sessionBegan()`: no cache -> the request goes out at start and the session waits the
     * timeout for it; a fresh cache -> `CACHE` at once.
     */
    @Test
    fun startAfterSessionBegan() {
        val none = RC()
        none.rc.sessionBegan()
        assertTrue("nothing before start", none.h.http.requests.isEmpty())
        assertTrue(none.results.isEmpty())
        none.rc.start()
        assertEquals(listOf(0), none.configRequests)
        none.h.sched.advance(2.9)
        assertTrue(none.results.isEmpty())
        none.h.sched.advance(0.1)
        assertEquals(ConfigMeta.Source.DEFAULTS, none.single?.meta?.source)
        assertEquals("blue", none.single.color())
        none.respond(0, config(color = "late"))
        assertEquals("a late answer only caches", 1, none.results.size)

        val fresh = RC()
        fresh.seedCache(config(color = "cached"), 10.0)
        fresh.rc.sessionBegan()
        fresh.rc.start()
        assertEquals(ConfigMeta.Source.CACHE, fresh.single?.meta?.source)
        assertEquals("cached", fresh.single.color())
        assertTrue(fresh.h.http.requests.isEmpty())
    }
}
