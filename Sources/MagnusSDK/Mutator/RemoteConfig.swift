import Foundation

/// The `remoteConfig` option of `Magnus.start`. Without it Mutator does not run and the config is empty.
public struct RemoteConfigOptions {
    /// The app's default values. Only these keys can be read from the config, coerced to the defaults' types.
    /// Values must be JSON-compatible (strings, numbers, bools, `NSNull`, arrays, dictionaries).
    /// Read after `start` returns, off the calling thread: pass values, not objects that you change later.
    public var defaults: [String: Any]
    /// Seconds the first session waits for the network when there is no fresh cache. Counted from the later of the
    /// session start (the first foreground) and the sending of the request: a request sent at `start` during a
    /// background launch still gets the full wait once the user opens the app.
    public var timeout: TimeInterval = 3
    /// Seconds a fetched config stays fresh.
    public var ttl: TimeInterval = 3600

    public init(defaults: [String: Any], timeout: TimeInterval = 3, ttl: TimeInterval = 3600) {
        self.defaults = defaults
        self.timeout = timeout
        self.ttl = ttl
    }
}

/// What `config` hands to the app: the typed config and where it came from.
struct ConfigResult: Sendable {
    let config: MagnusConfig
    let meta: ConfigMeta
}

/// Remote config readiness and activation.
///
/// One activation per process, at the start of the session (`sessionBegan`, the first foreground):
/// 1. a network response received in this process before the session, still younger than `ttl` → `network`
///    (one older than `ttl` is only the stale cache);
/// 2. a cache younger than `ttl` (a fetch time in the future is stale) → `cache`;
/// 3. otherwise the session waits for a request up to `timeout`, counted from the later of the session start and
///    the request's sending, so a background launch long before the first foreground does not leave the session
///    without a wait: a request still in flight from `start()` gets a fresh deadline, one that failed before the
///    session, or whose response is older than `ttl`, is replaced by a new one. Its answer in time → `network`.
///    A failure or the deadline while the session waits: the stale cache → `cache`, no cache → defaults without
///    experiments;
/// 4. a response after that only refreshes the cache. `foregrounded()` refreshes a cache older than `ttl`,
///    into the cache only.
///
/// While no attribution was ever stored, a request waits up to `attributionTimeout` for `attributionChanged()`,
/// at most once per install (`mutator/attribution_wait_done` is persisted when that wait ends), so an app that never
/// calls `setAttribution` for organic users does not wait on every launch.
/// Activation reads the attribution at activation time, as RN reads its module state.
/// Activation saves every assigned variant (`skipped` included) at once and queues the new ones (without `skipped`)
/// for `POST /experiment-variant` on the durable `variantQueue`, retried with backoff until the server accepts or
/// rejects them for good.
///
/// Defaults that are not JSON disable Mutator like a missing option: no request, no activation, empty config.
///
/// Storage keys: `mutator/cache` (`{"token_hash", "response"}`), `mutator/fetch_time` (ms),
/// `mutator/variants` (`{"<experiment id>": <variant id> | "skipped"}`), `mutator/attribution_wait_done` (`true`).
///
/// Not thread-safe: core queue only. `onReady` callbacks run on the calling (core) queue.
final class RemoteConfig {
    static let cacheKey = "mutator/cache"
    static let fetchTimeKey = "mutator/fetch_time"
    static let variantsKey = "mutator/variants"
    static let attributionWaitDoneKey = "mutator/attribution_wait_done"
    /// Idle timeout of the config request itself. Longer than the readiness timeout, so a late response can
    /// still reach the cache (rule 3).
    static let requestTimeout: TimeInterval = 30
    /// Countries the server reports when geo-IP failed (the Magnus Web SDK's list).
    private static let unresolvedGeo: Set<String> = ["ZZ", "XX", "T1"]

    private enum Fetch { case idle, waitingForAttribution, inFlight, finished }

    private let tokenHash: String
    private let options: RemoteConfigOptions?
    private let defaults: [String: JSONValue]
    private let attributionTimeout: TimeInterval
    private let store: KeyValueStore
    private let variantQueue: FileQueue
    private let api: MutatorAPI
    private let scheduler: Scheduler
    private let identity: Identity
    private let device: DeviceInfoProvider
    private let userProps: LocalUserProps
    private let evtruck: EvTruck
    private let random: RandomSource
    private let sender: RetryingSender

    private var started = false
    private var sessionStarted = false
    private var result: ConfigResult?
    private var callbacks: [(ConfigResult) -> Void] = []

    /// The stored cache of this token (nil: none, unreadable or another token's) and its fetch time in ms.
    private var cache: FetchConfigResponse?
    private var fetchTime: Double?

    private var fetch = Fetch.idle
    /// The one attribution wait of the install has ended (persisted).
    private var attributionWaitDone = false
    private var attributionTimer: Cancellable?
    /// The session's wait for the request in flight; armed only once the session has started.
    private var deadlineTimer: Cancellable?
    /// The session's wait for the request in flight ended without an answer.
    private var deadlinePassed = false
    /// A response of this process that arrived before the activation. Always also `cache` (the latest response),
    /// so `fetchTime` is its fetch time; dropped at the session when older than `ttl`.
    private var fetched: FetchConfigResponse?

    init(token: String, options: RemoteConfigOptions?, attributionTimeout: TimeInterval, store: KeyValueStore,
         variantQueue: FileQueue, api: MutatorAPI, http: HTTPClient, scheduler: Scheduler, identity: Identity,
         device: DeviceInfoProvider, userProps: LocalUserProps, evtruck: EvTruck, random: RandomSource) {
        tokenHash = RemoteConfig.tokenHash(token)
        self.attributionTimeout = attributionTimeout
        self.store = store
        self.variantQueue = variantQueue
        self.api = api
        self.scheduler = scheduler
        self.identity = identity
        self.device = device
        self.userProps = userProps
        self.evtruck = evtruck
        self.random = random

        if let options = options, case .object(let d)? = JSONValue(any: options.defaults) {
            self.options = options
            defaults = d
        } else {
            if options != nil {
                // Running experiments for an app that sees an empty config would count variants nobody saw.
                Log.warn("Mutator: remoteConfig defaults contain values that are not JSON; remote config is disabled")
            }
            self.options = nil
            defaults = [:]
        }

        // The body is built at send time from the frozen item, so ids set later (uid, ATT) apply.
        sender = RetryingSender(queue: variantQueue, http: http, scheduler: scheduler) { item in
            RemoteConfig.variantsRequest(item, api: api, identity: identity, device: device)
        }
    }

    deinit {
        attributionTimer?.cancel()
        deadlineTimer?.cancel()
    }

    // MARK: - Commands

    /// Core queue. Sends the variant queue now, also during a backoff; `completion` runs when the sender stops.
    func flushVariants(completion: (() -> Void)? = nil) { sender.flush(completion: completion) }

    /// Loads the cache and starts the config request unless the cache is fresh. Sends variant reports left
    /// by an earlier process.
    func start() {
        guard !started else {
            Log.warn("Mutator: start called twice, ignored")
            return
        }
        started = true
        sender.kick()
        if options != nil {
            cache = loadCache()
            fetchTime = cache == nil ? nil : store.get(RemoteConfig.fetchTimeKey, as: Double.self)
            attributionWaitDone = store.get(RemoteConfig.attributionWaitDoneKey, as: Bool.self) ?? false
        }
        if sessionStarted {
            sessionWillActivate()
        } else if options != nil, !isCacheFresh {
            beginFetch() // early request; the session decides how long to wait for it
        }
    }

    /// `identity.attribution` was set: ends the attribution wait of the first request.
    func attributionChanged() {
        guard fetch == .waitingForAttribution, identity.attribution != nil else { return }
        endAttributionWait()
    }

    /// The session began (first foreground): the one activation of the process happens now or when the
    /// request ends.
    func sessionBegan() {
        guard !sessionStarted else { return }
        sessionStarted = true
        if started { sessionWillActivate() }
    }

    /// Back from the background: a cache older than `ttl` is refreshed, into the cache only.
    func foregrounded() {
        guard started, options != nil, result != nil else { return }
        guard fetch == .idle || fetch == .finished, !isCacheFresh else { return }
        send()
    }

    /// Called once with the result; at once if it is already known.
    func onReady(_ cb: @escaping (ConfigResult) -> Void) {
        if let result = result {
            cb(result)
        } else {
            callbacks.append(cb)
        }
    }

    // MARK: - Readiness

    /// Runs once, when both `start()` and `sessionBegan()` have happened: activates now, or sets up the wait.
    private func sessionWillActivate() {
        guard options != nil, result == nil else {
            tryActivate()
            return
        }
        // Freshness is read once for this decision: a second read could fall past the ttl and leave the session
        // waiting for a request nobody sent.
        let fresh = isCacheFresh
        if let response = fetched {
            if fresh {
                activate(response, .network)
                return
            }
            // A response of this process is also `cache`, with `fetchTime` its fetch time. Older than `ttl` at the
            // session (received at a background launch long before the first foreground), it is the stale cache: the
            // session requests again and waits `timeout`, falling back to it.
            fetched = nil
        } else if let cache = cache, fresh {
            activate(cache, .cache)
            return
        }
        switch fetch {
        case .inFlight:
            armDeadline() // an early request gets a fresh `timeout` from the session start
        case .waitingForAttribution:
            break // `send()` arms the deadline
        case .idle, .finished:
            // No request yet (the cache was fresh at `start()` and expired since), the early one failed, or its
            // response is older than `ttl` (above).
            beginFetch()
        }
    }

    /// Called on every answer, failure and deadline; activates when the session can stop waiting.
    private func tryActivate() {
        guard started, sessionStarted, result == nil else { return }
        guard options != nil else {
            finish(defaultsResult())
            return
        }
        // Here `fetched` is a response that arrived after `sessionWillActivate` decided (one from before was either
        // activated there or dropped as older than `ttl`): the answer the session waited for, so `.network` whatever
        // the ttl (even `ttl` 0).
        if let response = fetched {
            activate(response, .network)
            return
        }
        if let cache = cache, isCacheFresh {
            activate(cache, .cache)
            return
        }
        switch fetch {
        case .idle:
            // Not reached: `sessionWillActivate` activates or starts a request. A safety net so the session can
            // never be left waiting with no request (its `send()` arms the deadline).
            beginFetch()
            return
        case .waitingForAttribution:
            return
        case .inFlight where !deadlinePassed:
            return
        case .inFlight, .finished:
            // `.finished` here is a request the session waited for (an earlier failure was replaced by
            // `sessionWillActivate`).
            break
        }
        // Timed out or failed.
        if let cache = cache {
            activate(cache, .cache)
        } else {
            finish(defaultsResult())
        }
    }

    private var isCacheFresh: Bool {
        guard cache != nil, let fetchTime = fetchTime, let ttl = options?.ttl else { return false }
        let age = scheduler.now() - fetchTime
        return age >= 0 && age < ttl * 1000
    }

    private func finish(_ r: ConfigResult) {
        result = r
        deadlineTimer?.cancel()
        deadlineTimer = nil
        let pending = callbacks
        callbacks = []
        pending.forEach { $0(r) }
    }

    private func defaultsResult() -> ConfigResult {
        ConfigResult(config: MagnusConfig(values: Normalize.run(values: [:], defaults: defaults)),
                     meta: ConfigMeta(source: .defaults, experiments: []))
    }

    // MARK: - Fetch

    private func beginFetch() {
        guard fetch == .idle || fetch == .finished else { return }
        if !attributionWaitDone && attributionTimeout > 0 && identity.attribution == nil {
            fetch = .waitingForAttribution
            attributionTimer = scheduler.after(attributionTimeout) { [weak self] in self?.endAttributionWait() }
            return
        }
        send()
    }

    /// The attribution arrived or the wait timed out. Never waits again on this install; a process killed
    /// during the wait waits again next time.
    private func endAttributionWait() {
        guard fetch == .waitingForAttribution else { return }
        attributionTimer?.cancel()
        attributionTimer = nil
        attributionWaitDone = true
        store.put(true, RemoteConfig.attributionWaitDoneKey)
        send()
    }

    /// The session waits `timeout` from now for the request in flight.
    private func armDeadline() {
        guard let timeout = options?.timeout else { return }
        deadlineTimer?.cancel()
        deadlinePassed = false
        deadlineTimer = scheduler.after(timeout) { [weak self] in
            guard let self = self else { return }
            self.deadlineTimer = nil
            self.deadlinePassed = true
            self.tryActivate()
        }
    }

    private func send() {
        fetch = .inFlight
        deadlinePassed = false
        // Before the session nobody waits yet: `sessionWillActivate` arms the deadline from the session start.
        if sessionStarted && result == nil { armDeadline() }
        // `source` / `campaign_id` from the stored attribution; `country` from the cache (RN
        // `Stratification.setParams({country})`); without a cache RN's initial null.
        let attribution = identity.attribution
        let country: JSONValue? = cache == nil ? .null : cache?.countryValue
        let strat = StratParams(countryValue: country, source: attribution?.source, campaignId: attribution?.campaignId)
        api.fetchConfig(strat, timeout: RemoteConfig.requestTimeout) { [weak self] r in self?.fetchEnded(r) }
    }

    private func fetchEnded(_ r: Result<FetchConfigResponse, HTTPError>) {
        fetch = .finished
        deadlineTimer?.cancel()
        deadlineTimer = nil
        switch r {
        case .success(let response):
            let now = scheduler.now()
            cache = response
            fetchTime = now
            // Cache first: a crash between the writes leaves an older time, which only causes an extra request.
            store.put(StoredConfig(tokenHash: tokenHash, response: response), RemoteConfig.cacheKey)
            store.put(now, RemoteConfig.fetchTimeKey)
            if result == nil { fetched = response }
        case .failure(let error):
            Log.warn("Mutator: config request failed: \(error)")
        }
        tryActivate()
    }

    private func loadCache() -> FetchConfigResponse? {
        guard store.data(RemoteConfig.cacheKey) != nil else { return nil }
        guard let stored = store.get(RemoteConfig.cacheKey, as: StoredConfig.self) else {
            Log.warn("Mutator: cached config is unreadable, ignored")
            return nil
        }
        guard stored.tokenHash == tokenHash else {
            Log.debug("Mutator: cached config belongs to another token, ignored")
            return nil
        }
        return stored.response
    }

    // MARK: - Activation

    private func activate(_ config: FetchConfigResponse, _ source: ConfigMeta.Source) {
        let attribution = identity.attribution
        let input = ActivationInput(
            cache: config, deviceProps: device.props, userProps: userProps.all,
            idfa: device.idfa(), idfv: device.idfv(), idfm: identity.idfm,
            counters: userProps.counters, saved: loadSavedVariants(), attribution: attribution)
        let output: ActivationResult
        do {
            output = try Activation.run(input, random: random)
        } catch {
            // As in the Magnus Web SDK: never activate twice, so a failure gives the defaults, not the cache.
            Log.warn("Mutator: config activation failed (\(error)), using the defaults")
            finish(defaultsResult())
            return
        }

        // The user is about to see these variants: save them before anything else.
        saveVariants(output.allVariants)
        if !output.newVariants.isEmpty {
            // The params the variants were chosen with (`Activation.run` builds the same ones).
            let strat = StratParams(countryValue: config.countryValue, source: attribution?.source,
                                    campaignId: attribution?.campaignId)
            variantQueue.enqueue(RemoteConfig.variantsItem(output.newVariants, strat).jsonData())
            sender.kick()
        }
        if case .string(let country)? = config.countryValue, !country.isEmpty,
           !RemoteConfig.unresolvedGeo.contains(country) {
            evtruck.setUserProperty("__geo_country__", .string(country))
        }
        finish(ConfigResult(
            config: MagnusConfig(values: Normalize.run(values: output.values, defaults: defaults)),
            meta: ConfigMeta(source: source, experiments: appliedExperiments(config, output.allVariants))))
    }

    /// nil: nothing saved yet (first launch). Entries are decoded one by one, so one bad entry does not make this look
    /// like a first launch: it is dropped with a warning; an unreadable map is `[:]`, since something was saved before.
    private func loadSavedVariants() -> [Int: SavedVariant]? {
        guard store.data(RemoteConfig.variantsKey) != nil else { return nil }
        guard let entries = store.get(RemoteConfig.variantsKey, as: [String: SavedEntry].self) else {
            Log.warn("Mutator: saved variants are unreadable, treated as empty")
            return [:]
        }
        var out: [Int: SavedVariant] = [:]
        var dropped = 0
        for (key, entry) in entries {
            guard let id = Int(key), let value = entry.value else {
                dropped += 1
                continue
            }
            out[id] = value
        }
        if dropped > 0 { Log.warn("Mutator: dropped \(dropped) unreadable saved variant(s)") }
        return out
    }

    private func saveVariants(_ all: [Int: SavedVariant]) {
        var out: [String: SavedVariant] = [:]
        for (id, value) in all { out[String(id)] = value }
        store.put(out, RemoteConfig.variantsKey)
    }

    // MARK: - Variant reports

    /// The queue item: what is frozen at activation, `{"variants", "source", "campaign_id", "country"?}`
    /// (`country` left out when undefined). Ids are added at send time.
    static func variantsItem(_ variants: [SelectedVariant], _ strat: StratParams) -> JSONValue {
        var item: [String: JSONValue] = [
            "variants": .array(variants.map {
                .object(["experiment_id": .number(Double($0.experimentId)),
                         "variant_id": .number(Double($0.variantId))])
            }),
            "source": strat.source.map { .string($0) } ?? .null,
            "campaign_id": strat.campaignId.map { .string($0) } ?? .null,
        ]
        if let country = strat.country { item["country"] = country }
        return .object(item)
    }

    /// The POST for a queued item; nil (the item is dropped) when it is unreadable.
    static func variantsRequest(_ item: QueuedItem, api: MutatorAPI, identity: Identity,
                                device: DeviceInfoProvider) -> HTTPRequest? {
        guard case .object(let o)? = JSONValue.parse(item.data), let list = o["variants"],
              let variants = try? JSONDecoder().decode([SelectedVariant].self, from: list.jsonData()),
              !variants.isEmpty else { return nil }
        func string(_ v: JSONValue?) -> String? {
            if case .string(let s)? = v { return s }
            return nil
        }
        let strat = StratParams(countryValue: o["country"], source: string(o["source"]),
                                campaignId: string(o["campaign_id"]))
        return api.variantsRequest(variants, strat: strat,
                                   ids: (idfm: identity.idfm, idfa: device.idfa(), idfv: device.idfv(),
                                         uid: identity.uid))
    }

    // MARK: - Token hash

    /// FNV-1a 64 of the token's UTF-8, 16 hex digits: tells caches of different tokens apart without storing
    /// the token. Stable across processes (unlike `hashValue`).
    static func tokenHash(_ token: String) -> String {
        var h: UInt64 = 0xcbf2_9ce4_8422_2325
        for b in token.utf8 {
            h ^= UInt64(b)
            h = h &* 0x0000_0100_0000_01b3
        }
        let hex = String(h, radix: 16)
        return String(repeating: "0", count: max(0, 16 - hex.count)) + hex
    }
}

/// `mutator/cache`: the raw response with the hash of the token it was fetched with.
private struct StoredConfig: Codable {
    let tokenHash: String
    let response: FetchConfigResponse

    private enum CodingKeys: String, CodingKey { case tokenHash = "token_hash", response }
}

/// One entry of `mutator/variants`, nil when it is not a valid `SavedVariant`.
private struct SavedEntry: Decodable {
    let value: SavedVariant?

    init(from decoder: Decoder) throws {
        value = try? SavedVariant(from: decoder)
    }
}
