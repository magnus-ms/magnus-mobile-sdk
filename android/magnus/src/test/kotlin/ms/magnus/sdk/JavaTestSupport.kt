package ms.magnus.sdk

import android.content.Context
import ms.magnus.sdk.core.HttpResult
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.Log
import ms.magnus.sdk.core.LogSink
import ms.magnus.sdk.support.CapturingLogSink
import ms.magnus.sdk.support.FacadeEnv
import ms.magnus.sdk.support.drainMain
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.onCore
import ms.magnus.sdk.support.startFacade
import java.net.URI

/**
 * Java sees `internal` names mangled, so `JavaApiTest` reaches `_startForTesting` / `_resetForTesting`
 * and the fakes through these wrappers. The public calls themselves are made from Java.
 */
object JavaTestSupport {
    private var env = FacadeEnv()
    private val sink = CapturingLogSink()
    private var oldSink: LogSink = Log.sink

    /** Captures the SDK log (see [warnings]). */
    @JvmStatic
    fun setUp() {
        oldSink = Log.sink
        sink.warnings.clear()
        Log.sink = sink
        env = FacadeEnv()
    }

    @JvmStatic
    fun tearDown() {
        Magnus._resetForTesting()
        drainMain()
        Log.sink = oldSink
    }

    /** `Magnus._startForTesting` with fakes (no network, a temp directory), then the hops to core and main. */
    @JvmStatic
    fun start(context: Context, token: String, options: MagnusOptions) {
        startFacade(context, env, token, options)
        onCore {}
    }

    /** The app comes to the foreground (fake lifecycle). */
    @JvmStatic
    fun foreground() {
        onCore { env.lifecycle.foreground() }
        drainMain()
    }

    /** Advances the fake clock by [seconds] on the core thread, then delivers what reached the main thread. */
    @JvmStatic
    fun advance(seconds: Double) {
        onCore { env.sched.advance(seconds) }
        drainMain()
    }

    /** Waits for the core thread, then runs what it posted to the main thread. */
    @JvmStatic
    fun settle() {
        onCore {}
        drainMain()
    }

    /** Names of the events queued for EvTruck, oldest first. */
    @JvmStatic
    fun queuedEvents(): List<String> = onCore { env.queued.filter { it.startsWith("event:") }.map { it.removePrefix("event:") } }

    /** Names of the user properties queued for EvTruck, oldest first. */
    @JvmStatic
    fun queuedProps(): List<String> = onCore { env.queued.filter { it.startsWith("prop:") }.map { it.removePrefix("prop:") } }

    /** Hosts of every HTTP request sent so far. */
    @JvmStatic
    fun requestHosts(): List<String> = onCore { env.http.requests.map { URI(it.url).host } }

    /** Answers every pending request with 200 `{}`. */
    @JvmStatic
    fun respondAll() {
        onCore { env.http.respondAll(HttpResult.Success("{}".toByteArray(Charsets.UTF_8))) }
    }

    /** The `uid` of the last EvTruck event batch, or null (JSON null or none). */
    @JvmStatic
    fun lastEventUid(): String? =
        onCore { (env.http.bodies("/collector/event").lastOrNull()?.let { (it as? JsonValue.Obj)?.value?.get("uid") } as? JsonValue.Str)?.value }

    /** The string fields of each transaction sent to SubTruck, oldest first. */
    @JvmStatic
    fun sentTransactions(): List<Map<String, String>> = onCore {
        env.http.bodies("/api/v2/transaction/").mapNotNull { body ->
            (body["transaction"] as? JsonValue.Obj)?.value
                ?.mapNotNull { (k, v) -> (v as? JsonValue.Str)?.let { k to it.value } }
                ?.toMap()
        }
    }

    /** A string parameter of the last queued EvTruck event named [event]; null when there is none. */
    @JvmStatic
    fun eventParam(event: String, param: String): String? = onCore {
        val item = env.queuedItems.lastOrNull {
            it["kind"] == JsonValue.Str("event") && it["event_name"] == JsonValue.Str(event)
        }
        (item["event_params"][param] as? JsonValue.Str)?.value
    }

    /** The `appVersion` each device info was built with. */
    @JvmStatic
    fun deviceAppVersions(): List<String?> = env.deviceAppVersions

    @JvmStatic
    fun storedIdfm(): String? = env.storedIdfm

    /** Warnings logged since [setUp]. */
    @JvmStatic
    fun warnings(): List<String> = sink.warnings.toList()
}
