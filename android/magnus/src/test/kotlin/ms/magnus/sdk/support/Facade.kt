package ms.magnus.sdk.support

import android.content.Context
import android.os.Looper
import ms.magnus.sdk.core.Core
import ms.magnus.sdk.core.Environment
import ms.magnus.sdk.Magnus
import ms.magnus.sdk.MagnusOptions
import ms.magnus.sdk.core.CoreExecutor
import ms.magnus.sdk.core.FileQueue
import ms.magnus.sdk.core.FileStore
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.StorageGate
import ms.magnus.sdk.core.SystemMainThread
import ms.magnus.sdk.core.getJson
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Storage gate under test control. `whenAvailable` and `open` run on the main thread, as the real gate. */
internal class FakeStorageGate(open: Boolean) : StorageGate {
    private var isOpen = open
    private val waiting = ArrayList<() -> Unit>()

    override fun whenAvailable(body: () -> Unit) {
        if (isOpen) body() else waiting.add(body)
    }

    fun open() {
        isOpen = true
        val w = ArrayList(waiting)
        waiting.clear()
        w.forEach { it() }
    }
}

internal fun isCoreThread(): Boolean = Thread.currentThread().name == CoreExecutor.THREAD_NAME
internal fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

/**
 * Fakes for `Magnus._startForTesting`. The SDK uses them on its core thread, so a test touches them only inside
 * [onCore]. The storage directory does not exist until the SDK writes to it. Every factory call is recorded with
 * the thread it ran on.
 */
internal class FacadeEnv(storageAvailable: Boolean = true) {
    val dir = File(tempDir(), "Magnus")
    val http = FakeHTTP()
    val sched = ManualScheduler()
    val lifecycle = FakeLifecycle()
    val device = FakeDevice()
    val gate = FakeStorageGate(storageAvailable)

    /** Replaces [gate] when set (e.g. the real `RecheckingGate` over this storage directory). */
    var customGate: StorageGate? = null

    /** What the environment answers for "is this the main process" (core thread). */
    var mainProcess: () -> Boolean = { true }

    /** What the environment answers for "does the platform trust the endpoints' certificates" (calling thread). */
    var trustsEndpoints: () -> Boolean = { true }

    private val lock = Any()
    private val calls = ArrayList<String>()
    private val built = ArrayList<Boolean>()
    private val versions = ArrayList<String?>()
    private val executors = ArrayList<Executor>()

    private fun record(name: String) {
        val thread = when {
            isCoreThread() -> "core"
            isMainThread() -> "main"
            else -> "other"
        }
        synchronized(lock) { calls.add("$name@$thread") }
    }

    /** `name@thread` of every environment factory called, in order (`thread`: core, main or other). */
    val factoryCalls: List<String> get() = synchronized(lock) { ArrayList(calls) }

    /** Whether each device info construction ran on the core thread. */
    val deviceBuiltOnCore: List<Boolean> get() = synchronized(lock) { ArrayList(built) }

    /** The `appVersion` passed to every device info construction. */
    val deviceAppVersions: List<String?> get() = synchronized(lock) { ArrayList(versions) }

    /** The executors handed to the HTTP, scheduler and lifecycle factories. */
    val executorsGiven: List<Executor> get() = synchronized(lock) { ArrayList(executors) }

    val environment: Environment
        get() = Environment(
            directory = {
                record("directory")
                dir
            },
            makeHttp = { e: ScheduledExecutorService ->
                record("http")
                synchronized(lock) { executors.add(e) }
                http
            },
            makeScheduler = { e: ScheduledExecutorService ->
                record("scheduler")
                synchronized(lock) { executors.add(e) }
                sched
            },
            makeLifecycle = { e: ScheduledExecutorService ->
                record("lifecycle")
                synchronized(lock) { executors.add(e) }
                lifecycle
            },
            makeDevice = { appVersion: String? ->
                record("device")
                synchronized(lock) {
                    built.add(isCoreThread())
                    versions.add(appVersion)
                }
                device
            },
            random = SequenceRandom(emptyList(), "facade"),
            makeGate = { _: File ->
                record("gate")
                customGate ?: gate
            },
            mainThread = SystemMainThread(),
            isMainProcess = { mainProcess() },
            platformTrustsEndpoints = { trustsEndpoints() },
        )

    /** EvTruck queue items as `kind:name` (`event:a`, `prop:p`), oldest first. Core thread only. */
    val queued: List<String>
        get() = queuedItems.mapNotNull { item ->
            when (item["kind"]) {
                JsonValue.Str("event") -> (item["event_name"] as? JsonValue.Str)?.let { "event:${it.value}" }
                JsonValue.Str("prop") -> (item["name"] as? JsonValue.Str)?.let { "prop:${it.value}" }
                else -> null
            }
        }

    /** Core thread only; read through a fresh `FileQueue`, as after a restart. */
    val queuedItems: List<JsonValue>
        get() {
            val qdir = File(dir, Core.EVTRUCK_QUEUE_DIRECTORY)
            if (!qdir.isDirectory) return emptyList()
            return FileQueue(qdir, Core.QUEUE_CAP).peek(Int.MAX_VALUE, Int.MAX_VALUE)
                .mapNotNull { JsonValue.parse(String(it.data, Charsets.UTF_8)) }
        }

    val storedIdfm: String? get() = (FileStore(dir).getJson("identity/idfm") as? JsonValue.Str)?.value

    val configRequests: List<Int> get() = http.indices("/api/v2.0/config")
    val eventRequests: List<Int> get() = http.indices("/collector/event")
}

/** Runs [body] on the SDK's core thread and waits for it (and for everything queued there before it). */
internal fun <T> onCore(body: () -> T): T = onExecutor(Magnus.core.executor, body)

internal fun <T> onExecutor(executor: ScheduledExecutorService, body: () -> T): T {
    try {
        return executor.submit(Callable { body() }).get(10, TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }
}

/** Runs everything already posted to the main thread (user callbacks, the storage gate). Main (test) thread only. */
internal fun drainMain() {
    shadowOf(Looper.getMainLooper()).idle()
}

/** Runs [body] on another thread and waits for it; a failure in it fails the test. */
internal fun onGlobal(body: () -> Unit) {
    var failure: Throwable? = null
    val t = Thread {
        try {
            body()
        } catch (e: Throwable) {
            failure = e
        }
    }
    t.start()
    t.join(10_000)
    failure?.let { throw it }
}

/**
 * `Magnus._startForTesting` with the fakes, then lets its hops run: the core thread (process check, directory), then
 * the main thread (the storage gate). The boot itself is then queued on the core thread.
 */
internal fun startFacade(
    context: Context,
    env: FacadeEnv,
    token: String = "TOKEN",
    options: MagnusOptions = testOptions(),
) {
    Magnus._startForTesting(context, token, options, env.environment)
    onCore {}
    drainMain()
}
