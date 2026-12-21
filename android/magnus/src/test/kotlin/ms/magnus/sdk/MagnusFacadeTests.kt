package ms.magnus.sdk

import android.app.Application
import android.content.ContextWrapper
import java.net.URI
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import ms.magnus.sdk.core.Core
import ms.magnus.sdk.core.Environment
import ms.magnus.sdk.core.FileStore
import ms.magnus.sdk.core.HttpResult
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.Log
import ms.magnus.sdk.core.LogSink
import ms.magnus.sdk.core.StorageGate
import ms.magnus.sdk.core.getJson
import ms.magnus.sdk.support.CapturingLogSink
import ms.magnus.sdk.support.FacadeEnv
import ms.magnus.sdk.support.drainMain
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.http200
import ms.magnus.sdk.support.isMainThread
import ms.magnus.sdk.support.json
import ms.magnus.sdk.support.onCore
import ms.magnus.sdk.support.onExecutor
import ms.magnus.sdk.support.onGlobal
import ms.magnus.sdk.support.startFacade
import ms.magnus.sdk.support.testOptions
import ms.magnus.sdk.support.testPurchase
import ms.magnus.sdk.support.testRemoteConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

private const val MUTATOR_RESPONSE = """
    {"country":"DE","experiments":[],
     "remote_config":{"conditions":[],"parameters":[{"key":"color","value":"net","conditions":[]}]}}
"""

private fun mutatorResponse(): HttpResult = HttpResult.Success(MUTATOR_RESPONSE.toByteArray(Charsets.UTF_8))

/** Whole milliseconds of the wall clock (what the public API stamps an event with). */
private fun wallMs(): Double = Math.floor(System.currentTimeMillis().toDouble())

/**
 * Port of `MagnusFacadeTests.swift`. "Main" is the Robolectric main looper (the test thread); [drainMain] runs what
 * the SDK posted there. Android differences: the device info is built on the core thread (Swift builds
 * `UIDevice` values on main); `start` hops to the core thread first (process check, directory) and then to
 * main (the storage gate), so the test helper waits for both. Not ported: `testConfigAsync`'s `async` variant (no
 * coroutines on Android; its assertions are kept in [configWithoutRemoteConfigIsAnEmptyDefaultsConfig]) and
 * `testProcessLifecycleForegroundsOnceAtStart` (`ProcessLifecycle` exists only for Swift host builds without UIKit).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MagnusFacadeTests {
    private val sink = CapturingLogSink()
    private var oldSink: LogSink = Log.sink
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        oldSink = Log.sink
        Log.sink = sink
    }

    @After
    fun tearDown() {
        Magnus._resetForTesting()
        drainMain()
        Log.sink = oldSink
    }

    private fun warnings(containing: String): Int = sink.warnings.toList().count { it.contains(containing) }

    private fun start(env: FacadeEnv, token: String = "TOKEN", options: MagnusOptions = testOptions()) =
        startFacade(app, env, token, options)

    private fun s(v: String) = JsonValue.Str(v)

    // region Brief

    @Test
    fun callsBeforeStartAreReplayedInOrder() {
        val env = FacadeEnv()
        Magnus.track("a", mapOf("n" to 1))
        Magnus.set("p", "v")
        Magnus.track("b")
        assertFalse("nothing on disk before start", env.dir.exists())
        assertNull(Magnus.obfuscatedAccountId)
        start(env)
        onCore {
            assertEquals(listOf("event:a", "prop:p", "event:b"), env.queued.filter { it != "prop:__last_session__" })
            assertEquals(json("""{"n":1}"""), env.queuedItems.first { it["event_name"] == s("a") }["event_params"])
            assertTrue("the first send is at the first tick", env.http.requests.isEmpty())
        }
    }

    @Test
    fun secondStartIgnored() {
        val env = FacadeEnv()
        start(env, token = "TOKEN")
        val other = FacadeEnv()
        Magnus._startForTesting(app, "OTHER", testOptions(), other.environment)
        assertEquals(1, warnings("already started"))
        Magnus.track("e")
        Magnus.flush()
        onCore {
            assertFalse(env.http.requests.isEmpty())
            assertEquals(setOf("Bearer TOKEN"), env.http.requests.map { it.headers["Authorization"] }.toSet())
            assertTrue(other.http.requests.isEmpty())
            assertEquals(1, env.lifecycle.started)
            assertEquals(0, other.lifecycle.started)
        }
        drainMain()
        assertFalse(other.dir.exists())
        assertEquals(emptyList<String>(), other.factoryCalls)
    }

    @Test
    fun emptyTokenQuietMode() {
        val env = FacadeEnv()
        val configs = ArrayList<Pair<MagnusConfig, ConfigMeta>>()
        val readies = ArrayList<ReadyInfo>()
        Magnus.config { c, m -> configs.add(c to m) }
        Magnus.ready { readies.add(it) }
        Magnus.track("before")
        start(env, " \n", testOptions(remoteConfig = testRemoteConfig(mapOf("color" to "blue", "n" to 2))))
        Magnus.track("e")
        Magnus.set("p", 1)
        Magnus.setUID("u")
        Magnus.setAdjustId("adj")
        Magnus.setAttribution("fb", null)
        Magnus.trackPurchase(testPurchase("t", "p", "tok", 1.0, "USD", false))
        Magnus.flush()
        onCore {}
        drainMain()

        assertEquals(1, configs.size)
        assertEquals(ConfigMeta.Source.DEFAULTS, configs[0].second.source)
        assertEquals(emptyList<AppliedExperiment>(), configs[0].second.experiments)
        assertEquals("blue", configs[0].first.getString("color"))
        assertEquals(2, configs[0].first.getInt("n"))
        assertEquals("ready without a foreground", 1, readies.size)
        assertEquals(0, readies[0].sessionNumber)
        assertEquals(env.storedIdfm, readies[0].idfm)
        assertEquals(readies[0].idfm, UUID.fromString(readies[0].idfm).toString())
        assertEquals(env.storedIdfm, Magnus.obfuscatedAccountId)

        onCore {
            assertTrue(env.http.requests.isEmpty())
            assertEquals(0, env.lifecycle.started)
            env.lifecycle.foreground()
            env.sched.advance(60.0)
            assertTrue(env.http.requests.isEmpty())
        }
        val files = env.dir.list().orEmpty().toList()
        assertEquals("no EvTruck, Mutator or purchase queues", emptyList<String>(), files.filter { it.endsWith(".queue") })
        assertNull(FileStore(env.dir).getJson("identity/uid"))
        assertEquals("one at start, at most one for the ignored calls", 2, warnings("quiet"))
    }

    /** An `idfm` that exists but cannot be read keeps the SDK off for this launch, and nothing is written. */
    @Test
    fun unreadableIdfmStaysOff() {
        val env = FacadeEnv()
        val idfmPath = FileStore(env.dir).fileFor("identity/idfm")!!
        assertTrue(idfmPath.mkdirs())
        val configs = ArrayList<Pair<MagnusConfig, ConfigMeta>>()
        val readies = ArrayList<ReadyInfo>()
        Magnus.config { c, m -> configs.add(c to m) }
        Magnus.ready { readies.add(it) }
        start(env, "TOKEN", testOptions(remoteConfig = testRemoteConfig(mapOf("color" to "blue"))))
        onCore {}
        drainMain()
        Magnus.track("x")
        Magnus.flush()
        onCore {}
        drainMain()
        // Registered after the decision: never kept, never called.
        Magnus.ready { readies.add(it) }
        onCore {}
        drainMain()

        assertEquals(1, configs.size)
        assertEquals(ConfigMeta.Source.DEFAULTS, configs[0].second.source)
        assertEquals("blue", configs[0].first.getString("color"))
        assertEquals(0, readies.size)
        onCore { assertTrue(env.http.requests.isEmpty()) }
        assertEquals(1, warnings("could not start"))
        assertNull(Magnus.obfuscatedAccountId)
        assertTrue(idfmPath.isDirectory)
        assertEquals("nothing was written: no queues, no other identity files", listOf(idfmPath.name),
            env.dir.list().orEmpty().toList())
    }

    @Test
    fun untrustedPlatformRunsQuiet() {
        // Android below API 25 lacks ISRG Root X1: with a valid token the SDK still sends nothing.
        val env = FacadeEnv()
        env.trustsEndpoints = { false }
        val configs = ArrayList<Pair<MagnusConfig, ConfigMeta>>()
        val readies = ArrayList<ReadyInfo>()
        Magnus.config { c, m -> configs.add(c to m) }
        Magnus.ready { readies.add(it) }
        start(env, "token", testOptions(remoteConfig = testRemoteConfig(mapOf("color" to "blue"))))
        Magnus.track("e")
        Magnus.trackPurchase(testPurchase("t", "p", "tok", 1.0, "USD", false))
        onCore {}
        drainMain()

        assertEquals(1, configs.size)
        assertEquals(ConfigMeta.Source.DEFAULTS, configs[0].second.source)
        assertEquals("blue", configs[0].first.getString("color"))
        assertEquals(1, readies.size)
        assertEquals(0, readies[0].sessionNumber)
        assertEquals(env.storedIdfm, readies[0].idfm)
        assertEquals("the idfm stays usable for obfuscatedAccountId", env.storedIdfm, Magnus.obfuscatedAccountId)
        onCore {
            assertTrue(env.http.requests.isEmpty())
            assertEquals(0, env.lifecycle.started)
            env.lifecycle.foreground()
            env.sched.advance(60.0)
            assertTrue(env.http.requests.isEmpty())
        }
        val files = env.dir.list().orEmpty().toList()
        assertEquals(emptyList<String>(), files.filter { it.endsWith(".queue") })
        assertTrue("the warnings name the reason", warnings("API 25") >= 1)
        assertEquals("one at start, at most one for the ignored calls", 2, warnings("quiet"))
    }

    @Test
    fun callbacksOnceOnMain() {
        val env = FacadeEnv()
        var configs = 0
        var readies = 0
        val offMain = AtomicInteger()
        val sources = ArrayList<ConfigMeta.Source>()
        val sessions = ArrayList<Int>()
        val register = {
            Magnus.config { _, meta ->
                if (!isMainThread()) offMain.incrementAndGet()
                sources.add(meta.source)
                configs += 1
            }
            Magnus.ready { info ->
                if (!isMainThread()) offMain.incrementAndGet()
                sessions.add(info.sessionNumber)
                readies += 1
            }
        }
        onGlobal(register) // before start
        start(env, options = testOptions(remoteConfig = testRemoteConfig(mapOf("color" to "blue"))))
        onGlobal(register) // started, not ready
        onCore {
            env.lifecycle.foreground()
            env.sched.advance(3.0) // no answer: defaults at the session's timeout
        }
        drainMain()
        onGlobal(register) // after readiness
        onCore {}
        drainMain()
        assertEquals(3, configs)
        assertEquals(3, readies)
        onCore { env.lifecycle.foreground() }
        drainMain()
        drainMain()
        assertEquals(3, configs)
        assertEquals(3, readies)
        assertEquals(0, offMain.get())
        assertEquals(List(3) { ConfigMeta.Source.DEFAULTS }, sources)
        assertEquals(listOf(1, 1, 1), sessions)
    }

    @Test
    fun readyAfterFirstForeground() {
        val env = FacadeEnv()
        val infos = ArrayList<ReadyInfo>()
        Magnus.ready { infos.add(it) }
        start(env)
        onCore {}
        drainMain()
        assertTrue("no ready before the first foreground", infos.isEmpty())
        onCore { assertFalse(env.queued.contains("event:session_started")) }

        onCore { env.lifecycle.foreground() }
        drainMain()
        assertEquals(1, infos.size)
        assertEquals(1, infos[0].sessionNumber)
        assertEquals(env.storedIdfm, infos[0].idfm)
        onCore {
            assertTrue(env.queued.contains("event:session_first"))
            assertTrue(env.queued.contains("event:session_started"))
            env.lifecycle.foreground()
        }
        drainMain()
        assertEquals("a return from the background is not a new session", 1, infos.size)
    }

    @Test
    fun obfuscatedAccountIdIsIdfm() {
        val env = FacadeEnv()
        assertNull(Magnus.obfuscatedAccountId)
        start(env)
        onCore {}
        val idfm = env.storedIdfm
        assertNotNull(idfm)
        assertEquals(idfm, Magnus.obfuscatedAccountId)
        assertEquals(idfm, UUID.fromString(idfm).toString())
        assertEquals(idfm?.lowercase(Locale.ROOT), Magnus.obfuscatedAccountId)
        var fromGlobal: String? = null
        onGlobal { fromGlobal = Magnus.obfuscatedAccountId }
        assertEquals(Magnus.obfuscatedAccountId, fromGlobal)
    }

    @Test
    fun unsupportedParamsDropEvent() {
        val env = FacadeEnv()
        start(env)
        Magnus.track("bad", mapOf("d" to Date()))
        Magnus.track("nan", mapOf("x" to Double.NaN))
        Magnus.set("when", Date())
        Magnus.set("inf", Double.POSITIVE_INFINITY)
        Magnus.track("good", mapOf("nested" to mapOf("a" to listOf(1, "two", true, null))))
        Magnus.set("null", null)
        onCore {
            assertEquals(listOf("event:good", "prop:null"), env.queued.filter { it != "prop:__last_session__" })
            assertEquals(
                json("""{"nested":{"a":[1,"two",true,null]}}"""),
                env.queuedItems.first { it["event_name"] == s("good") }["event_params"],
            )
        }
        assertEquals(1, warnings("\"bad\""))
        assertEquals(1, warnings("\"nan\""))
        assertEquals(1, warnings("\"when\""))
        assertEquals(1, warnings("\"inf\""))
    }

    // endregion

    // region Storage gate, event time, JSON null, threads, background flush, defaults that are not JSON

    @Test
    fun callsWhileStorageIsUnavailableWaitForIt() {
        val env = FacadeEnv(storageAvailable = false)
        start(env)
        Magnus.setUID("u1")
        Magnus.track("a")
        Magnus.set("p", "v")
        Magnus.track("b")
        onCore {
            assertTrue(env.http.requests.isEmpty())
            assertEquals(0, env.lifecycle.started)
        }
        assertFalse("no file before the storage can be used", env.dir.exists())
        assertNull("idfm is unknown until the storage can be read", Magnus.obfuscatedAccountId)
        assertEquals(emptyList<Boolean>(), env.deviceBuiltOnCore)

        env.gate.open()
        onCore {
            assertEquals(listOf("event:a", "prop:p", "event:b"), env.queued.filter { it != "prop:__last_session__" })
            assertEquals(1, env.lifecycle.started)
        }
        assertEquals(s("u1"), FileStore(env.dir).getJson("identity/uid"))
        assertEquals(env.storedIdfm, Magnus.obfuscatedAccountId)
        assertEquals(listOf(true), env.deviceBuiltOnCore)
    }

    /** Locked (Direct Boot) but the storage reads back a probe file: the SDK starts at once. */
    @Test
    fun probeOpensTheGateWhileUserIsLocked() {
        val env = FacadeEnv()
        env.customGate = StorageGate.forStorage(env.dir, isUserUnlocked = { false }, subscribe = { { } })
        start(env)
        Magnus.track("a")
        onCore {
            assertEquals(1, env.lifecycle.started)
            assertTrue(env.queued.contains("event:a"))
        }
        assertEquals(env.storedIdfm, Magnus.obfuscatedAccountId)
    }

    /**
     * The storage cannot be used yet: calls are kept; a re-check signal (unlock, Activity start) that finds it
     * usable opens the gate, once, and removes the subscription.
     */
    @Test
    fun unreadableStorageWaitsForARecheck() {
        val env = FacadeEnv()
        assertTrue(env.dir.createNewFile()) // writes fail: a file in its place
        var recheck: (() -> Unit)? = null
        var unsubscribed = 0
        env.customGate = StorageGate.forStorage(
            env.dir,
            isUserUnlocked = { false },
            subscribe = { r ->
                recheck = r
                { unsubscribed += 1 }
            },
        )
        start(env)
        Magnus.track("a")
        onCore { assertEquals(0, env.lifecycle.started) }
        assertNull(Magnus.obfuscatedAccountId)
        recheck?.invoke() // still unusable
        onCore { assertEquals(0, env.lifecycle.started) }
        assertEquals(0, unsubscribed)

        assertTrue(env.dir.delete())
        recheck?.invoke()
        onCore {
            assertEquals(1, env.lifecycle.started)
            assertTrue(env.queued.contains("event:a"))
        }
        assertEquals(1, unsubscribed)
        assertNotNull(Magnus.obfuscatedAccountId)
        recheck?.invoke()
        onCore { assertEquals(1, env.lifecycle.started) }
        assertEquals(listOf(true), env.deviceBuiltOnCore)
    }

    /**
     * An event keeps the time of the public call, also when it was kept before `start` or while the gate was
     * closed and replayed much later.
     */
    @Test
    fun keptEventsKeepTheirCallTime() {
        val env = FacadeEnv(storageAvailable = false)
        val beforeEarly = wallMs()
        Magnus.track("early")
        val afterEarly = wallMs()
        start(env)
        val beforeLocked = wallMs()
        Magnus.track("locked")
        val afterLocked = wallMs()
        Thread.sleep(50)
        onCore { env.sched.advance(3600.0) }
        val opened = wallMs()
        env.gate.open()
        onCore {
            fun time(name: String): Double? =
                (env.queuedItems.firstOrNull { it["event_name"] == s(name) }?.get("event_time_ms") as? JsonValue.Number)?.value
            val early = time("early") ?: 0.0
            val locked = time("locked") ?: 0.0
            assertTrue("$early not in [$beforeEarly, $afterEarly]", early in beforeEarly..afterEarly)
            assertTrue("$locked not in [$beforeLocked, $afterLocked]", locked in beforeLocked..afterLocked)
            assertTrue(locked < opened)
            env.lifecycle.foreground()
            assertEquals("session events keep their own time", env.sched.time, time("session_started"))
        }
    }

    /** `null` is JSON null, in `track` params (nested too) and in `set` (sent as ""). */
    @Test
    fun nullsAreJsonNull() {
        val env = FacadeEnv()
        start(env)
        val none: String? = null
        Magnus.track("e", mapOf("k" to none, "nested" to mapOf("n" to none, "d" to null)))
        val boxed: Any? = none
        Magnus.set("p", boxed)
        Magnus.set("q", null)
        Magnus.set("r", 3 as Any?)
        onCore {
            assertEquals(
                json("""{"k":null,"nested":{"d":null,"n":null}}"""),
                env.queuedItems.first { it["event_name"] == s("e") }["event_params"],
            )
            val props = env.queuedItems.filter { it["kind"] == s("prop") }
            assertEquals(s(""), props.first { it["name"] == s("p") }["value"])
            assertEquals(s(""), props.first { it["name"] == s("q") }["value"])
            assertEquals(s("3"), props.first { it["name"] == s("r") }["value"])
        }
        assertEquals(emptyList<String>(), sink.warnings.toList())
    }

    @Test
    fun queuesLiveUnderTheStorageDirectory() {
        val env = FacadeEnv()
        start(env)
        Magnus.trackPurchase(testPurchase("t", "p", "tok", 1.0, "USD", false))
        onCore {}
        val files = env.dir.list().orEmpty().toSet()
        assertTrue(
            "$files",
            files.containsAll(
                setOf(Core.EVTRUCK_QUEUE_DIRECTORY, Core.VARIANTS_QUEUE_DIRECTORY, Core.PURCHASES_QUEUE_DIRECTORY),
            ),
        )
        // The names (and so the files of an install) are the Swift SDK's.
        assertEquals(listOf("evtruck.queue", "variants.queue", "purchases.queue"),
            listOf(Core.EVTRUCK_QUEUE_DIRECTORY, Core.VARIANTS_QUEUE_DIRECTORY, Core.PURCHASES_QUEUE_DIRECTORY))
        assertEquals(10_000, Core.QUEUE_CAP)
    }

    /** Android: the device info is built on the core thread (its system reads are IPC), whatever thread starts. */
    @Test
    fun startOffMainBuildsDeviceInfoOnCore() {
        val env = FacadeEnv()
        onGlobal { Magnus._startForTesting(app, "TOKEN", testOptions(), env.environment) }
        onCore {}
        drainMain()
        onCore { assertEquals(1, env.lifecycle.started) }
        assertEquals(listOf(true), env.deviceBuiltOnCore)
    }

    /**
     * Even on the main thread `start` only records the call: the process check and the directory run on the
     * core thread, the storage gate after an asynchronous hop to main, the storage and the device info on core.
     */
    @Test
    fun startDoesNoWorkOnTheCallingThread() {
        val env = FacadeEnv()
        Magnus._startForTesting(app, "TOKEN", testOptions(), env.environment)
        onCore {}
        assertFalse(env.dir.exists())
        assertEquals(emptyList<Boolean>(), env.deviceBuiltOnCore)
        assertEquals(listOf("directory@core"), env.factoryCalls)
        drainMain()
        onCore { assertEquals(1, env.lifecycle.started) }
        assertNotNull(env.storedIdfm)
    }

    @Test
    fun backgroundFlushHoldsTheTaskUntilTheBatchIsDone() {
        val env = FacadeEnv()
        start(env)
        Magnus.track("e")
        onCore {
            env.lifecycle.background()
            assertEquals("sent at once, not at the tick", 1, env.eventRequests.size)
            assertEquals("held while the batch is in flight", 0, env.lifecycle.backgroundDone)
            env.http.respondAll(http200)
            assertEquals(1, env.lifecycle.backgroundDone)
        }
    }

    @Test
    fun unconvertibleDefaultsAreNotQuietMode() {
        val env = FacadeEnv()
        val metas = ArrayList<ConfigMeta>()
        Magnus.config { _, m -> metas.add(m) }
        start(env, options = testOptions(remoteConfig = testRemoteConfig(mapOf("d" to Date()))))
        Magnus.track("e")
        Magnus.flush()
        onCore {
            assertEquals("EvTruck runs", 1, env.eventRequests.size)
            assertEquals("remote config is off", emptyList<Int>(), env.configRequests)
            env.lifecycle.foreground()
        }
        drainMain()
        assertEquals(listOf(ConfigMeta.Source.DEFAULTS), metas.map { it.source })
        assertEquals(0, warnings("quiet"))
    }

    // endregion

    // region Wiring

    @Test
    fun firstForegroundSessionThenReadyThenConfig() {
        val env = FacadeEnv()
        val log = ArrayList<String>()
        Magnus.ready { log.add("ready ${it.sessionNumber}") }
        Magnus.config { c, m -> log.add("config ${m.source} ${c.getString("color")}") }
        start(env, options = testOptions(remoteConfig = testRemoteConfig(mapOf("color" to "blue"))))
        onCore {
            assertEquals("the request starts at start", listOf(0), env.configRequests)
            env.http.respond(0, mutatorResponse())
        }
        drainMain()
        assertEquals("activation waits for the session", emptyList<String>(), log)
        onCore {
            env.lifecycle.foreground()
            assertEquals(
                listOf("event:session_first", "event:session_started"),
                env.queued.filter { it.startsWith("event:session") },
            )
            assertTrue("activated after the session began", env.queued.contains("prop:__geo_country__"))
        }
        drainMain()
        assertEquals(listOf("ready 1", "config NETWORK net"), log)
    }

    @Test
    fun laterForegroundRefreshesAStaleConfig() {
        val env = FacadeEnv()
        start(env, options = testOptions(remoteConfig = testRemoteConfig(mapOf("color" to "blue"), ttlMs = 60_000)))
        onCore {
            env.http.respond(0, mutatorResponse())
            env.lifecycle.foreground()
            env.sched.advance(30.0)
            env.lifecycle.foreground()
            assertEquals("cache still fresh", 1, env.configRequests.size)
            env.sched.advance(31.0)
            env.lifecycle.foreground()
            assertEquals("stale: refreshed into the cache", 2, env.configRequests.size)
        }
    }

    @Test
    fun setAdjustIdEndsTheMmpIdWait() {
        val env = FacadeEnv()
        start(env, options = testOptions(mmpIdTimeoutMs = 8_000))
        Magnus.track("e")
        onCore {
            env.sched.advance(5.0)
            assertEquals("waiting for an MMP id", emptyList<Int>(), env.eventRequests)
        }
        Magnus.setAdjustId("")
        onCore { assertEquals("an empty id is ignored", emptyList<Int>(), env.eventRequests) }
        assertEquals(1, warnings("setAdjustId"))
        Magnus.setAdjustId("adj-1")
        onCore {
            assertEquals("sent as soon as the id arrives", 1, env.eventRequests.size)
            assertEquals(s("adj-1"), env.http.bodies("/collector/event").first()["adjust_uid"])
        }
    }

    @Test
    fun setAppsFlyerIdEndsTheMmpIdWait() {
        val env = FacadeEnv()
        start(env, options = testOptions(mmpIdTimeoutMs = 8_000))
        Magnus.track("e")
        Magnus.setAppsFlyerId("af-1")
        onCore {
            assertEquals(1, env.eventRequests.size)
            assertEquals(s("af-1"), env.http.bodies("/collector/event").first()["appsflyer_uid"])
        }
    }

    @Test
    fun setAttributionEndsTheAttributionWait() {
        val env = FacadeEnv()
        start(env, options = testOptions(remoteConfig = testRemoteConfig(emptyMap()), attributionTimeoutMs = 5_000))
        onCore { assertEquals("waiting for the attribution", emptyList<Int>(), env.configRequests) }
        Magnus.setAttribution("fb", "7")
        onCore {
            assertEquals(1, env.configRequests.size)
            val query = URI(env.http.requests[env.configRequests.first()].url).rawQuery ?: ""
            assertTrue(query, query.contains("source=fb"))
            assertTrue(query, query.contains("campaign_id=7"))
        }
    }

    @Test
    fun attributionSetBeforeStartIsInTheFirstConfigRequest() {
        val env = FacadeEnv()
        Magnus.setAttribution("tt", null)
        start(env, options = testOptions(remoteConfig = testRemoteConfig(emptyMap())))
        onCore {
            val query = env.configRequests.firstOrNull()?.let { URI(env.http.requests[it].url).rawQuery } ?: ""
            assertTrue(query, query.contains("source=tt"))
        }
    }

    @Test
    fun setUIDIsSent() {
        val env = FacadeEnv()
        start(env)
        Magnus.setUID("user-1")
        Magnus.track("e")
        Magnus.flush()
        onCore {
            assertEquals(s("user-1"), env.http.bodies("/collector/event").first()["uid"])
            env.http.respondAll(http200)
        }
        Magnus.setUID(null)
        Magnus.track("e2")
        Magnus.flush()
        onCore { assertEquals(JsonValue.Null, env.http.bodies("/collector/event").last()["uid"]) }
    }

    @Test
    fun trackPurchase() {
        val env = FacadeEnv()
        start(env)
        Magnus.trackPurchase(testPurchase("t1", "p1", "tok", 9.99, "USD", true))
        onCore {
            val subtruck = env.http.requests.filter { URI(it.url).host == "subtruck.magnus.ms" }
            assertEquals(1, subtruck.size)
            assertTrue(env.queued.contains("event:ecommerce_purchase"))
            assertTrue(env.queued.contains("event:subscription_success"))
        }
    }

    /**
     * Like `track`: the purchase events keep the time of the public call, also when the call was kept while
     * the storage could not be used.
     */
    @Test
    fun keptPurchaseEventsKeepTheirCallTime() {
        val env = FacadeEnv(storageAvailable = false)
        start(env)
        val before = wallMs()
        Magnus.trackPurchase(testPurchase("t1", "p1", "tok", 1.0, "USD", false))
        val after = wallMs()
        Thread.sleep(50)
        onCore { env.sched.advance(3600.0) }
        env.gate.open()
        onCore {
            val times = env.queuedItems.filter { it["kind"] == s("event") }
                .mapNotNull { (it["event_time_ms"] as? JsonValue.Number)?.value }
            assertEquals("ecommerce_purchase and in_app_success", 2, times.size)
            for (t in times) assertTrue("$t not in [$before, $after]", t in before..after)
        }
    }

    @Test
    fun flushSendsNow() {
        val env = FacadeEnv()
        start(env)
        Magnus.track("e")
        onCore { assertEquals(emptyList<Int>(), env.eventRequests) }
        Magnus.flush()
        onCore { assertEquals(1, env.eventRequests.size) }
    }

    /** `testConfigAsync` without its `async` wrapper (none on Android): no remoteConfig is an empty defaults config. */
    @Test
    fun configWithoutRemoteConfigIsAnEmptyDefaultsConfig() {
        val env = FacadeEnv()
        start(env)
        val got = ArrayList<Pair<MagnusConfig, ConfigMeta>>()
        Magnus.config { c, m -> got.add(c to m) }
        onCore { env.lifecycle.foreground() }
        drainMain()
        assertEquals(1, got.size)
        assertEquals(ConfigMeta.Source.DEFAULTS, got[0].second.source)
        assertNull(got[0].first.getValue("anything"))
    }

    @Test
    fun debugOption() {
        val env = FacadeEnv()
        start(env, options = testOptions(debug = true))
        onCore { assertTrue(Log.debugEnabled) }
    }

    @Test
    fun appVersionOptionReachesTheDeviceInfo() {
        val env = FacadeEnv()
        start(env, options = testOptions(appVersion = "9.9.9"))
        onCore {}
        assertEquals(listOf<String?>("9.9.9"), env.deviceAppVersions)
    }

    @Test
    fun optionDefaults() {
        val o = MagnusOptions.Builder().build()
        assertNull(o.remoteConfig)
        assertEquals(0L, o.attributionTimeoutMs)
        assertEquals(0L, o.mmpIdTimeoutMs)
        assertNull(o.appVersion)
        assertFalse(o.debug)
        val rc = testRemoteConfig(mapOf("a" to 1))
        val b = MagnusOptions.Builder().remoteConfig(rc).attributionTimeoutMs(5_000).mmpIdTimeoutMs(8_000)
            .appVersion("2.0").debug(true).build()
        assertSame(rc, b.remoteConfig)
        assertEquals(5_000L, b.attributionTimeoutMs)
        assertEquals(8_000L, b.mmpIdTimeoutMs)
        assertEquals("2.0", b.appVersion)
        assertTrue(b.debug)
    }

    // endregion

    // region Android wiring

    /** `start` keeps the application context, never the caller's (an Activity would leak). */
    @Test
    fun startStoresTheApplicationContext() {
        val env = FacadeEnv()
        startFacade(ContextWrapper(app), env)
        assertSame(app, Magnus.core.context)
    }

    /** One core thread; HTTP completions, timers and lifecycle events all go to the same executor. */
    @Test
    fun oneCoreExecutorForEveryComponent() {
        val env = FacadeEnv()
        start(env)
        onCore {}
        val core = Magnus.core.executor
        assertEquals(3, env.executorsGiven.size)
        for (e in env.executorsGiven) assertSame(core, e)
        assertEquals(
            listOf("directory@core", "gate@main", "device@core", "http@core", "scheduler@core", "lifecycle@core"),
            env.factoryCalls,
        )
    }

    /** `session_id` is drawn once per process in 0...32767 and sent with every batch. */
    @Test
    fun sessionIdIsDrawnOncePerProcess() {
        val env = FacadeEnv()
        start(env)
        Magnus.track("a")
        Magnus.flush()
        onCore { env.http.respondAll(http200) }
        Magnus.track("b")
        Magnus.flush()
        onCore {
            val ids = env.http.bodies("/collector/event").map { (it["session_id"] as JsonValue.Number).value }
            assertEquals(2, ids.size)
            assertEquals(ids[0], ids[1], 0.0)
            assertTrue("${ids[0]}", ids[0] in 0.0..32_767.0 && ids[0] == Math.floor(ids[0]))
        }
    }

    /** The advertising id is read again at start and at every foreground. */
    @Test
    fun advertisingIdRefreshedAtStartAndEveryForeground() {
        val env = FacadeEnv()
        start(env)
        onCore { assertEquals(1, env.device.refreshes) }
        onCore {
            env.lifecycle.foreground()
            assertEquals(2, env.device.refreshes)
            env.lifecycle.background()
            env.lifecycle.foreground()
            assertEquals(3, env.device.refreshes)
        }
    }

    /**
     * The defaults are read once, on the thread that calls `start`. An app that keeps changing its map
     * afterwards (even into something that is not JSON) changes nothing, and Mutator stays on.
     */
    @Test
    fun defaultsAreTakenWhenStartIsCalled() {
        val env = FacadeEnv(storageAvailable = false)
        val defaults = HashMap<String, Any?>()
        defaults["color"] = "blue"
        defaults["list"] = arrayListOf<Any?>("a")
        val got = ArrayList<MagnusConfig>()
        Magnus.config { c, _ -> got.add(c) }
        start(env, options = testOptions(remoteConfig = testRemoteConfig(defaults)))
        defaults["color"] = "red"
        defaults["d"] = Date()
        @Suppress("UNCHECKED_CAST")
        (defaults["list"] as ArrayList<Any?>).add(Date())
        env.gate.open()
        onCore {
            assertEquals("Mutator runs", 1, env.configRequests.size)
            env.lifecycle.foreground()
            env.sched.advance(3.0)
        }
        drainMain()
        assertEquals(1, got.size)
        assertEquals("blue", got[0].getString("color"))
        assertEquals(listOf("a"), got[0].getValue("list"))
        assertEquals(0, warnings("not JSON"))
    }

    /** A callback that throws is logged; the other callbacks still run and the main thread survives. */
    @Test
    fun throwingCallbacksDoNotStopTheOthers() {
        val env = FacadeEnv()
        val got = ArrayList<String>()
        Magnus.config { _, _ -> throw IllegalStateException("app bug") }
        Magnus.config { _, _ -> got.add("config") }
        Magnus.ready { throw IllegalStateException("app bug") }
        Magnus.ready { got.add("ready") }
        start(env)
        onCore { env.lifecycle.foreground() }
        drainMain()
        assertEquals(listOf("ready", "config"), got)
        assertEquals(2, warnings("app bug"))
    }

    /**
     * Calls before `start` are kept in memory. Only `track` and `set` are capped (at [Core.PENDING_CAP], the oldest of
     * them dropped, one warning): a purchase or a state setter is never dropped, and the order of the survivors holds.
     */
    @Test
    fun keptCallsAreCapped() {
        assertEquals(Core.QUEUE_CAP, Core.PENDING_CAP)
        val core = Core(pendingCap = 3)
        try {
            core.setUID("kept")
            core.track("1", emptyMap())
            core.set("p", s("v")) // counts with the tracks
            core.track("2", emptyMap())
            core.trackPurchase(testPurchase("t1", "p1", "tok", 1.0, "USD", false))
            core.track("3", emptyMap()) // drops "1"
            core.setAttribution("src", "camp")
            core.track("4", emptyMap()) // drops prop p
            assertEquals(1, warnings("dropped"))
            val env = FacadeEnv()
            core.start(app, "TOKEN", testOptions(), env.environment)
            onExecutor(core.executor) {}
            drainMain()
            onExecutor(core.executor) {
                assertEquals(
                    listOf("event:2", "event:ecommerce_purchase", "event:in_app_success", "event:3", "event:4"),
                    env.queued.filter { it.startsWith("event:") },
                )
                assertEquals(0, env.queued.count { it == "prop:p" })
            }
            assertEquals(s("kept"), FileStore(env.dir).getJson("identity/uid"))
            assertNotNull(FileStore(env.dir).getJson("identity/attribution"))
        } finally {
            core.executor.shutdownNow()
            core.executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    /** With the real cap: 10 000+ tracks cannot push out a kept purchase or `setUID`. */
    @Test
    fun manyKeptTracksNeverDropPurchasesOrSetters() {
        val env = FacadeEnv()
        Magnus.setUID("kept-uid")
        for (i in 0 until Core.PENDING_CAP / 2) Magnus.track("a$i")
        Magnus.trackPurchase(testPurchase("t1", "p1", "tok", 9.99, "USD", true))
        for (i in 0 until Core.PENDING_CAP / 2 + 100) Magnus.track("b$i")
        assertEquals(1, warnings("dropped"))
        start(env)
        // Replaying 10 000 queued events takes a while: wait longer than `onCore` does.
        Magnus.core.executor.submit(Runnable { }).get(120, TimeUnit.SECONDS)
        onCore {
            assertEquals(s("kept-uid"), FileStore(env.dir).getJson("identity/uid"))
            val subtruck = env.http.requests.filter { URI(it.url).host == "subtruck.magnus.ms" }
            assertEquals("the kept purchase is sent", 1, subtruck.size)
            val events = env.queued.filter { it.startsWith("event:") }
            assertTrue(events.contains("event:ecommerce_purchase"))
            // The oldest tracks went; the survivors keep their order (the purchase sits between a* and b*).
            assertFalse(events.contains("event:a0"))
            // 10 100 tracks - 10 000 kept = 100 dropped by the pending buffer (a0..a99). The purchase then adds two
            // events to the full 10 000-item event queue, which evicts its two oldest: a100 and a101.
            assertFalse(events.contains("event:a99"))
            assertFalse(events.contains("event:a101"))
            assertTrue(events.contains("event:a102"))
            assertTrue(events.indexOf("event:ecommerce_purchase") < events.indexOf("event:b100"))
        }
    }

    // endregion

    // region Failure paths

    private fun failingBuild(env: FacadeEnv): Environment {
        val e = env.environment
        return Environment(
            e.directory, { throw IllegalStateException("no http") }, e.makeScheduler, e.makeLifecycle, e.makeDevice,
            e.random, e.makeGate, e.mainThread, e.isMainProcess,
        )
    }

    /** `build` fails: the defaults config still arrives, and `ready` too (idfm known, sessionNumber 0). */
    @Test
    fun buildFailureStillDeliversConfigAndReady() {
        val env = FacadeEnv()
        val readies = ArrayList<ReadyInfo>()
        val sources = ArrayList<ConfigMeta.Source>()
        Magnus.ready { readies.add(it) } // before start: held until the boot
        Magnus.config { _, m -> sources.add(m.source) }
        Magnus._startForTesting(app, "TOKEN", testOptions(), failingBuild(env))
        onCore {}
        drainMain()
        onCore {}
        drainMain()
        assertEquals(listOf(ConfigMeta.Source.DEFAULTS), sources)
        assertEquals(1, readies.size)
        assertEquals(0, readies[0].sessionNumber)
        assertEquals(env.storedIdfm, readies[0].idfm)
        // Registered later: answered at once, not stored.
        Magnus.ready { readies.add(it) }
        onCore {}
        drainMain()
        assertEquals(2, readies.size)
        assertEquals(1, warnings("could not start"))
    }

    // endregion
}
