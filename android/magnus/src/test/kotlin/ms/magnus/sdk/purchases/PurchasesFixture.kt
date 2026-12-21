package ms.magnus.sdk.purchases

import java.io.File
import java.net.URI
import ms.magnus.sdk.core.FileQueue
import ms.magnus.sdk.core.HttpError
import ms.magnus.sdk.core.HttpRequest
import ms.magnus.sdk.core.HttpResult
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.support.Harness
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.harness
import ms.magnus.sdk.support.tempDir
import ms.magnus.sdk.support.testPurchase

/** Purchases wired to the EvTruck harness fakes; its queue lives in [dir]. */
internal class PFix(val h: Harness = harness()) {
    val dir = File(tempDir(), "purchases")
    var purchases: Purchases = make()

    fun make(store: ms.magnus.sdk.core.KeyValueStore = h.store, queue: FileQueue = FileQueue(dir, 10_000)): Purchases =
        Purchases("TOKEN", store, queue, h.http, h.sched, h.identity, h.device, h.ev)

    fun remake(): Purchases {
        purchases = make()
        return purchases
    }

    val subTruckRequests: List<HttpRequest> get() = h.http.requests.filter { URI(it.url).host == "subtruck.magnus.ms" }
    val queueCount: Int get() = FileQueue(dir, 10_000).count

    class Event(val name: String, val params: Map<String, JsonValue>)

    val events: List<Event>
        get() = h.queuedItems.filter { it["kind"] == JsonValue.Str("event") }.map {
            Event((it["event_name"] as JsonValue.Str).value, (it["event_params"] as JsonValue.Obj).value)
        }

    fun bodyOf(r: HttpRequest?): JsonValue? = r?.body?.let { JsonValue.parse(String(it, Charsets.UTF_8)) }
    fun bodyText(r: HttpRequest?): String? = r?.body?.let { String(it, Charsets.UTF_8) }

    companion object {
        fun fail(code: Int): HttpResult = HttpResult.Failure(HttpError.Status(code))
    }
}

internal fun sub(id: String = "GPA.2000001", token: String = "tok-1") =
    testPurchase(id, "pro.month", token, 9.99, "USD", true)
