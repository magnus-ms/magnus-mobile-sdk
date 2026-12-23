package ms.magnus.sdk.evtruck

import ms.magnus.sdk.core.MagnusVersion
import ms.magnus.sdk.core.Backoff
import ms.magnus.sdk.core.Cancellable
import ms.magnus.sdk.core.DeviceInfoProvider
import ms.magnus.sdk.core.FileQueue
import ms.magnus.sdk.core.HttpClient
import ms.magnus.sdk.core.HttpError
import ms.magnus.sdk.core.HttpRequest
import ms.magnus.sdk.core.HttpResult
import ms.magnus.sdk.core.Identity
import ms.magnus.sdk.core.Js
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.KeyValueStore
import ms.magnus.sdk.core.LocalUserProps
import ms.magnus.sdk.core.Log
import ms.magnus.sdk.core.Scheduler
import ms.magnus.sdk.core.getJson
import ms.magnus.sdk.core.putJson

/**
 * EvTruck analytics collector: `@magnus-ms/react-native-evtruck` 11.0.0 semantics with the refinements of the
 * Magnus Web SDK.
 *
 * - Events and user properties go to a durable [FileQueue], one JSON item per file:
 *   `{"kind":"event","event_name","event_time_ms","event_params"}` or `{"kind":"prop","name","value"}`.
 *   An item over 32 768 bytes (JSON, UTF-8) is dropped with a warning. The local counters and props (Mutator) are
 *   updated only for an item that was queued.
 * - A tick every 4 s takes up to 100 items / 32 768 bytes, splits them into an events part
 *   (`POST /collector/event`) and a user-properties part (`POST /collector/user-property`) and sends both at once.
 *   The batch header (ids, versions, `session_id`) is built at send time.
 * - At-least-once: each part's items are removed only after its 2xx, or after a permanent rejection
 *   ([HttpError.isPermanent], dropped with a warning). Any other failure keeps them and backs off
 *   ([Backoff.delay]); a batch without failures resets the counter. An oldest item that cannot be read now
 *   ([FileQueue.peek]) is kept and counts as a failure for the backoff.
 * - One send at a time: the next tick waits for both parts.
 * - User properties: only the difference with the last set the server accepted (`evtruck/user_properties`,
 *   updated after a 2xx of the properties part) is sent. The set includes the device props as `__<name>__`,
 *   `__sdk_version__` and `__sdk_name__`.
 * - `mmpIdTimeoutMs > 0` and no Adjust / AppsFlyer id stored at [start]: the first send waits for [mmpIdChanged]
 *   (with an id stored) or the timeout, whichever comes first.
 *
 * Not thread-safe: core thread only; HTTP completions must arrive there too.
 */
internal class EvTruck(
    private val token: String,
    private val store: KeyValueStore,
    private val queue: FileQueue,
    private val http: HttpClient,
    private val scheduler: Scheduler,
    private val identity: Identity,
    private val device: DeviceInfoProvider,
    private val userProps: LocalUserProps,
    private val sessionId: Int,
    private val mmpIdTimeoutMs: Long,
) {
    private var started = false
    private var inFlight = false
    private var failures = 0
    private var flushRequested = false
    private var flushWaiters = ArrayList<() -> Unit>()
    private var timer: Cancellable? = null
    private var waitingForMmpId = false
    private var mmpTimer: Cancellable? = null

    /** Writes `__last_session__` and starts the send cycle: the first tick in 4 s, or at the end of the MMP id wait. */
    fun start() {
        if (started) {
            Log.warn("EvTruck: start called twice, ignored")
            return
        }
        started = true
        setUserProperty("__last_session__", JsonValue.Str(Js.string(JsonValue.Number(nowMs()))))
        if (mmpIdTimeoutMs > 0 && !hasMmpId) {
            waitingForMmpId = true
            mmpTimer = scheduler.after(mmpIdTimeoutMs / 1000.0) { endMmpIdWait() }
        } else {
            schedule(INTERVAL)
        }
    }

    /**
     * Queues an event and counts it for Mutator's `performed_events`. Empty name or oversized item: warning, no-op.
     * [timeMs]: when the event happened (ms since 1970; the facade passes the time of the public call, which may
     * have been kept for a while before the SDK started); `null` is now. Stored as whole milliseconds.
     */
    fun track(event: String, params: Map<String, JsonValue>, timeMs: Double? = null) {
        if (event.isEmpty()) {
            Log.warn("EvTruck: empty event name, event ignored")
            return
        }
        val item = JsonValue.Obj(
            linkedMapOf(
                "kind" to JsonValue.Str("event"),
                "event_name" to JsonValue.Str(event),
                "event_time_ms" to JsonValue.Number(if (timeMs != null) Math.floor(timeMs) else nowMs()),
                "event_params" to JsonValue.Obj(params),
            ),
        )
        if (!enqueue(item, "event $event")) return
        userProps.increment(event)
    }

    /**
     * Queues a user property and writes it to the local props (Mutator segments).
     * Sent as a string: numbers as JS `String(n)`, `Bool` -> "true"/"false", `null` -> "".
     * Locally numbers stay numbers, the rest is stored as sent (as RN's user-props does).
     * Object or array value, non-finite number, empty name or oversized item: warning, `false`.
     */
    fun setUserProperty(name: String, value: JsonValue): Boolean {
        if (name.isEmpty()) {
            Log.warn("EvTruck: empty user property name, ignored")
            return false
        }
        val wire: String
        val local: JsonValue
        when (value) {
            is JsonValue.Str -> {
                wire = value.value
                local = value
            }
            is JsonValue.Number -> {
                if (value.value.isNaN() || value.value.isInfinite()) {
                    Log.warn("EvTruck: user property $name with a non-finite number is not supported, ignored")
                    return false
                }
                wire = Js.string(value)
                local = value
            }
            is JsonValue.Bool -> {
                wire = if (value.value) "true" else "false"
                local = JsonValue.Str(wire)
            }
            JsonValue.Null -> {
                wire = ""
                local = JsonValue.Str("")
            }
            is JsonValue.Obj, is JsonValue.Arr -> {
                Log.warn("EvTruck: user property $name with an object or array value is not supported, ignored")
                return false
            }
        }
        val item = JsonValue.Obj(
            linkedMapOf("kind" to JsonValue.Str("prop"), "name" to JsonValue.Str(name), "value" to JsonValue.Str(wire)),
        )
        if (!enqueue(item, "user property $name")) return false
        userProps.set(name, local)
        return true
    }

    /**
     * Sends now (app going to background), also during a backoff. While a batch is in flight the next one goes
     * right after it completes without a failure. No-op before [start] and during the MMP id wait.
     * [completion] (core thread, exactly once per call) runs when the batch in flight, or the one this call starts,
     * finishes (success, permanent drop, or failure with the backoff scheduled); at once when there is nothing to
     * send, before [start] or during the MMP id wait.
     */
    fun flush(completion: (() -> Unit)? = null) {
        if (!started || waitingForMmpId) {
            completion?.invoke()
            return
        }
        if (completion != null) flushWaiters.add(completion)
        if (inFlight) {
            flushRequested = true
            return
        }
        tick()
        if (!inFlight) runFlushWaiters()
    }

    private fun runFlushWaiters() {
        val waiters = flushWaiters
        flushWaiters = ArrayList()
        for (w in waiters) {
            try {
                w()
            } catch (e: Exception) {
                Log.warn("EvTruck: flush completion failed: $e")
            }
        }
    }

    /** An Adjust or AppsFlyer id was set: ends the MMP id wait at once. Later batches pick the ids up anyway. */
    fun mmpIdChanged() {
        if (!waitingForMmpId || !hasMmpId) return
        endMmpIdWait()
    }

    // Send cycle

    private val hasMmpId: Boolean get() = identity.adjustId != null || identity.appsFlyerId != null

    private fun endMmpIdWait() {
        if (!waitingForMmpId) return
        waitingForMmpId = false
        mmpTimer?.cancel()
        mmpTimer = null
        tick()
    }

    private fun schedule(seconds: Double) {
        timer?.cancel()
        timer = scheduler.after(seconds) { tick() }
    }

    private fun tick() {
        if (!started || waitingForMmpId || inFlight) return
        timer?.cancel()
        timer = null
        try {
            tickBody()
        } finally {
            // Whatever happened (an exception from the disk or store included), the cycle never stays without a
            // timer unless a send is in flight, whose completion schedules the next one.
            if (!inFlight && timer == null) schedule(INTERVAL)
        }
    }

    private fun tickBody() {
        if (queue.count <= 0) {
            schedule(INTERVAL)
            return
        }
        val items = queue.peek(MAX_BATCH_ITEMS, MAX_BATCH_BYTES)
        if (items.isEmpty() && queue.count > 0) {
            // The oldest item cannot be read now: it is kept, and the next try backs off like a failed send
            // (never the immediate re-tick of a backlog).
            batchFinished(true)
            return
        }
        val events = ArrayList<JsonValue>()
        val eventIds = ArrayList<Long>()
        val props = ArrayList<Pair<String, JsonValue>>()
        val propIds = ArrayList<Long>()
        val bad = ArrayList<Long>()
        for (item in items) {
            val o = (JsonValue.parse(String(item.data, Charsets.UTF_8)) as? JsonValue.Obj)?.value
            if (o == null) {
                bad.add(item.id)
                continue
            }
            when ((o["kind"] as? JsonValue.Str)?.value) {
                "event" -> {
                    val name = o["event_name"] as? JsonValue.Str
                    val time = o["event_time_ms"]
                    if (name == null || time == null) {
                        bad.add(item.id)
                        continue
                    }
                    events.add(
                        JsonValue.Obj(
                            linkedMapOf(
                                "event_name" to name,
                                "event_time_ms" to time,
                                "event_params" to (o["event_params"] ?: JsonValue.Obj(emptyMap())),
                            ),
                        ),
                    )
                    eventIds.add(item.id)
                }
                "prop" -> {
                    val name = o["name"] as? JsonValue.Str
                    val value = o["value"]
                    if (name == null || value == null) {
                        bad.add(item.id)
                        continue
                    }
                    props.add(Pair(name.value, value))
                    propIds.add(item.id)
                }
                else -> bad.add(item.id)
            }
        }
        if (bad.isNotEmpty()) {
            Log.warn("EvTruck: dropping ${bad.size} undecodable queue item(s)")
            queue.remove(bad)
        }
        send(events, eventIds, props, propIds)
    }

    private class Part(
        val ids: List<Long>,
        val request: HttpRequest,
        val what: String,
        val onAccepted: (() -> Unit)?,
    )

    private class BatchState(var remaining: Int) {
        var failed = false
    }

    private fun send(
        events: List<JsonValue>,
        eventIds: List<Long>,
        props: List<Pair<String, JsonValue>>,
        propIds: List<Long>,
    ) {
        // Read once per send, on the core thread: the provider may do an IPC on each access.
        val deviceProps = device.props
        val header = makeHeader(deviceProps)
        val parts = ArrayList<Part>()

        if (events.isNotEmpty()) {
            parts.add(Part(eventIds, makeRequest(EVENT_URL, header, "events", JsonValue.Arr(events)), "events", null))
        }

        if (props.isNotEmpty()) {
            val stored = (store.getJson(ACCEPTED_PROPS_KEY) as? JsonValue.Obj)?.value ?: emptyMap()
            val up = LinkedHashMap<String, JsonValue>()
            for (p in props) up[p.first] = p.second
            for ((k, v) in deviceProps) up["__${k}__"] = JsonValue.Str(v)
            up["__sdk_version__"] = JsonValue.Str(MagnusVersion.CURRENT)
            up["__sdk_name__"] = JsonValue.Str(MagnusVersion.SDK_NAME)
            val diff = LinkedHashMap<String, JsonValue>()
            for ((k, v) in up) {
                val old = stored[k]
                if (old == null || !Js.strictEquals(old, v)) diff[k] = v
            }
            val full = LinkedHashMap(stored)
            full.putAll(up)
            if (diff.isEmpty()) {
                // Nothing new for the server: the items are consumed without a request.
                store.putJson(JsonValue.Obj(full), ACCEPTED_PROPS_KEY)
                queue.remove(propIds)
            } else {
                parts.add(
                    Part(
                        propIds,
                        makeRequest(PROPS_URL, header, "user_properties", JsonValue.Obj(diff)),
                        "user properties",
                    ) { store.putJson(JsonValue.Obj(full), ACCEPTED_PROPS_KEY) },
                )
            }
        }

        if (parts.isEmpty()) {
            batchFinished(false)
            return
        }
        Log.debug("EvTruck: sending ${events.size} event(s), ${props.size} user propert(ies)")
        inFlight = true
        val batch = BatchState(parts.size)
        for (part in parts) {
            var completed = false
            val complete = { result: HttpResult ->
                if (!completed) {
                    completed = true
                    try {
                        handle(part, result, batch)
                    } finally {
                        batch.remaining -= 1
                        if (batch.remaining == 0) batchFinished(batch.failed)
                    }
                }
            }
            try {
                http.send(part.request, complete)
            } catch (e: Throwable) {
                Log.warn("EvTruck: ${part.what} request failed to start: $e")
                complete(HttpResult.Failure(HttpError.Transport("cannot start: $e")))
            }
        }
    }

    private fun handle(part: Part, result: HttpResult, batch: BatchState) {
        when (result) {
            is HttpResult.Success -> {
                // A failure while committing keeps the items: they are sent again (at-least-once).
                try {
                    part.onAccepted?.invoke()
                    queue.remove(part.ids)
                } catch (e: Exception) {
                    batch.failed = true
                    throw e
                }
            }
            is HttpResult.Failure -> {
                if (result.error.isPermanent) {
                    Log.warn("EvTruck: ${part.what} rejected by the server (${result.error}), ${part.ids.size} item(s) dropped")
                    queue.remove(part.ids)
                } else {
                    Log.debug("EvTruck: ${part.what} not sent (${result.error}), will retry")
                    batch.failed = true
                }
            }
        }
    }

    private fun batchFinished(failed: Boolean) {
        inFlight = false
        val flushNow = flushRequested
        flushRequested = false
        if (failed) {
            failures += 1
            schedule(Backoff.delay(failures))
        } else {
            failures = 0
            // A requested flush or a backlog of a full batch or more goes out right away (the backlog rule is
            // the Magnus Web SDK's), otherwise wait for the tick.
            schedule(if (flushNow || queue.count >= MAX_BATCH_ITEMS) 0.0 else INTERVAL)
        }
        runFlushWaiters()
    }

    private fun makeHeader(deviceProps: Map<String, String>): Map<String, JsonValue> {
        val header = LinkedHashMap<String, JsonValue>()
        header["platform"] = JsonValue.Str(MagnusVersion.PLATFORM)
        header["idfm"] = JsonValue.Str(identity.idfm)
        header["idfa"] = JsonValue.Str(device.idfa())
        header["idfv"] = JsonValue.Str(device.idfv())
        header["uid"] = identity.uid?.let { JsonValue.Str(it) } ?: JsonValue.Null
        header["adjust_uid"] = JsonValue.Str(identity.adjustId ?: "")
        header["app_version"] = JsonValue.Str(deviceProps["app_version"] ?: "")
        header["os_version"] = JsonValue.Str(deviceProps["os_version"] ?: "")
        header["sdk_version"] = JsonValue.Str(MagnusVersion.CURRENT)
        header["session_id"] = JsonValue.Number(sessionId.toDouble())
        // Sent only once set: whether the collector accepts the field is still an open question.
        identity.appsFlyerId?.let { header["appsflyer_uid"] = JsonValue.Str(it) }
        return header
    }

    private fun makeRequest(url: String, header: Map<String, JsonValue>, key: String, payload: JsonValue): HttpRequest {
        val body = LinkedHashMap(header)
        body[key] = payload
        return HttpRequest(
            "POST",
            url,
            linkedMapOf(
                "Authorization" to "Bearer $token",
                "Content-Type" to "application/json",
                "Accept" to "application/json",
            ),
            JsonValue.Obj(body).toJson().toByteArray(Charsets.UTF_8),
            REQUEST_TIMEOUT_MS,
        )
    }

    /**
     * `false` when the item is not in the queue (too large, or the write failed): the caller then leaves the local
     * counters and props alone, so Mutator never segments on something the server will not get.
     */
    private fun enqueue(item: JsonValue, what: String): Boolean {
        val data = item.toJson().toByteArray(Charsets.UTF_8)
        if (data.size > MAX_ITEM_BYTES) {
            Log.warn("EvTruck: $what dropped, larger than $MAX_ITEM_BYTES bytes")
            return false
        }
        // `FileQueue.enqueue` logs a failed write.
        return queue.enqueue(data)
    }

    /** Whole milliseconds, like JS `Date.now()`. */
    private fun nowMs(): Double = Math.floor(scheduler.now())

    companion object {
        const val INTERVAL = 4.0
        const val MAX_BATCH_ITEMS = 100
        const val MAX_BATCH_BYTES = 32_768
        const val MAX_ITEM_BYTES = 32_768
        const val ACCEPTED_PROPS_KEY = "evtruck/user_properties"
        private const val EVENT_URL = "https://evtruck.magnus.ms/collector/event"
        private const val PROPS_URL = "https://evtruck.magnus.ms/collector/user-property"
        private const val REQUEST_TIMEOUT_MS = 30_000
    }
}
