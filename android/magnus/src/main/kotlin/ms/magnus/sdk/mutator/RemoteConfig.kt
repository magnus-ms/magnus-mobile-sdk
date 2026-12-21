package ms.magnus.sdk.mutator

import ms.magnus.sdk.ConfigMeta
import ms.magnus.sdk.MagnusConfig
import ms.magnus.sdk.RemoteConfigOptions
import ms.magnus.sdk.core.Cancellable
import ms.magnus.sdk.core.DeviceInfoProvider
import ms.magnus.sdk.core.FileQueue
import ms.magnus.sdk.core.HttpClient
import ms.magnus.sdk.core.HttpError
import ms.magnus.sdk.core.HttpRequest
import ms.magnus.sdk.core.Identity
import ms.magnus.sdk.core.JavaNull
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.KeyValueStore
import ms.magnus.sdk.core.LocalUserProps
import ms.magnus.sdk.core.Log
import ms.magnus.sdk.core.QueuedItem
import ms.magnus.sdk.core.RetryingSender
import ms.magnus.sdk.core.Scheduler
import ms.magnus.sdk.core.getJson
import ms.magnus.sdk.core.putJson
import ms.magnus.sdk.evtruck.EvTruck

/** What `config` hands to the app: the typed config and where it came from. */
internal class ConfigResult(val config: MagnusConfig, val meta: ConfigMeta)

/**
 * Remote config readiness and activation.
 *
 * One activation per process, at the start of the session ([sessionBegan], the first foreground):
 * 1. a network response received in this process before the session, still younger than the ttl -> `NETWORK`
 *    (one older than the ttl is only the stale cache);
 * 2. a cache younger than the ttl (a fetch time in the future is stale) -> `CACHE`;
 * 3. otherwise the session waits for a request up to the timeout, counted from the later of the session start and
 *    the request's sending: a request still in flight from [start] gets a fresh deadline,
 *    one that failed before the session, or whose response is older than the ttl, is replaced by a new one. Its
 *    answer in time -> `NETWORK`. A failure or the deadline while the session waits: the stale cache -> `CACHE`,
 *    no cache -> defaults without experiments;
 * 4. a response after that only refreshes the cache. [foregrounded] refreshes a cache older than the ttl,
 *    into the cache only.
 *
 * While no attribution was ever stored, a request waits up to the attribution timeout for [attributionChanged],
 * at most once per install (`mutator/attribution_wait_done` is persisted when that wait ends).
 * Activation reads the attribution at activation time, as the RN module does, even when it changed while the request
 * was in flight.
 * Activation saves every assigned variant (skipped included) at once and queues the new ones (without skipped)
 * for `POST /experiment-variant` on the durable variant queue, retried with backoff until the server accepts or
 * rejects them for good.
 *
 * Defaults that are not JSON disable Mutator like a missing option: no request, no activation, empty config.
 *
 * Storage keys: `mutator/cache` (`{"token_hash", "response"}`), `mutator/fetch_time` (ms),
 * `mutator/variants` (`{"<experiment id>": <variant id> | "skipped"}`), `mutator/attribution_wait_done` (`true`).
 *
 * Not thread-safe: core thread only. [onReady] callbacks run on the calling (core) thread; [config] hands the
 * result to the main thread.
 */
internal class RemoteConfig(
    token: String,
    private val options: RemoteConfigOptions?,
    attributionTimeoutMs: Long,
    private val store: KeyValueStore,
    private val variantQueue: FileQueue,
    private val api: MutatorApi,
    http: HttpClient,
    private val scheduler: Scheduler,
    private val identity: Identity,
    private val device: DeviceInfoProvider,
    private val userProps: LocalUserProps,
    private val evtruck: EvTruck,
    private val random: RandomSource,
    /** Seam for tests: normalization is the one step of building the result that can be made to fail. */
    private val normalize: (Map<String, JsonValue>, Map<String, JsonValue>) -> Map<String, JsonValue> = Normalize::run,
) {
    private enum class Fetch { IDLE, WAITING_FOR_ATTRIBUTION, IN_FLIGHT, FINISHED }

    /** The options when they are usable (`null`: Mutator is disabled). */
    private val enabled: RemoteConfigOptions?
    private val defaults: Map<String, JsonValue>
    private val tokenHash: String = tokenHash(token)
    private val attributionTimeoutSeconds: Double = attributionTimeoutMs / 1000.0
    private val sender: RetryingSender

    private var started = false
    private var sessionStarted = false
    private var result: ConfigResult? = null
    private var callbacks = ArrayList<(ConfigResult) -> Unit>()

    /** The stored cache of this token (null: none, unreadable or another token's) and its fetch time in ms. */
    private var cache: FetchConfigResponse? = null
    private var fetchTime: Double? = null

    private var fetch = Fetch.IDLE

    /** The one attribution wait of the install has ended (persisted). */
    private var attributionWaitDone = false
    private var attributionTimer: Cancellable? = null

    /** The session's wait for the request in flight; armed only once the session has started. */
    private var deadlineTimer: Cancellable? = null

    /** The session's wait for the request in flight ended without an answer. */
    private var deadlinePassed = false

    /**
     * A response of this process that arrived before the activation. Always also [cache] (the latest response),
     * so [fetchTime] is its fetch time; dropped at the session when older than the ttl.
     */
    private var fetched: FetchConfigResponse? = null

    init {
        var usable: RemoteConfigOptions? = null
        var converted: Map<String, JsonValue> = emptyMap()
        if (options != null) {
            val value = try {
                JsonValue.fromAny(options.defaults)
            } catch (e: Exception) {
                null
            }
            if (value is JsonValue.Obj) {
                usable = options
                converted = value.value
            } else {
                // Running experiments for an app that sees an empty config would count variants nobody saw.
                Log.warn("Mutator: remoteConfig defaults ${options.unusableDefaults()}; remote config is disabled")
            }
        }
        enabled = usable
        defaults = converted

        // The body is built at send time from the frozen item, so ids set later (uid, advertising id) apply.
        sender = RetryingSender(variantQueue, http, scheduler) { item -> variantsRequest(item, api, identity, device) }
    }

    // region Commands

    /**
     * Loads the cache and starts the config request unless the cache is fresh. Sends variant reports left
     * by an earlier process.
     */
    fun start() {
        if (started) {
            Log.warn("Mutator: start called twice, ignored")
            return
        }
        started = true
        sender.kick()
        if (enabled != null) {
            cache = loadCache()
            fetchTime = if (cache == null) null else (store.getJson(FETCH_TIME_KEY) as? JsonValue.Number)?.value
            attributionWaitDone = (store.getJson(ATTRIBUTION_WAIT_DONE_KEY) as? JsonValue.Bool)?.value ?: false
        }
        if (sessionStarted) {
            sessionWillActivate()
        } else if (enabled != null && !isCacheFresh()) {
            beginFetch() // early request; the session decides how long to wait for it
        }
    }

    /** `identity.attribution` was set: ends the attribution wait of the first request. */
    fun attributionChanged() {
        if (fetch != Fetch.WAITING_FOR_ATTRIBUTION || identity.attribution == null) return
        endAttributionWait()
    }

    /**
     * The session began (first foreground): the one activation of the process happens now or when the
     * request ends.
     */
    fun sessionBegan() {
        if (sessionStarted) return
        sessionStarted = true
        if (started) sessionWillActivate()
    }

    /** Back from the background: a cache older than the ttl is refreshed, into the cache only. */
    fun foregrounded() {
        if (!started || enabled == null || result == null) return
        if (!(fetch == Fetch.IDLE || fetch == Fetch.FINISHED) || isCacheFresh()) return
        send()
    }

    /** Called once with the result, on the calling (core) thread; at once if it is already known. */
    fun onReady(cb: (ConfigResult) -> Unit) {
        val known = result
        if (known != null) {
            deliver(cb, known)
        } else {
            callbacks.add(cb)
        }
    }

    // endregion

    // region Readiness

    /** Runs once, when both [start] and [sessionBegan] have happened: activates now, or sets up the wait. */
    private fun sessionWillActivate() {
        if (enabled == null || result != null) {
            tryActivate()
            return
        }
        // Freshness is read once for this decision: a second read could fall past the ttl and leave the session
        // waiting for a request nobody sent.
        val fresh = isCacheFresh()
        val response = fetched
        val stored = cache
        if (response != null) {
            if (fresh) {
                activate(response, ConfigMeta.Source.NETWORK)
                return
            }
            // A response of this process is also `cache`, with `fetchTime` its fetch time. Older than the ttl at the
            // session (received at a background launch long before the first foreground), it is the stale cache: the
            // session requests again and waits the timeout, falling back to it.
            fetched = null
        } else if (stored != null && fresh) {
            activate(stored, ConfigMeta.Source.CACHE)
            return
        }
        when (fetch) {
            Fetch.IN_FLIGHT -> armDeadline() // an early request gets a fresh timeout from the session start
            Fetch.WAITING_FOR_ATTRIBUTION -> Unit // `send()` arms the deadline
            // No request yet (the cache was fresh at `start()` and expired since), the early one failed, or its
            // response is older than the ttl (above).
            Fetch.IDLE, Fetch.FINISHED -> beginFetch()
        }
    }

    /** Called on every answer, failure and deadline; activates when the session can stop waiting. */
    private fun tryActivate() {
        if (!started || !sessionStarted || result != null) return
        if (enabled == null) {
            finish(defaultsResult())
            return
        }
        // Here `fetched` is a response that arrived after `sessionWillActivate` decided (one from before was either
        // activated there or dropped as older than the ttl): the answer the session waited for, so NETWORK whatever
        // the ttl (even a ttl of 0).
        val response = fetched
        if (response != null) {
            activate(response, ConfigMeta.Source.NETWORK)
            return
        }
        val stored = cache
        if (stored != null && isCacheFresh()) {
            activate(stored, ConfigMeta.Source.CACHE)
            return
        }
        when (fetch) {
            Fetch.IDLE -> {
                // Not reached: `sessionWillActivate` activates or starts a request. A safety net so the session can
                // never be left waiting with no request (its `send()` arms the deadline).
                beginFetch()
                return
            }
            Fetch.WAITING_FOR_ATTRIBUTION -> return
            Fetch.IN_FLIGHT -> if (!deadlinePassed) return
            // FINISHED here is a request the session waited for (an earlier failure was replaced by
            // `sessionWillActivate`).
            Fetch.FINISHED -> Unit
        }
        // Timed out or failed.
        if (stored != null) {
            activate(stored, ConfigMeta.Source.CACHE)
        } else {
            finish(defaultsResult())
        }
    }

    private fun isCacheFresh(): Boolean {
        if (cache == null) return false
        val time = fetchTime ?: return false
        val ttl = enabled?.ttlMs ?: return false
        val age = scheduler.now() - time
        return age >= 0 && age < ttl.toDouble()
    }

    private fun finish(r: ConfigResult) {
        result = r
        deadlineTimer?.cancel()
        deadlineTimer = null
        val pending = callbacks
        callbacks = ArrayList()
        for (cb in pending) deliver(cb, r)
    }

    /** One callback never takes the others (or the core task) down. */
    private fun deliver(cb: (ConfigResult) -> Unit, r: ConfigResult) {
        try {
            cb(r)
        } catch (e: Exception) {
            Log.warn("config callback failed: $e")
        }
    }

    private fun defaultsResult(): ConfigResult = ConfigResult(
        MagnusConfig(Normalize.run(emptyMap(), defaults)),
        ConfigMeta(ConfigMeta.Source.DEFAULTS, emptyList()),
    )

    // endregion

    // region Fetch

    private fun beginFetch() {
        if (!(fetch == Fetch.IDLE || fetch == Fetch.FINISHED)) return
        if (!attributionWaitDone && attributionTimeoutSeconds > 0 && identity.attribution == null) {
            fetch = Fetch.WAITING_FOR_ATTRIBUTION
            attributionTimer = scheduler.after(attributionTimeoutSeconds) { endAttributionWait() }
            return
        }
        send()
    }

    /**
     * The attribution arrived or the wait timed out. Never waits again on this install; a process killed
     * during the wait waits again next time.
     */
    private fun endAttributionWait() {
        if (fetch != Fetch.WAITING_FOR_ATTRIBUTION) return
        attributionTimer?.cancel()
        attributionTimer = null
        attributionWaitDone = true
        store.putJson(JsonValue.Bool(true), ATTRIBUTION_WAIT_DONE_KEY)
        send()
    }

    /** The session waits the timeout from now for the request in flight. */
    private fun armDeadline() {
        val timeoutMs = enabled?.timeoutMs ?: return
        deadlineTimer?.cancel()
        deadlinePassed = false
        deadlineTimer = scheduler.after(timeoutMs / 1000.0) {
            deadlineTimer = null
            deadlinePassed = true
            tryActivate()
        }
    }

    private fun send() {
        fetch = Fetch.IN_FLIGHT
        deadlinePassed = false
        // Before the session nobody waits yet: `sessionWillActivate` arms the deadline from the session start.
        if (sessionStarted && result == null) armDeadline()
        // `source` / `campaign_id` from the stored attribution; `country` from the cache (RN
        // `Stratification.setParams({country})`); without a cache RN's initial null.
        val attribution = identity.attribution
        val stored = cache
        val country: JsonValue? = if (stored == null) JsonValue.Null else stored.countryValue
        val strat = StratParams(country, attribution?.source, attribution?.campaignId)
        api.fetchConfig(strat, REQUEST_TIMEOUT_MS) { r -> fetchEnded(r) }
    }

    private fun fetchEnded(r: FetchResult) {
        fetch = Fetch.FINISHED
        deadlineTimer?.cancel()
        deadlineTimer = null
        when (r) {
            is FetchResult.Success -> {
                val response = r.response
                val now = scheduler.now()
                cache = response
                fetchTime = now
                // Cache first: a crash between the writes leaves an older time, which only causes an extra request.
                store.putJson(storedConfig(response), CACHE_KEY)
                store.putJson(JsonValue.Number(now), FETCH_TIME_KEY)
                if (result == null) fetched = response
            }
            is FetchResult.Failure -> Log.warn("Mutator: config request failed: ${r.error}")
        }
        tryActivate()
    }

    private fun storedConfig(response: FetchConfigResponse): JsonValue = JsonValue.Obj(
        linkedMapOf("token_hash" to JsonValue.Str(tokenHash), "response" to response.toJson()),
    )

    private fun loadCache(): FetchConfigResponse? {
        if (store.data(CACHE_KEY) == null) return null
        val o = (store.getJson(CACHE_KEY) as? JsonValue.Obj)?.value
        val hash = (o?.get("token_hash") as? JsonValue.Str)?.value
        val response = o?.get("response")?.let { FetchConfigResponse.fromJson(it) }
        if (hash == null || response == null) {
            Log.warn("Mutator: cached config is unreadable, ignored")
            return null
        }
        if (hash != tokenHash) {
            Log.debug("Mutator: cached config belongs to another token, ignored")
            return null
        }
        return response
    }

    // endregion

    // region Activation

    private fun activate(config: FetchConfigResponse, source: ConfigMeta.Source) {
        val attribution = identity.attribution
        val input = ActivationInput(
            cache = config,
            deviceProps = device.props,
            userProps = userProps.all,
            idfa = device.idfa(),
            idfv = device.idfv(),
            idfm = identity.idfm,
            counters = userProps.counters,
            saved = loadSavedVariants(),
            attribution = attribution,
        )
        // Build the complete result first. Nothing is saved, queued or sent until it exists: a failure up to here
        // must not leave a variant saved or POSTed for a user who is given the defaults.
        val output: ActivationResult
        val built: ConfigResult
        try {
            output = Activation.run(input, random)
            built = ConfigResult(
                MagnusConfig(normalize(output.values, defaults)),
                ConfigMeta(source, appliedExperiments(config, output.allVariants)),
            )
        } catch (e: Exception) {
            // `InvalidJsonError` included. As in the Magnus Web SDK: never activate twice, so a failure gives the
            // defaults, not the cache.
            Log.warn("Mutator: config activation failed ($e), using the defaults")
            if (result == null) finish(defaultsResult())
            return
        }

        // The side effects. The user is about to see these variants: save them before they are reported. A failure
        // here is logged and changes nothing the app is given: the config above is what it sees.
        try {
            saveVariants(output.allVariants)
            if (output.newVariants.isNotEmpty()) {
                // The params the variants were chosen with (`Activation.run` builds the same ones).
                val strat = StratParams(config.countryValue, attribution?.source, attribution?.campaignId)
                val item = variantsItem(output.newVariants, strat).toJson().toByteArray(Charsets.UTF_8)
                if (!variantQueue.enqueue(item)) Log.warn("Mutator: the variant report could not be queued")
                sender.kick()
            }
        } catch (e: Exception) {
            Log.warn("Mutator: saving or reporting the variants failed ($e); the config is delivered anyway")
        }
        try {
            val country = (config.countryValue as? JsonValue.Str)?.value
            if (country != null && country.isNotEmpty() && country !in UNRESOLVED_GEO) {
                evtruck.setUserProperty("__geo_country__", JsonValue.Str(country))
            }
        } catch (e: Exception) {
            Log.warn("Mutator: setting the geo country failed ($e)")
        }
        // Whatever failed above, the app must still get its config and `ready`.
        finish(built)
    }

    /**
     * null: nothing saved yet (first launch). Entries are decoded one by one, so one bad entry cannot make the user
     * look new: it is dropped with a warning. An unreadable map is empty, since something was saved before.
     */
    private fun loadSavedVariants(): Map<Long, SavedVariant>? {
        if (store.data(VARIANTS_KEY) == null) return null
        val entries = (store.getJson(VARIANTS_KEY) as? JsonValue.Obj)?.value
        if (entries == null) {
            Log.warn("Mutator: saved variants are unreadable, treated as empty")
            return emptyMap()
        }
        val out = LinkedHashMap<Long, SavedVariant>()
        var dropped = 0
        for ((key, entry) in entries) {
            val id = key.toLongOrNull()
            val value = SavedVariant.fromJson(entry)
            if (id == null || value == null) {
                dropped += 1
                continue
            }
            out[id] = value
        }
        if (dropped > 0) Log.warn("Mutator: dropped $dropped unreadable saved variant(s)")
        return out
    }

    private fun saveVariants(all: Map<Long, SavedVariant>) {
        val out = LinkedHashMap<String, JsonValue>()
        for ((id, value) in all) out[id.toString()] = value.toJson()
        store.putJson(JsonValue.Obj(out), VARIANTS_KEY)
    }

    // endregion

    companion object {
        const val CACHE_KEY = "mutator/cache"
        const val FETCH_TIME_KEY = "mutator/fetch_time"
        const val VARIANTS_KEY = "mutator/variants"
        const val ATTRIBUTION_WAIT_DONE_KEY = "mutator/attribution_wait_done"

        /**
         * Idle timeout of the config request itself, milliseconds. Longer than the readiness timeout, so a late
         * response can still reach the cache.
         */
        const val REQUEST_TIMEOUT_MS = 30_000

        /** Countries the server reports when geo-IP failed, as in the Magnus Web SDK. */
        private val UNRESOLVED_GEO: Set<String> = setOf("ZZ", "XX", "T1")

        /**
         * The queue item: what is frozen at activation, `{"variants", "source", "campaign_id", "country"?}`
         * (`country` left out when undefined). Ids are added at send time.
         */
        fun variantsItem(variants: List<SelectedVariant>, strat: StratParams): JsonValue {
            val item = LinkedHashMap<String, JsonValue>()
            item["variants"] = JsonValue.Arr(variants.map { it.toJson() })
            item["source"] = strat.source?.let { JsonValue.Str(it) } ?: JsonValue.Null
            item["campaign_id"] = strat.campaignId?.let { JsonValue.Str(it) } ?: JsonValue.Null
            strat.country?.let { item["country"] = it }
            return JsonValue.Obj(item)
        }

        /** The POST for a queued item; null (the item is dropped) when it is unreadable. */
        fun variantsRequest(item: QueuedItem, api: MutatorApi, identity: Identity, device: DeviceInfoProvider): HttpRequest? {
            val o = (JsonValue.parse(String(item.data, Charsets.UTF_8)) as? JsonValue.Obj)?.value ?: return null
            val list = (o["variants"] as? JsonValue.Arr)?.value ?: return null
            val variants = ArrayList<SelectedVariant>(list.size)
            for (v in list) variants.add(SelectedVariant.fromJson(v) ?: return null)
            if (variants.isEmpty()) return null
            val strat = StratParams(
                country = o["country"],
                source = (o["source"] as? JsonValue.Str)?.value,
                campaignId = (o["campaign_id"] as? JsonValue.Str)?.value,
            )
            return api.variantsRequest(variants, strat, VariantIds(identity.idfm, device.idfa(), device.idfv(), identity.uid))
        }

        /**
         * FNV-1a 64 of the token's UTF-8, 16 hex digits: tells caches of different tokens apart without storing
         * the token. Stable across processes.
         */
        fun tokenHash(token: String): String {
            var h = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
            for (b in token.toByteArray(Charsets.UTF_8)) {
                h = h xor (b.toLong() and 0xFF)
                h *= 0x100000001b3L
            }
            val hex = java.lang.Long.toHexString(h)
            return "0".repeat(maxOf(0, 16 - hex.length)) + hex
        }
    }
}
