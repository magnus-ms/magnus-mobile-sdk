package ms.magnus.sdk.core

import android.content.Context
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import ms.magnus.sdk.ConfigCallback
import ms.magnus.sdk.ConfigMeta
import ms.magnus.sdk.MagnusConfig
import ms.magnus.sdk.MagnusOptions
import ms.magnus.sdk.MagnusPurchase
import ms.magnus.sdk.ReadyCallback
import ms.magnus.sdk.ReadyInfo
import ms.magnus.sdk.RemoteConfigOptions
import ms.magnus.sdk.evtruck.EvTruck
import ms.magnus.sdk.evtruck.Session
import ms.magnus.sdk.mutator.Attribution
import ms.magnus.sdk.mutator.ConfigResult
import ms.magnus.sdk.mutator.MutatorApi
import ms.magnus.sdk.mutator.Normalize
import ms.magnus.sdk.mutator.RemoteConfig
import ms.magnus.sdk.purchases.Purchases

/**
 * The engine behind [Magnus] (port of Swift's `Core`).
 *
 * Threads:
 * - Public calls come from any thread. Until the storage is up they are kept in memory, in order ([submit], under
 *   [lock]): before `start`, and after it while the storage cannot be used. Only `track`, `set` and `flush` calls
 *   are capped, at [pendingCap] (the oldest of them dropped first): a purchase or a state setter (`setUID`,
 *   `setAdjustId`, `setAppsFlyerId`, `setAttribution`) is never dropped, however long a Direct Boot app keeps the
 *   gate closed. Nothing is written and nothing is sent meanwhile. Afterwards each call runs on the core thread
 *   `ms.magnus.core` ([executor]), where every component lives; every task goes through `CoreExecutor.wrap`.
 * - `start` records the call on the calling thread (it also takes the remoteConfig defaults there, see
 *   `RemoteConfigOptions.snapshot`) and does nothing else there. On the core thread it checks the process and
 *   resolves the storage directory (`getNoBackupFilesDir` creates it); then it hops to the main thread, always
 *   asynchronously, where the storage gate waits until the storage can be used; then it builds the components
 *   on the core thread, the device info included (its system reads are IPC, never on main).
 * - `config` and `ready` callbacks are delivered on the main thread, exactly once per registration.
 *
 * Startup on the core thread: Identity, device info (and an advertising id read), EvTruck.start, Purchases.start, the
 * calls kept before, RemoteConfig.start, lifecycle.start. First foreground: Session.begin, `ready`,
 * RemoteConfig.sessionBegan; later foregrounds: RemoteConfig.foregrounded; every foreground reads the advertising id
 * again; background: an EvTruck flush.
 *
 * Quiet mode (empty token; or Android below API 25, whose trust store lacks the endpoints' root): only Identity is
 * built (for `idfm`); `config` gives the defaults and `ready` `{idfm, sessionNumber: 0}` at once; no network, no
 * lifecycle; every other call is ignored with one warning. Defaults that are not JSON do not make the SDK quiet:
 * they only disable Mutator.
 *
 * Stays off (the stored `idfm` exists but cannot be read): `config` gives the defaults, `ready` is never called, every
 * other call is ignored with one warning, nothing is written, and the next launch tries again.
 *
 * Secondary process (the SDK runs only in the app's main process, see [ProcessInfo]): nothing at all is built (no
 * directory, gate, file, network, lifecycle, device info); `config` gives the defaults, `ready` is never called,
 * `obfuscatedAccountId` stays null; every other call is ignored with one warning.
 */
internal class Core(private val pendingCap: Int = PENDING_CAP) {
    /** The core thread. HTTP completions, timers and lifecycle events are all delivered to it. */
    val executor: ScheduledExecutorService = CoreExecutor.create()

    private class Setup(
        val token: String,
        val quiet: Boolean,
        /** Why the SDK is quiet (the warning text for ignored calls); null when it is not. */
        val quietReason: String?,
        val options: MagnusOptions,
        /** The app's options with the defaults taken at `start` (`RemoteConfigOptions.snapshot`). */
        val remoteConfig: RemoteConfigOptions?,
        val env: Environment,
    )

    private class Components(
        val identity: Identity,
        val device: DeviceInfoProvider,
        val evtruck: EvTruck,
        val session: Session,
        val purchases: Purchases,
        val remoteConfig: RemoteConfig,
        val lifecycle: AppLifecycle,
    )

    // region Under `lock` (any thread)

    private val lock = Any()
    private var startCalled = false

    /** The storage is up (or the SDK stays off): calls go straight to the core thread. */
    private var running = false
    private class Kept(val call: () -> Unit, val capped: Boolean)

    private val pending = ArrayDeque<Kept>()
    private var pendingCapped = 0
    private var pendingOverflowWarned = false
    private var idfm: String? = null
    private var appContext: Context? = null

    // endregion

    // region Core thread only

    /** null before the storage is up, in quiet mode and while the SDK stays off. */
    private var components: Components? = null
    private var booted = false

    /** Why calls are ignored (quiet mode, secondary process, failed start); null while they are not. */
    private var ignoredReason: String? = null
    private var ignoredWarned = false
    private var mainThread: MainThread? = null
    private var configResult: ConfigResult? = null
    private val configCallbacks = ArrayList<ConfigCallback>()
    private var readyInfo: ReadyInfo? = null
    private val readyCallbacks = ArrayList<ReadyCallback>()

    /** The SDK stays off: no `ready` will come, so a callback registered now is not kept. */
    private var readyClosed = false

    // endregion

    /** The application context given to the first `start`; null before it. Any thread. */
    val context: Context? get() = synchronized(lock) { appContext }

    /** The `idfm`. Any thread. null until the storage is up, and in a secondary process. */
    val obfuscatedAccountId: String? get() = synchronized(lock) { idfm }

    // region Start

    fun start(context: Context, rawToken: String, options: MagnusOptions, env: Environment) {
        if (synchronized(lock) { startCalled }) {
            Log.warn("start: Magnus is already started, this call is ignored")
            return
        }
        // Whatever a bad argument makes fail, fails before the call counts as the start.
        val app = context.applicationContext ?: context
        val token = rawToken.trim()
        val debug = options.debug
        val remoteConfig = options.remoteConfig?.snapshot()
        val first = synchronized(lock) {
            val isFirst = !startCalled
            if (isFirst) {
                startCalled = true
                appContext = app
            }
            isFirst
        }
        if (!first) {
            Log.warn("start: Magnus is already started, this call is ignored")
            return
        }
        Log.debugEnabled = debug
        val trusted = try {
            env.platformTrustsEndpoints()
        } catch (e: Exception) {
            true
        }
        val quietReason = when {
            token.isEmpty() -> "empty token"
            !trusted -> "Android below 7.1 (API 25) does not trust the certificates of the Magnus endpoints"
            else -> null
        }
        if (quietReason != null) {
            Log.warn("start: $quietReason, Magnus runs in quiet mode: nothing is recorded or sent, config gives the defaults")
        }
        val setup = Setup(token, quietReason != null, quietReason, options, remoteConfig, env)
        CoreExecutor.run(executor) { prepare(setup) }
    }

    /** Core thread: the process check (main only) and the storage directory, then the hop to main for the gate. */
    private fun prepare(s: Setup) {
        mainThread = s.env.mainThread
        val isMain = try {
            s.env.isMainProcess()
        } catch (e: Exception) {
            Log.warn("start: cannot tell which process this is ($e), taken as the main one")
            true
        }
        if (!isMain) {
            Log.debug("start: not the app's main process, Magnus stays off here")
            stayOff("this is not the app's main process: Magnus runs only there (config gives the defaults, ready is not called)", s)
            return
        }
        val directory = try {
            s.env.directory()
        } catch (e: Exception) {
            Log.warn("start: the storage directory is unavailable: $e")
            stayOff("Magnus has no storage (config gives the defaults)", s)
            return
        }
        try {
            // Always an asynchronous hop, whatever thread called `start`.
            s.env.mainThread.post(Runnable { waitForStorage(s, directory) })
        } catch (e: Exception) {
            Log.warn("start: cannot reach the main thread ($e), Magnus starts without waiting for the storage")
            CoreExecutor.run(executor) { boot(s, directory) }
        }
    }

    /** Main thread: the storage gate ([StorageGate]); its body runs on main and hands over to the core thread. */
    private fun waitForStorage(s: Setup, directory: File) {
        try {
            s.env.makeGate(directory).whenAvailable { CoreExecutor.run(executor) { boot(s, directory) } }
        } catch (e: Exception) {
            // Never leave an app waiting for `config` / `ready` forever. This skips the storage wait on purpose: it is
            // unreachable in practice (`RecheckingGate` guards its own body and registrations), and if it ever
            // happened, booting so that `config` / `ready` arrive beats waiting for a gate that cannot report.
            Log.warn("start: the storage check failed ($e), Magnus starts without waiting for it")
            CoreExecutor.run(executor) { boot(s, directory) }
        }
    }

    /**
     * Core thread: `config` gives the defaults, other calls are ignored (one warning). `ready` is called with
     * `sessionNumber` 0 if the `idfm` is known ([knownIdfm]); otherwise it is never called.
     */
    private fun stayOff(reason: String, s: Setup, knownIdfm: String? = null) {
        ignoredReason = reason
        deliverConfig(defaultsResult(s.remoteConfig))
        // `ready` still arrives when the idfm is known (as in quiet mode, sessionNumber 0). Either way no ready will
        // follow, so the stored callbacks (which may hold Activities) are released and later ones are not kept.
        if (knownIdfm != null) deliverReady(ReadyInfo(knownIdfm, 0))
        readyClosed = true
        readyCallbacks.clear()
        replayPending()
    }

    /** Core thread, once. */
    private fun boot(s: Setup, directory: File) {
        if (booted) return
        booted = true
        val store = FileStore(directory)
        val identity = try {
            Identity(store)
        } catch (e: Exception) {
            Log.warn("start: cannot read the identifiers: $e")
            stayOff("Magnus could not start (config gives the defaults)", s)
            return
        }
        synchronized(lock) { idfm = identity.idfm }

        if (s.quiet) {
            ignoredReason = "Magnus is in quiet mode (${s.quietReason}): calls other than config and ready are ignored"
            deliverConfig(defaultsResult(s.remoteConfig))
            deliverReady(ReadyInfo(identity.idfm, 0))
            replayPending()
            return
        }

        val c = try {
            build(s, directory, store, identity)
        } catch (e: Exception) {
            Log.warn("start: Magnus could not start: $e")
            stayOff("Magnus could not start (config gives the defaults)", s, identity.idfm)
            return
        }
        components = c
        c.remoteConfig.onReady { deliverConfig(it) }
        c.lifecycle.onForeground = { first -> foreground(first) }
        c.lifecycle.onBackground = { done -> background(done) }

        step("EvTruck start") { c.evtruck.start() }
        step("purchases start") { c.purchases.start() }
        // The calls kept so far, in order: after the senders started (a kept `flush` sends), before the first config
        // request (a kept `setAttribution` is in it).
        replayPending()
        step("remote config start") { c.remoteConfig.start() }
        step("lifecycle start") { c.lifecycle.start() }
    }

    /** Core thread. The components in Swift's order; the factories get the one core executor. */
    private fun build(s: Setup, directory: File, store: FileStore, identity: Identity): Components {
        val env = s.env
        // The directory (and so every queue inside it) exists before the queues create theirs.
        store.prepareDirectory()
        val device = env.makeDevice(s.options.appVersion)
        refreshAdvertisingId(device) // at start
        val userProps = LocalUserProps(store)
        val http = env.makeHttp(executor)
        val scheduler = env.makeScheduler(executor)
        fun fileQueue(name: String) = FileQueue(File(directory, name), QUEUE_CAP)
        val evtruck = EvTruck(
            s.token, store, fileQueue(EVTRUCK_QUEUE_DIRECTORY), http, scheduler, identity, device, userProps,
            sessionId = Random.nextInt(0, SESSION_ID_BOUND), // once per process
            mmpIdTimeoutMs = s.options.mmpIdTimeoutMs,
        )
        val session = Session(store, evtruck, scheduler)
        val purchases = Purchases(
            s.token, store, fileQueue(PURCHASES_QUEUE_DIRECTORY), http, scheduler, identity, device, evtruck,
        )
        val remoteConfig = RemoteConfig(
            s.token, s.remoteConfig, s.options.attributionTimeoutMs, store, fileQueue(VARIANTS_QUEUE_DIRECTORY),
            MutatorApi(s.token, http), http, scheduler, identity, device, userProps, evtruck, env.random,
        )
        val lifecycle = env.makeLifecycle(executor)
        return Components(identity, device, evtruck, session, purchases, remoteConfig, lifecycle)
    }

    /** Core thread. Runs the kept calls; later calls go straight to the core thread, after this task. */
    private fun replayPending() {
        val calls = synchronized(lock) {
            running = true
            val kept = ArrayList(pending)
            pending.clear()
            pendingCapped = 0
            kept
        }
        for (kept in calls) step("kept call") { kept.call() }
    }

    /** Core thread. A session begins only at the first foreground of the process. */
    private fun foreground(first: Boolean) {
        val c = components ?: return
        refreshAdvertisingId(c.device) // at every foreground
        if (first) {
            val number = try {
                c.session.begin()
            } catch (e: Exception) {
                Log.warn("session: cannot begin: $e")
                0
            }
            deliverReady(ReadyInfo(c.identity.idfm, number))
            step("remote config session") { c.remoteConfig.sessionBegan() }
        } else {
            step("remote config foreground") { c.remoteConfig.foregrounded() }
        }
    }

    /** Core thread. What is queued is sent now; `done` runs when that batch is over. */
    private fun background(done: () -> Unit) {
        val evtruck = components?.evtruck
        if (evtruck == null) {
            done()
            return
        }
        step("background flush") { evtruck.flush(done) }
    }

    private fun refreshAdvertisingId(device: DeviceInfoProvider) {
        step("advertising id") { device.refreshAdvertisingId() }
    }

    // endregion

    // region Calls

    /**
     * Runs [call] on the core thread: kept in order until the storage is up, then dispatched directly. [capped]
     * calls (`track`, `set`, `flush`) count against [pendingCap]; over it the oldest capped call is dropped. The others are
     * never dropped.
     */
    private fun submit(capped: Boolean = false, call: () -> Unit) {
        var overflow = false
        synchronized(lock) {
            if (running) {
                CoreExecutor.run(executor, call)
                return
            }
            if (capped) {
                if (pendingCapped >= pendingCap && dropOldestCapped()) {
                    if (!pendingOverflowWarned) {
                        pendingOverflowWarned = true
                        overflow = true
                    }
                } else {
                    pendingCapped += 1
                }
            }
            pending.addLast(Kept(call, capped))
        }
        if (overflow) {
            Log.warn("Magnus is not started yet: over $pendingCap track/set/flush calls are kept in memory, the oldest are dropped")
        }
    }

    /** Under `lock`. Removes the oldest capped call; false if there is none. */
    private fun dropOldestCapped(): Boolean {
        val it = pending.iterator()
        while (it.hasNext()) {
            if (it.next().capped) {
                it.remove()
                return true
            }
        }
        return false
    }

    /** [body] with the components; ignored (one warning per process) when there are none. */
    private fun withComponents(what: String, capped: Boolean = false, body: (Components) -> Unit) {
        submit(capped) {
            val c = components
            if (c == null) {
                if (!ignoredWarned) {
                    ignoredWarned = true
                    Log.warn("$what ignored: ${ignoredReason ?: "Magnus is not running"}")
                }
            } else {
                body(c)
            }
        }
    }

    /** The event time is taken now, at the public call: a call kept for a while keeps its real time. */
    fun track(event: String, params: Map<String, JsonValue>) {
        val timeMs = System.currentTimeMillis().toDouble()
        withComponents("track", capped = true) { it.evtruck.track(event, params, timeMs) }
    }

    fun set(name: String, value: JsonValue) {
        withComponents("set", capped = true) { it.evtruck.setUserProperty(name, value) }
    }

    fun setUID(uid: String?) {
        withComponents("setUID") { it.identity.uid = uid }
    }

    fun setAdjustId(id: String) {
        withComponents("setAdjustId") { c ->
            c.identity.adjustId = id
            c.evtruck.mmpIdChanged()
        }
    }

    fun setAppsFlyerId(id: String) {
        withComponents("setAppsFlyerId") { c ->
            c.identity.appsFlyerId = id
            c.evtruck.mmpIdChanged()
        }
    }

    fun setAttribution(source: String?, campaignId: String?) {
        withComponents("setAttribution") { c ->
            c.identity.attribution = Attribution(source, campaignId)
            c.remoteConfig.attributionChanged()
        }
    }

    /** The time of the public call, as `track`: the purchase events of a kept call keep it. */
    fun trackPurchase(purchase: MagnusPurchase) {
        val timeMs = System.currentTimeMillis().toDouble()
        withComponents("trackPurchase") { it.purchases.track(purchase, timeMs) }
    }

    /**
     * EvTruck only: the purchase and variant senders send every item as soon as it is queued and retry on their
     * own backoff, so a kick would be a no-op.
     */
    fun flush() {
        withComponents("flush", capped = true) { it.evtruck.flush() }
    }

    // endregion

    // region Callbacks

    fun onConfig(callback: ConfigCallback) {
        CoreExecutor.run(executor) {
            val r = configResult
            if (r != null) {
                post("config") { callback.onConfig(r.config, r.meta) }
            } else {
                configCallbacks.add(callback)
            }
        }
    }

    fun onReady(callback: ReadyCallback) {
        CoreExecutor.run(executor) {
            val info = readyInfo
            if (info != null) {
                post("ready") { callback.onReady(info) }
            } else if (!readyClosed) {
                readyCallbacks.add(callback)
            }
        }
    }

    /** Core thread. The first result is final. */
    private fun deliverConfig(r: ConfigResult) {
        if (configResult != null) return
        configResult = r
        val callbacks = ArrayList(configCallbacks)
        configCallbacks.clear()
        for (cb in callbacks) post("config") { cb.onConfig(r.config, r.meta) }
    }

    /** Core thread. The first value is final. */
    private fun deliverReady(info: ReadyInfo) {
        if (readyInfo != null) return
        readyInfo = info
        val callbacks = ArrayList(readyCallbacks)
        readyCallbacks.clear()
        for (cb in callbacks) post("ready") { cb.onReady(info) }
    }

    /** Core thread. Runs [block] on the main thread; an app callback that throws is logged and harms nothing else. */
    private fun post(what: String, block: () -> Unit) {
        val main = mainThread
        if (main == null) {
            Log.warn("$what callback not delivered: Magnus is not started")
            return
        }
        try {
            main.post(
                Runnable {
                    try {
                        block()
                    } catch (e: Exception) {
                        Log.warn("$what callback failed: $e")
                    }
                },
            )
        } catch (e: Exception) {
            Log.warn("$what callback not delivered: $e")
        }
    }

    // endregion

    /** Tests: waits for the tasks queued so far, then stops the core thread; nothing of this instance runs again. */
    fun shutdownForTesting() {
        try {
            executor.submit(Runnable { }).get(10, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.warn("core: drain before reset failed: $e")
        }
        executor.shutdownNow()
    }

    private inline fun step(what: String, body: () -> Unit) {
        try {
            body()
        } catch (e: Exception) {
            Log.warn("$what failed: $e")
        }
    }

    companion object {
        /** Cap of every durable queue (EvTruck, variants, purchases) and of the `track` / `set` / `flush` calls kept before the start. */
        const val QUEUE_CAP = 10_000
        const val PENDING_CAP = QUEUE_CAP

        // Queue directories inside the storage directory (Swift's names). FileStore escapes `.` in its file names, so
        // a name with a dot can never collide with a key's file.
        const val EVTRUCK_QUEUE_DIRECTORY = "evtruck.queue"
        const val VARIANTS_QUEUE_DIRECTORY = "variants.queue"
        const val PURCHASES_QUEUE_DIRECTORY = "purchases.queue"

        /** `session_id` is drawn in 0 until this, once per process (Swift `Int.random(in: 0...32_767)`). */
        const val SESSION_ID_BOUND = 32_768

        /** The defaults as a config with source DEFAULTS. Defaults that are null or not JSON give an empty config. */
        private fun defaultsResult(options: RemoteConfigOptions?): ConfigResult {
            var defaults: Map<String, JsonValue> = emptyMap()
            if (options != null) {
                val converted = try {
                    JsonValue.fromAny(options.defaults)
                } catch (e: Exception) {
                    null
                }
                if (converted is JsonValue.Obj) {
                    defaults = converted.value
                } else {
                    Log.warn("Mutator: remoteConfig defaults ${options.unusableDefaults()}; the config is empty")
                }
            }
            return ConfigResult(
                MagnusConfig(Normalize.run(emptyMap(), defaults)),
                ConfigMeta(ConfigMeta.Source.DEFAULTS, emptyList()),
            )
        }
    }
}
