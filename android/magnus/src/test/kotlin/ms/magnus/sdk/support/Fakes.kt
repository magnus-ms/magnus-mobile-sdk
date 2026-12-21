package ms.magnus.sdk.support

import ms.magnus.sdk.core.AppLifecycle
import ms.magnus.sdk.core.Cancellable
import ms.magnus.sdk.core.DeviceInfoProvider
import ms.magnus.sdk.core.FileQueue
import ms.magnus.sdk.core.HttpClient
import ms.magnus.sdk.core.HttpRequest
import ms.magnus.sdk.core.HttpResult
import ms.magnus.sdk.core.Identity
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.LocalUserProps
import ms.magnus.sdk.core.KeyValueStore
import ms.magnus.sdk.core.LogSink
import ms.magnus.sdk.core.MainThread
import ms.magnus.sdk.core.Scheduler
import ms.magnus.sdk.evtruck.EvTruck
import java.io.File
import java.net.URI
import java.util.UUID

/** New empty directory under the system temp folder (tests that use a TemporaryFolder pass its root instead). */
internal fun tempDir(): File {
    val dir = File(System.getProperty("java.io.tmpdir"), "magnus-tests-${UUID.randomUUID()}")
    dir.mkdirs()
    return dir
}

internal class InMemoryStore : KeyValueStore {
    val storage = HashMap<String, ByteArray>()
    override fun data(key: String): ByteArray? = storage[key]
    override fun set(data: ByteArray?, key: String) {
        if (data == null) storage.remove(key) else storage[key] = data
    }
}

/**
 * Deterministic scheduler: [advance] runs due work synchronously in due-time order, including work scheduled by
 * work while the window is still open.
 */
internal class ManualScheduler(var time: Double = 1_700_000_000_000.0) : Scheduler {
    private class Task(val id: Int, val due: Double, val work: () -> Unit)

    private var seq = 0
    private val tasks = ArrayList<Task>()

    override fun now(): Double = time

    override fun after(seconds: Double, work: () -> Unit): Cancellable {
        seq += 1
        val id = seq
        tasks.add(Task(id, time + maxOf(0.0, seconds) * 1000, work))
        return object : Cancellable {
            override fun cancel() {
                tasks.removeAll { it.id == id }
            }
        }
    }

    fun advance(seconds: Double) {
        val end = time + seconds * 1000
        while (true) {
            val next = tasks.filter { it.due <= end }.minWithOrNull(compareBy({ it.due }, { it.id })) ?: break
            tasks.removeAll { it.id == next.id }
            time = maxOf(time, next.due)
            next.work()
        }
        time = end
    }

    val pendingCount: Int get() = tasks.size

    /**
     * The process that scheduled the pending work is gone: its timers never fire. Clears every pending task, so it
     * assumes no other started component shares this scheduler.
     */
    fun dropPending() = tasks.clear()
}

/** Keeps posted work until [drain]. */
internal class QueuedMainThread : MainThread {
    private val queue = ArrayList<Runnable>()
    val pendingCount: Int get() = queue.size
    override fun post(runnable: Runnable) {
        queue.add(runnable)
    }

    fun drain() {
        while (queue.isNotEmpty()) queue.removeAt(0).run()
    }
}

/** Records what the SDK logs. */
internal class CapturingLogSink : LogSink {
    val warnings = java.util.Collections.synchronizedList(ArrayList<String>())
    val debugs = java.util.Collections.synchronizedList(ArrayList<String>())
    override fun warn(message: String) {
        warnings.add(message)
    }

    override fun debug(message: String) {
        debugs.add(message)
    }
}

/** Records requests and holds each completion until [respond] is called, so a request can stay "in flight". */
internal class FakeHTTP : HttpClient {
    val requests = ArrayList<HttpRequest>()
    private val completions = ArrayList<((HttpResult) -> Unit)?>()

    override fun send(request: HttpRequest, completion: (HttpResult) -> Unit) {
        requests.add(request)
        completions.add(completion)
    }

    /** Completes request [index] (each request can be answered once). */
    fun respond(index: Int, result: HttpResult) {
        val c = completions.getOrNull(index)
        if (c == null) {
            org.junit.Assert.fail("FakeHTTP: no pending request #$index")
            return
        }
        completions[index] = null
        c(result)
    }

    /** Indices of requests not answered yet, oldest first. */
    val pending: List<Int> get() = completions.indices.filter { completions[it] != null }

    /** Answers every request pending at the moment of the call, oldest first. */
    fun respondAll(result: HttpResult) {
        for (i in pending) respond(i, result)
    }

    /** Parsed JSON bodies of the requests sent to [path], in send order. */
    fun bodies(path: String): List<JsonValue> =
        requests.filter { pathOf(it) == path }.mapNotNull { r -> r.body?.let { JsonValue.parse(String(it, Charsets.UTF_8)) } }

    /** Indices of the requests sent to [path]. */
    fun indices(path: String): List<Int> = requests.indices.filter { pathOf(requests[it]) == path }

    fun pathOf(r: HttpRequest): String = URI(r.url).path
}

/** A 200 response with an empty JSON object. */
internal val http200: HttpResult = HttpResult.Success("{}".toByteArray(Charsets.UTF_8))

internal class FakeDevice : DeviceInfoProvider {
    var idfaValue = ""
    override fun idfa(): String = idfaValue
    override fun idfv(): String = "IDFV"
    override val props: MutableMap<String, String> = linkedMapOf(
        "app_version" to "1.2.3",
        "os_version" to "14",
        "device_type" to "phone",
        "device_vendor" to "Google",
        "device_model" to "Pixel 8",
        "device_vid" to "shiba",
        "device_locale" to "en",
        "device_country" to "US",
    )

    /** How many times the SDK asked for a fresh advertising id. */
    @Volatile
    var refreshes = 0

    override fun refreshAdvertisingId() {
        refreshes += 1
    }
}

/** EvTruck wired to fakes: token "TOKEN", sessionId 42, queue in a fresh temp directory. */
internal class Harness(mmpIdTimeoutMs: Long) {
    val store = InMemoryStore()
    val http = FakeHTTP()
    val sched = ManualScheduler()
    val device = FakeDevice()
    val identity = Identity(store)
    val userProps = LocalUserProps(store)
    val queueDir = File(tempDir(), "evtruck")
    val queue = FileQueue(queueDir, 10_000)
    val ev = EvTruck("TOKEN", store, queue, http, sched, identity, device, userProps, 42, mmpIdTimeoutMs)

    /** Items currently on disk in the EvTruck queue, read through a fresh [FileQueue] (as after a restart). */
    val queuedItems: List<JsonValue>
        get() = FileQueue(queueDir, 10_000).peek(Int.MAX_VALUE, Int.MAX_VALUE)
            .mapNotNull { JsonValue.parse(String(it.data, Charsets.UTF_8)) }

    val queuedEventNames: List<String>
        get() = queuedItems.filter { it["kind"] == JsonValue.Str("event") }
            .mapNotNull { (it["event_name"] as? JsonValue.Str)?.value }

    /** Queued user properties by name (a later item wins). */
    val queuedProps: Map<String, JsonValue>
        get() {
            val out = LinkedHashMap<String, JsonValue>()
            for (item in queuedItems) {
                if (item["kind"] != JsonValue.Str("prop")) continue
                val name = (item["name"] as? JsonValue.Str)?.value ?: continue
                val value = item["value"] ?: continue
                out[name] = value
            }
            return out
        }
}

internal fun harness(mmpIdTimeoutMs: Long = 0): Harness = Harness(mmpIdTimeoutMs)

internal fun JsonValue?.items(): List<JsonValue> = (this as? JsonValue.Arr)?.value ?: emptyList()

/** Lifecycle driven by hand: `first` is true exactly once. [background] counts the `done` calls in [backgroundDone]. */
internal class FakeLifecycle : AppLifecycle {
    override var onForeground: ((Boolean) -> Unit)? = null
    override var onBackground: (((() -> Unit)) -> Unit)? = null
    var started = 0
    var backgroundDone = 0
    private var seen = false

    override fun start() {
        started += 1
    }

    fun foreground() {
        val first = !seen
        seen = true
        onForeground?.invoke(first)
    }

    fun background() {
        val handler = onBackground
        if (handler == null) {
            backgroundDone += 1
            return
        }
        handler { backgroundDone += 1 }
    }
}
