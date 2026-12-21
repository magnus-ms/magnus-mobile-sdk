import XCTest
@testable import MagnusSDK

// MARK: - Fixtures

/// A Mutator response: one `color` parameter, a country (nil leaves the key out) and experiments.
private func config(color: String = "red", country: JSONValue? = .string("DE"), experiments: [String] = []) -> JSONValue {
    var o: [String: JSONValue] = [
        "experiments": .array(experiments.map { json($0) }),
        "remote_config": json(#"{"conditions":[],"parameters":[{"key":"color","value":"\#(color)","conditions":[]}]}"#),
    ]
    if let c = country { o["country"] = c }
    return .object(o)
}

/// Running experiment 10 for everyone: variant 101 (color green) or 102 (color yellow), 50 % each.
/// With randoms [0.1, 0.5]: variant 101, then 0.5 < percentage/100 decides enrolment.
private func exp10(percentage: Int = 100) -> String {
    #"""
    {"id":10,"status":"running","percentage":\#(percentage),"new_users_only":false,"segments":[],"performed_events":[],
     "variants":[{"id":101,"percentage":50,"parameters":[{"key":"color","value":"green"}]},
                 {"id":102,"percentage":50,"parameters":[{"key":"color","value":"yellow"}]}]}
    """#
}

/// Running new-users-only experiment 13 with one variant 131 (size L).
private let exp13NewUsers = #"""
    {"id":13,"status":"running","percentage":100,"new_users_only":true,
     "variants":[{"id":131,"percentage":100,"parameters":[{"key":"size","value":"L"}]}]}
    """#

private let configPath = "/api/v2.0/config"
private let variantPath = "/api/v2.0/experiment-variant"

/// RemoteConfig wired to the EvTruck harness fakes (store, FakeHTTP, ManualScheduler, device, identity, user props).
private final class RC {
    let h = harness()
    let token: String
    let options: RemoteConfigOptions?
    let attributionTimeout: TimeInterval
    let random: SequenceRandom
    /// The scheduler RemoteConfig reads (default: the harness's `ManualScheduler`).
    let scheduler: Scheduler
    let variantDir = tempDir().appendingPathComponent("variants", isDirectory: true)
    private(set) var rc: RemoteConfig!
    var results: [ConfigResult] = []

    init(options: RemoteConfigOptions? = RemoteConfigOptions(defaults: ["color": "blue", "size": "M"]),
         attributionTimeout: TimeInterval = 0, random: [Double] = [], token: String = "TOKEN",
         scheduler: ((ManualScheduler) -> Scheduler)? = nil) {
        self.token = token
        self.scheduler = scheduler?(h.sched) ?? h.sched
        self.options = options
        self.attributionTimeout = attributionTimeout
        self.random = SequenceRandom(random)
        rc = make()
    }

    private func make() -> RemoteConfig {
        let r = RemoteConfig(token: token, options: options, attributionTimeout: attributionTimeout, store: h.store,
                             variantQueue: FileQueue(directory: variantDir, cap: 1000),
                             api: MutatorAPI(token: token, http: h.http), http: h.http, scheduler: scheduler,
                             identity: h.identity, device: h.device, userProps: h.userProps, evtruck: h.ev,
                             random: random)
        r.onReady { [unowned self] in self.results.append($0) }
        return r
    }

    /// A new process on the same storage (the fakes' HTTP log continues).
    func restart() {
        results = []
        rc = make()
    }

    var configRequests: [Int] { h.http.indices(path: configPath) }
    var variantRequests: [Int] { h.http.indices(path: variantPath) }
    var variantBodies: [JSONValue] { h.http.bodies(path: variantPath) }
    func query(_ index: Int) -> String? { h.http.requests[index].url.query }

    func respond(_ index: Int, _ response: JSONValue) { h.http.respond(index, .success(response.jsonData())) }

    /// Writes the cache as `RemoteConfig` stores it, fetched `age` seconds ago (negative: in the future).
    func seedCache(_ response: JSONValue, age: TimeInterval, token: String = "TOKEN") {
        h.store.set(JSONValue.object(["token_hash": .string(RemoteConfig.tokenHash(token)), "response": response])
            .jsonData(), RemoteConfig.cacheKey)
        h.store.put(h.sched.time - age * 1000, RemoteConfig.fetchTimeKey)
    }

    var cachedResponse: JSONValue? {
        h.store.data(RemoteConfig.cacheKey).flatMap(JSONValue.parse)?["response"]
    }

    var savedVariants: JSONValue? { h.store.data(RemoteConfig.variantsKey).flatMap(JSONValue.parse) }

    /// Items on disk in the variant queue, read through a fresh `FileQueue` (as after a restart).
    var queuedVariantItems: [JSONValue] {
        FileQueue(directory: variantDir, cap: 1000).peek(maxItems: Int.max, maxBytes: Int.max)
            .compactMap { JSONValue.parse($0.data) }
    }

    var single: ConfigResult? {
        XCTAssertEqual(results.count, 1, "onReady must fire exactly once")
        return results.first
    }
}

private func experiments(_ r: ConfigResult?) -> [AppliedExperiment] { r?.meta.experiments ?? [] }

/// A clock that moves 1 ms forward after every `now()` read (timers run on the wrapped `ManualScheduler`):
/// two freshness reads of one decision can then disagree at the ttl boundary.
private final class TickingScheduler: Scheduler {
    let base: ManualScheduler
    init(_ base: ManualScheduler) { self.base = base }
    func now() -> Double {
        defer { base.time += 1 }
        return base.time
    }
    @discardableResult
    func after(_ seconds: TimeInterval, _ work: @escaping () -> Void) -> Cancellable { base.after(seconds, work) }
}

// MARK: - Tests

final class RemoteConfigTests: XCTestCase {
    func testFreshCacheActivatesAtSessionWithoutNetwork() {
        let t = RC()
        t.seedCache(config(color: "cached"), age: 10)
        t.rc.start()
        t.h.sched.advance(30)
        XCTAssertTrue(t.results.isEmpty, "no activation before the session")
        t.rc.sessionBegan()
        XCTAssertEqual(t.single?.meta.source, .cache)
        XCTAssertEqual(t.single?.config.string("color"), "cached")
        XCTAssertTrue(t.h.http.requests.isEmpty)
    }

    func testNetworkWithinTimeout() {
        let t = RC()
        t.rc.start()
        XCTAssertEqual(t.configRequests, [0], "the request starts at start(), before the session")
        t.h.sched.advance(1)
        t.rc.sessionBegan()
        XCTAssertTrue(t.results.isEmpty)
        t.h.sched.advance(1)
        let respondedAt = t.h.sched.time
        t.respond(0, config(color: "net"))
        XCTAssertEqual(t.single?.meta.source, .network)
        XCTAssertEqual(t.single?.config.string("color"), "net")
        XCTAssertEqual(t.single?.config.string("size"), "M", "a key missing in the config keeps its default")
        t.h.sched.advance(10)
        XCTAssertEqual(t.results.count, 1)
        XCTAssertEqual(t.cachedResponse?["remote_config"], config(color: "net")["remote_config"])
        XCTAssertEqual(t.h.store.get(RemoteConfig.fetchTimeKey, as: Double.self), respondedAt)
        XCTAssertEqual(t.h.http.requests[0].timeout, RemoteConfig.requestTimeout)
    }

    /// A response that arrives before the session is activated at the session, even one that came later than
    /// `timeout` after its sending.
    func testResponseBeforeSessionIsActivatedAtSession() {
        let t = RC()
        t.rc.start()
        t.h.sched.advance(4)
        t.respond(0, config(color: "early"))
        t.h.sched.advance(10)
        XCTAssertTrue(t.results.isEmpty, "activation waits for the session")
        t.rc.sessionBegan()
        XCTAssertEqual(t.single?.meta.source, .network)
        XCTAssertEqual(t.single?.config.string("color"), "early")
        XCTAssertEqual(t.h.http.requests.count, 1)
    }

    /// A response of this process is subject to the ttl at the session like any cache. Received at
    /// a background launch, then 5 h of suspension (ttl 1 h): the first foreground sends a new request and waits
    /// `timeout` for it; without an answer the old response is the stale cache.
    func testOldPreSessionResponseIsRefetchedAtSession() {
        let t = RC()
        t.rc.start()
        t.respond(0, config(color: "early"))
        t.h.sched.advance(5 * 3600) // process suspended for 5 h, ttl is 1 h
        t.rc.sessionBegan()
        XCTAssertEqual(t.configRequests, [0, 1], "a new request at the session")
        XCTAssertTrue(t.results.isEmpty, "the session waits for it")
        t.h.sched.advance(1)
        t.respond(1, config(color: "net"))
        XCTAssertEqual(t.single?.meta.source, .network)
        XCTAssertEqual(t.single?.config.string("color"), "net")

        let u = RC()
        u.rc.start()
        u.respond(0, config(color: "early"))
        u.h.sched.advance(5 * 3600)
        u.rc.sessionBegan()
        XCTAssertEqual(u.configRequests, [0, 1])
        u.h.sched.advance(2.9)
        XCTAssertTrue(u.results.isEmpty)
        u.h.sched.advance(0.1)
        XCTAssertEqual(u.single?.meta.source, .cache, "the deadline: the old response is the stale cache")
        XCTAssertEqual(u.single?.config.string("color"), "early")
        u.respond(1, config(color: "late"))
        XCTAssertEqual(u.results.count, 1, "a late answer only caches")
        XCTAssertEqual(u.cachedResponse?["remote_config"], config(color: "late")["remote_config"])
    }

    /// A response of this process younger than `ttl` at the session is activated as `.network` without a request;
    /// one exactly `ttl` old is stale.
    func testPreSessionResponseTtlBoundary() {
        let fresh = RC()
        fresh.rc.start()
        fresh.respond(0, config(color: "early"))
        fresh.h.sched.advance(3599)
        fresh.rc.sessionBegan()
        XCTAssertEqual(fresh.single?.meta.source, .network)
        XCTAssertEqual(fresh.single?.config.string("color"), "early")
        XCTAssertEqual(fresh.h.http.requests.count, 1)

        let stale = RC()
        stale.rc.start()
        stale.respond(0, config(color: "early"))
        stale.h.sched.advance(3600)
        stale.rc.sessionBegan()
        XCTAssertEqual(stale.configRequests, [0, 1])
        XCTAssertTrue(stale.results.isEmpty)
        stale.respond(1, config(color: "net"))
        XCTAssertEqual(stale.single?.meta.source, .network)
        XCTAssertEqual(stale.single?.config.string("color"), "net")
    }

    func testTimeoutWithStaleCache() {
        let t = RC()
        t.seedCache(config(color: "old"), age: 7200)
        t.rc.start()
        t.rc.sessionBegan()
        XCTAssertEqual(t.configRequests, [0])
        t.h.sched.advance(2.9)
        XCTAssertTrue(t.results.isEmpty)
        t.h.sched.advance(0.1)
        XCTAssertEqual(t.single?.meta.source, .cache)
        XCTAssertEqual(t.single?.config.string("color"), "old")
    }

    func testTimeoutWithoutCacheGivesDefaultsAndNoExperiments() {
        let t = RC()
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(3)
        XCTAssertEqual(t.single?.meta.source, .defaults)
        XCTAssertEqual(experiments(t.single), [])
        XCTAssertEqual(t.single?.config.string("color"), "blue")
        XCTAssertNil(t.savedVariants, "no activation, no variants")
        // The late response carries an experiment: still no assignment in this process.
        t.respond(0, config(experiments: [exp10()]))
        XCTAssertEqual(t.results.count, 1)
        XCTAssertNil(t.savedVariants)
        XCTAssertEqual(t.variantRequests, [])
    }

    func testFetchFailureFallsBackAtOnce() {
        let stale = RC()
        stale.seedCache(config(color: "old"), age: 7200)
        stale.rc.start()
        stale.rc.sessionBegan()
        stale.h.sched.advance(0.5)
        stale.h.http.respond(0, .failure(.status(500)))
        XCTAssertEqual(stale.single?.meta.source, .cache, "a failed request does not wait for the timeout")
        XCTAssertEqual(stale.single?.config.string("color"), "old")

        // A failure before the session is not final: the session requests again, see
        // `testFailureBeforeSessionIsRetriedAtSession`.
        let none = RC()
        none.rc.start()
        none.rc.sessionBegan()
        none.h.http.respond(0, .failure(.transport("offline")))
        XCTAssertEqual(none.single?.meta.source, .defaults)
        XCTAssertEqual(none.configRequests, [0])
    }

    /// A background launch whose request failed; the user opens the app an hour later.
    func testFailureBeforeSessionIsRetriedAtSession() {
        let t = RC()
        t.seedCache(config(color: "old"), age: 7200)
        t.rc.start()
        t.h.http.respond(0, .failure(.transport("offline")))
        t.h.sched.advance(3600)
        XCTAssertTrue(t.results.isEmpty, "activation waits for the session")
        t.rc.sessionBegan()
        XCTAssertEqual(t.configRequests, [0, 1], "a new request at the session")
        XCTAssertTrue(t.results.isEmpty)
        t.h.sched.advance(2)
        t.respond(1, config(color: "net"))
        XCTAssertEqual(t.single?.meta.source, .network)
        XCTAssertEqual(t.single?.config.string("color"), "net")

        // The new request gets a fresh timeout from the session; then the stale cache, a later answer only caches.
        let u = RC()
        u.seedCache(config(color: "old"), age: 7200)
        u.rc.start()
        u.h.http.respond(0, .failure(.status(503)))
        u.h.sched.advance(3600)
        u.rc.sessionBegan()
        u.h.sched.advance(2.9)
        XCTAssertTrue(u.results.isEmpty)
        u.h.sched.advance(0.1)
        XCTAssertEqual(u.single?.meta.source, .cache)
        XCTAssertEqual(u.single?.config.string("color"), "old")
        u.respond(1, config(color: "late"))
        XCTAssertEqual(u.results.count, 1)
        XCTAssertEqual(u.cachedResponse?["remote_config"], config(color: "late")["remote_config"])
    }

    /// A request still in flight from `start()` is not abandoned at the session, even if it was sent more than
    /// `timeout` ago: the session waits a fresh `timeout`.
    func testRequestInFlightAtSessionGetsAFreshDeadline() {
        let t = RC()
        t.rc.start()
        t.h.sched.advance(5)
        t.rc.sessionBegan()
        XCTAssertTrue(t.results.isEmpty)
        t.h.sched.advance(2.9)
        XCTAssertTrue(t.results.isEmpty)
        t.respond(0, config(color: "slow"))
        XCTAssertEqual(t.single?.meta.source, .network)
        XCTAssertEqual(t.h.http.requests.count, 1, "no second request while one is in flight")

        let u = RC()
        u.seedCache(config(color: "old"), age: 7200)
        u.rc.start()
        u.h.sched.advance(5)
        u.rc.sessionBegan()
        u.h.sched.advance(2.9)
        XCTAssertTrue(u.results.isEmpty)
        u.h.sched.advance(0.1)
        XCTAssertEqual(u.single?.meta.source, .cache)
        u.respond(0, config(color: "late"))
        XCTAssertEqual(u.results.count, 1, "after the deadline: cache only")
        XCTAssertEqual(u.h.http.requests.count, 1)
    }

    /// After the fallback the startup request is still in flight; a foreground does not start a second one.
    func testForegroundWhileStartupRequestStillInFlightAfterFallback() {
        let t = RC()
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(3)
        XCTAssertEqual(t.single?.meta.source, .defaults)
        t.h.sched.advance(3600)
        t.rc.foregrounded()
        XCTAssertEqual(t.h.http.requests.count, 1, "one request at a time")
        t.respond(0, config(color: "late"))
        XCTAssertEqual(t.results.count, 1)
        t.rc.foregrounded()
        XCTAssertEqual(t.h.http.requests.count, 1, "the late answer made the cache fresh")
        t.h.sched.advance(3600)
        t.rc.foregrounded()
        XCTAssertEqual(t.configRequests, [0, 1])
    }

    func testLateResponseOnlyCached() {
        let t = RC()
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(5)
        XCTAssertEqual(t.single?.meta.source, .defaults)
        let lateAt = t.h.sched.time
        t.respond(0, config(color: "late"))
        XCTAssertEqual(t.results.count, 1, "no second activation")
        XCTAssertEqual(t.cachedResponse?["remote_config"], config(color: "late")["remote_config"])
        XCTAssertEqual(t.h.store.get(RemoteConfig.fetchTimeKey, as: Double.self), lateAt)

        // The next process starts from that cache without a request.
        t.h.sched.advance(10)
        t.restart()
        t.rc.start()
        t.rc.sessionBegan()
        XCTAssertEqual(t.single?.meta.source, .cache)
        XCTAssertEqual(t.single?.config.string("color"), "late")
        XCTAssertEqual(t.h.http.requests.count, 1)
    }

    func testWaitsForAttributionOnFirstLaunch() {
        let t = RC(attributionTimeout: 5)
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(3)
        XCTAssertTrue(t.h.http.requests.isEmpty, "the request waits for setAttribution")
        t.h.identity.attribution = Attribution(source: "fb", campaignId: "7")
        t.rc.attributionChanged()
        XCTAssertEqual(t.configRequests, [0])
        XCTAssertEqual(t.query(0), "with=experiments_stratification_suggestion,country&country&source=fb&campaign_id=7")
        // The timeout counts from the request (t = 3 s), not from start.
        t.h.sched.advance(2.9)
        XCTAssertTrue(t.results.isEmpty)
        t.h.sched.advance(0.1)
        XCTAssertEqual(t.single?.meta.source, .defaults)
        t.h.sched.advance(10)
        XCTAssertEqual(t.h.http.requests.count, 1, "the attribution timer does not send a second request")
    }

    func testAttributionWaitEndsAtTimeout() {
        let t = RC(attributionTimeout: 5)
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(4.9)
        XCTAssertTrue(t.h.http.requests.isEmpty)
        t.h.sched.advance(0.1)
        XCTAssertEqual(t.configRequests, [0])
        XCTAssertEqual(t.query(0), "with=experiments_stratification,country&country&source&campaign_id")
        t.h.sched.advance(2.9)
        XCTAssertTrue(t.results.isEmpty)
        t.h.sched.advance(0.1)
        XCTAssertEqual(t.single?.meta.source, .defaults, "worst case: attributionTimeout + timeout")
        // Attribution arriving later is stored and used by the next request only.
        t.h.identity.attribution = Attribution(source: "fb", campaignId: nil)
        t.rc.attributionChanged()
        XCTAssertEqual(t.h.http.requests.count, 1)
    }

    /// The attribution wait happens at most once per install, even if `setAttribution` is never called.
    func testAttributionWaitOncePerInstall() {
        let t = RC(attributionTimeout: 5)
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(5)
        XCTAssertEqual(t.configRequests, [0])
        XCTAssertEqual(t.h.store.get(RemoteConfig.attributionWaitDoneKey, as: Bool.self), true)
        t.h.http.respond(0, .failure(.transport("offline")))

        // Next process: still no attribution, no cache, but no wait.
        t.restart()
        t.rc.start()
        XCTAssertEqual(t.configRequests, [0, 1])

        // The wait ended by an attribution counts too; and the fresh-at-start, stale-at-session path does not wait.
        let u = RC(attributionTimeout: 5)
        u.rc.start()
        u.h.identity.attribution = Attribution(source: nil, campaignId: nil)
        u.rc.attributionChanged()
        XCTAssertEqual(u.h.store.get(RemoteConfig.attributionWaitDoneKey, as: Bool.self), true)
        u.h.identity.attribution = nil
        u.seedCache(config(), age: 3590)
        u.restart()
        u.rc.start()
        XCTAssertEqual(u.configRequests, [0])
        u.h.sched.advance(20)
        u.rc.sessionBegan()
        XCTAssertEqual(u.configRequests, [0, 1], "requested at the session without waiting")
    }

    /// A process killed during the wait has not finished it: the next one waits again.
    func testAttributionWaitInterruptedWaitsAgain() {
        let t = RC(attributionTimeout: 5)
        t.rc.start()
        t.h.sched.advance(2)
        XCTAssertNil(t.h.store.data(RemoteConfig.attributionWaitDoneKey))
        t.restart()
        t.rc.start()
        XCTAssertTrue(t.h.http.requests.isEmpty)
        t.h.sched.advance(5)
        XCTAssertEqual(t.configRequests, [0])
    }

    /// The attribution that ends the wait is in the request, the activation and the POST.
    func testAttributionWaitThenResponseActivatesWithThatSource() {
        let t = RC(attributionTimeout: 5, random: [0.1, 0.5])
        t.rc.start()
        t.rc.sessionBegan()
        t.h.sched.advance(1)
        t.h.identity.attribution = Attribution(source: "fb", campaignId: "7")
        t.rc.attributionChanged()
        XCTAssertEqual(t.query(0), "with=experiments_stratification_suggestion,country&country&source=fb&campaign_id=7")
        t.h.sched.advance(1)
        t.respond(0, config(experiments: [exp10()]))
        XCTAssertEqual(t.single?.meta.source, .network)
        XCTAssertEqual(experiments(t.single), [AppliedExperiment(experimentId: 10, variantId: 101)])
        XCTAssertEqual(t.variantBodies.first?["source"], .string("fb"))
        XCTAssertEqual(t.variantBodies.first?["campaign_id"], .string("7"))
    }

    /// Activation reads the attribution at activation time (RN module state), even when `setAttribution`
    /// landed while the request was in flight; the POST carries the same params. Stratification rows exist only
    /// for `tt`, where variant 102 is lacking: `fb` would fall back to the random choice (variant 101).
    func testActivationUsesAttributionAtActivationTime() {
        let t = RC(random: [0.1, 0.5])
        t.h.identity.attribution = Attribution(source: "fb", campaignId: nil)
        t.rc.start()
        t.rc.sessionBegan()
        XCTAssertEqual(t.query(0), "with=experiments_stratification_suggestion,country&country&source=fb&campaign_id")
        t.h.identity.attribution = Attribution(source: "tt", campaignId: nil)
        t.rc.attributionChanged()
        guard case .object(var response) = config(experiments: [exp10()]) else { return XCTFail() }
        response["experiments_stratification"] = json(#"""
            [{"experiment_id":10,"stratification":[
              {"variant_id":101,"count":10,"country":"DE","source":"tt","campaign_id":null},
              {"variant_id":102,"count":0,"country":"DE","source":"tt","campaign_id":null}]}]
            """#)
        t.respond(0, .object(response))
        XCTAssertEqual(experiments(t.single), [AppliedExperiment(experimentId: 10, variantId: 102)])
        XCTAssertEqual(t.single?.config.string("color"), "yellow")
        XCTAssertEqual(t.variantBodies.first?["source"], .string("tt"))
        XCTAssertEqual(t.variantBodies.first?["variants"], json(#"[{"experiment_id":10,"variant_id":102}]"#))
    }

    func testOrganicAttributionEndsWait() {
        let t = RC(attributionTimeout: 5)
        t.rc.start()
        t.h.sched.advance(1)
        t.h.identity.attribution = Attribution(source: nil, campaignId: nil)
        t.rc.attributionChanged()
        XCTAssertEqual(t.configRequests, [0])
        XCTAssertEqual(t.query(0), "with=experiments_stratification,country&country&source&campaign_id")
    }

    func testAttributionChangeThatClearsItKeepsWaiting() {
        let t = RC(attributionTimeout: 5)
        t.rc.start()
        t.rc.attributionChanged()
        XCTAssertTrue(t.h.http.requests.isEmpty, "nothing stored yet: keep waiting")
    }

    func testNoWaitWhenAttributionStored() {
        let t = RC(attributionTimeout: 5)
        t.h.identity.attribution = Attribution(source: "fb", campaignId: "7")
        t.rc.start()
        XCTAssertEqual(t.configRequests, [0])
        XCTAssertEqual(t.query(0), "with=experiments_stratification_suggestion,country&country&source=fb&campaign_id=7")
    }

    func testQueryCountryComesFromTheCache() {
        let cases: [(JSONValue?, String)] = [
            (.string("DE"), "with=experiments_stratification,country&country=DE&source&campaign_id"),
            (.null, "with=experiments_stratification,country&country&source&campaign_id"),
            (nil, "with=experiments_stratification,country&source&campaign_id"),
        ]
        for (country, expected) in cases {
            let t = RC()
            t.seedCache(config(country: country), age: 7200)
            t.rc.start()
            XCTAssertEqual(t.query(0), expected, "cache country \(String(describing: country))")
        }
    }

    func testFutureFetchTimeIsStale() {
        let t = RC()
        t.seedCache(config(color: "future"), age: -60)
        t.rc.start()
        XCTAssertEqual(t.configRequests, [0])
        t.rc.sessionBegan()
        t.h.sched.advance(3)
        XCTAssertEqual(t.single?.meta.source, .cache, "still usable as a stale cache")
    }

    func testCorruptCacheFallsBackToFetch() {
        for garbage in [Data("garbage".utf8), Data(#"{"token_hash":"x"}"#.utf8)] {
            let t = RC()
            t.h.store.set(garbage, RemoteConfig.cacheKey)
            t.h.store.put(t.h.sched.time - 10_000, RemoteConfig.fetchTimeKey)
            t.rc.start()
            XCTAssertEqual(t.configRequests, [0])
            t.rc.sessionBegan()
            t.h.sched.advance(3)
            XCTAssertEqual(t.single?.meta.source, .defaults)
        }
        // A cached response without remote_config is no cache either.
        let t = RC()
        t.seedCache(.object(["country": .string("DE")]), age: 10)
        t.rc.start()
        XCTAssertEqual(t.configRequests, [0])
    }

    func testCacheOfAnotherTokenIgnored() {
        let t = RC()
        t.seedCache(config(color: "other"), age: 10, token: "OTHER")
        t.rc.start()
        XCTAssertEqual(t.configRequests, [0])
        XCTAssertEqual(t.query(0), "with=experiments_stratification,country&country&source&campaign_id",
                       "its country is not used either")
        t.rc.sessionBegan()
        t.h.sched.advance(3)
        XCTAssertEqual(t.single?.meta.source, .defaults)
        XCTAssertNotEqual(RemoteConfig.tokenHash("TOKEN"), RemoteConfig.tokenHash("OTHER"))
        XCTAssertEqual(RemoteConfig.tokenHash("TOKEN"), RemoteConfig.tokenHash("TOKEN"))
    }

    func testCacheFormatRoundTrip() {
        let t = RC(random: [0.1, 0.5])
        t.rc.start()
        t.rc.sessionBegan()
        let response = config(color: "net", experiments: [exp10()])
        t.respond(0, response)
        t.h.http.respond(1, http200)
        let stored = t.h.store.data(RemoteConfig.cacheKey).flatMap(JSONValue.parse)
        XCTAssertEqual(stored?["token_hash"], .string(RemoteConfig.tokenHash("TOKEN")))
        XCTAssertEqual(stored?["response"], response)
        t.h.sched.advance(3599)
        t.restart()
        t.rc.start()
        t.rc.sessionBegan()
        XCTAssertEqual(t.single?.meta.source, .cache)
        XCTAssertEqual(experiments(t.single), [AppliedExperiment(experimentId: 10, variantId: 101)],
                       "ids survive the cache")
        XCTAssertEqual(t.single?.config.string("color"), "green")
        XCTAssertEqual(t.h.http.requests.count, 2)
    }

    func testRefreshOnForegroundOnlyCaches() {
        let t = RC()
        t.seedCache(config(color: "cached"), age: 10)
        t.rc.start()
        t.rc.sessionBegan()
        XCTAssertEqual(t.single?.meta.source, .cache)
        t.rc.foregrounded()
        XCTAssertTrue(t.h.http.requests.isEmpty, "the cache is still fresh")

        t.h.sched.advance(3600)
        t.rc.foregrounded()
        XCTAssertEqual(t.configRequests, [0])
        t.rc.foregrounded()
        XCTAssertEqual(t.h.http.requests.count, 1, "one request at a time")
        t.respond(0, config(color: "refreshed", experiments: [exp10()]))
        XCTAssertEqual(t.results.count, 1, "no second onReady")
        XCTAssertEqual(t.cachedResponse?["remote_config"], config(color: "refreshed")["remote_config"])
        XCTAssertEqual(t.savedVariants, json("{}"), "no re-activation, so no assignment")
        t.rc.foregrounded()
        XCTAssertEqual(t.h.http.requests.count, 1, "fresh again")
    }

    func testForegroundRefreshAfterFailedRefresh() {
        let t = RC()
        t.rc.start()
        t.rc.sessionBegan()
        t.h.http.respond(0, .failure(.status(503)))
        XCTAssertEqual(t.single?.meta.source, .defaults)
        t.rc.foregrounded()
        XCTAssertEqual(t.configRequests, [0, 1], "no cache at all counts as older than ttl")
    }

    func testNewVariantsPostedDurablyAndSaved() {
        let t = RC(random: [0.1, 0.5])
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments: [exp10()]))
        XCTAssertEqual(t.single?.meta.source, .network)
        XCTAssertEqual(experiments(t.single), [AppliedExperiment(experimentId: 10, variantId: 101)])
        XCTAssertEqual(t.single?.config.string("color"), "green")
        XCTAssertEqual(t.savedVariants, json(#"{"10":101}"#), "saved as soon as assigned")
        XCTAssertEqual(t.random.consumed, 2)

        XCTAssertEqual(t.variantRequests, [1])
        let request = t.h.http.requests[1]
        XCTAssertEqual(request.method, "POST")
        XCTAssertEqual(request.url.absoluteString, "https://mutator.magnus.ms/api/v2.0/experiment-variant")
        XCTAssertEqual(t.variantBodies.first, json(#"""
            {"idfm":"\#(t.h.identity.idfm)","idfa":"","idfv":"IDFV","uid":null,
             "variants":[{"experiment_id":10,"variant_id":101}],"source":null,"campaign_id":null,"country":"DE"}
            """#))

        t.h.http.respond(1, .failure(.status(500)))
        XCTAssertEqual(t.queuedVariantItems.count, 1, "kept on disk until the server accepts it")
        t.h.sched.advance(7.9)
        XCTAssertEqual(t.variantRequests, [1])
        t.h.sched.advance(0.1)
        XCTAssertEqual(t.variantRequests, [1, 2], "retried after the backoff")
        t.h.http.respond(2, http200)
        XCTAssertEqual(t.queuedVariantItems.count, 0)
        XCTAssertEqual(t.savedVariants, json(#"{"10":101}"#))
    }

    func testVariantPostFreezesStratParamsAndReadsIdsAtSendTime() {
        let t = RC(random: [0.1, 0.5])
        t.h.identity.attribution = Attribution(source: "fb", campaignId: "7")
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments: [exp10()]))
        t.h.http.respond(1, .failure(.transport("offline")))

        t.h.identity.attribution = Attribution(source: "tt", campaignId: nil)
        t.h.identity.uid = "U1"
        t.h.device.idfaValue = "IDFA-1"
        t.h.sched.advance(8)
        XCTAssertEqual(t.variantBodies.last, json(#"""
            {"idfm":"\#(t.h.identity.idfm)","idfa":"IDFA-1","idfv":"IDFV","uid":"U1",
             "variants":[{"experiment_id":10,"variant_id":101}],"source":"fb","campaign_id":"7","country":"DE"}
            """#))
        XCTAssertEqual(t.queuedVariantItems, [json(#"""
            {"variants":[{"experiment_id":10,"variant_id":101}],"source":"fb","campaign_id":"7","country":"DE"}
            """#)])
    }

    func testVariantPostDroppedOn4xxKeptOn429() {
        let t = RC(random: [0.1, 0.5])
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments: [exp10()]))
        t.h.http.respond(1, .failure(.status(429)))
        XCTAssertEqual(t.queuedVariantItems.count, 1)
        t.h.sched.advance(8)
        XCTAssertEqual(t.variantRequests, [1, 2])
        t.h.http.respond(2, .failure(.status(400)))
        XCTAssertEqual(t.queuedVariantItems.count, 0, "rejected for good: dropped")
        XCTAssertEqual(t.savedVariants, json(#"{"10":101}"#), "the user keeps the variant")
        t.h.sched.advance(60)
        XCTAssertEqual(t.variantRequests, [1, 2])
    }

    func testFlushVariantsSendsDuringBackoffAndCompletesOnAnswer() {
        let t = RC(random: [0.1, 0.5])
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments: [exp10()]))
        t.h.http.respond(1, .failure(.status(500)))
        XCTAssertEqual(t.variantRequests, [1])
        var completed = 0
        t.rc.flushVariants { completed += 1 }
        XCTAssertEqual(t.variantRequests, [1, 2], "sent at once, not at the retry")
        XCTAssertEqual(completed, 0)
        t.h.http.respond(2, http200)
        XCTAssertEqual(completed, 1)
    }

    func testUndefinedCountryLeftOutOfVariantPost() {
        let t = RC(random: [0.1, 0.5])
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(country: nil, experiments: [exp10()]))
        XCTAssertEqual(t.variantRequests, [1])
        XCTAssertNil(t.variantBodies.first?["country"])
        XCTAssertEqual(t.variantBodies.first?["source"], .null)
    }

    func testVariantQueueLeftoversSentAtStart() {
        let t = RC()
        FileQueue(directory: t.variantDir, cap: 1000).enqueue(json(#"""
            {"variants":[{"experiment_id":10,"variant_id":101}],"source":null,"campaign_id":null}
            """#).jsonData())
        t.seedCache(config(), age: 10)
        t.restart() // the item was left by an earlier process
        t.rc.start()
        XCTAssertEqual(t.variantRequests, [0])
        XCTAssertEqual(t.variantBodies.first?["variants"], json(#"[{"experiment_id":10,"variant_id":101}]"#))
        t.h.http.respond(0, http200)
        XCTAssertEqual(t.queuedVariantItems.count, 0)

        // An unreadable item is dropped instead of blocking the queue.
        FileQueue(directory: t.variantDir, cap: 1000).enqueue(Data("junk".utf8))
        t.restart()
        t.rc.start()
        XCTAssertEqual(t.variantRequests, [0], "nothing sent for it")
        XCTAssertEqual(t.queuedVariantItems.count, 0)
    }

    func testSkippedVariantSavedNotPosted() {
        let t = RC(random: [0.1, 0.5])
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments: [exp10(percentage: 10)]))
        XCTAssertEqual(t.savedVariants, json(#"{"10":"skipped"}"#))
        XCTAssertEqual(experiments(t.single), [])
        XCTAssertEqual(t.single?.config.string("color"), "red")
        XCTAssertEqual(t.variantRequests, [])
    }

    func testFirstLaunchIsWhenNoVariantsAreSaved() {
        let t = RC(random: [0.1, 0.9])
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments: [exp13NewUsers]))
        XCTAssertEqual(experiments(t.single), [AppliedExperiment(experimentId: 13, variantId: 131)])

        // A later process: an empty saved map is not a first launch either.
        let u = RC()
        u.h.store.set(Data("{}".utf8), RemoteConfig.variantsKey)
        u.seedCache(config(experiments: [exp13NewUsers]), age: 10)
        u.rc.start()
        u.rc.sessionBegan()
        XCTAssertEqual(experiments(u.single), [], "new-users-only experiments do not enroll")
        XCTAssertEqual(u.random.consumed, 0)
    }

    /// One bad saved-variant entry is dropped, the rest are kept, and the user is not treated as new.
    func testSavedVariantsDecodedEntryByEntry() {
        let t = RC()
        t.h.store.set(Data(#"{"10":101,"11":"bogus","12":1.5,"x":3,"14":true}"#.utf8), RemoteConfig.variantsKey)
        t.seedCache(config(experiments: [exp10(), exp13NewUsers]), age: 10)
        t.rc.start()
        t.rc.sessionBegan()
        XCTAssertEqual(experiments(t.single), [AppliedExperiment(experimentId: 10, variantId: 101)])
        XCTAssertEqual(t.single?.config.string("color"), "green")
        XCTAssertEqual(t.random.consumed, 0, "no re-enrolment")
        XCTAssertEqual(t.savedVariants, json(#"{"10":101}"#))
        XCTAssertEqual(t.variantRequests, [], "a saved variant is not posted again")

        // An unreadable map is not a first launch either.
        let u = RC()
        u.h.store.set(Data("garbage".utf8), RemoteConfig.variantsKey)
        u.seedCache(config(experiments: [exp13NewUsers]), age: 10)
        u.rc.start()
        u.rc.sessionBegan()
        XCTAssertEqual(experiments(u.single), [])
        XCTAssertEqual(u.random.consumed, 0)
    }

    func testGeoCountryUserProperty() {
        let cases: [(JSONValue?, String?)] = [
            (.string("DE"), "DE"), (.string("ZZ"), nil), (.string("XX"), nil), (.string("T1"), nil),
            (.string(""), nil), (.null, nil), (nil, nil), (.number(1), nil),
        ]
        for (country, expected) in cases {
            let t = RC()
            t.seedCache(config(country: country), age: 10)
            t.rc.start()
            XCTAssertNil(t.h.queuedProps["__geo_country__"], "written at activation, not before")
            t.rc.sessionBegan()
            XCTAssertEqual(t.h.queuedProps["__geo_country__"]?.stringValue, expected,
                           "country \(String(describing: country))")
        }
    }

    func testActivationErrorGivesDefaults() {
        let t = RC()
        t.h.store.set(Data(#"{"10":101}"#.utf8), RemoteConfig.variantsKey)
        let broken = #"""
            {"id":10,"status":"running","percentage":100,
             "variants":[{"id":101,"parameters":[{"key":"color","value":"{bad","merge_value":true}]}]}
            """#
        t.seedCache(config(experiments: [broken]), age: 10)
        t.rc.start()
        t.rc.sessionBegan()
        XCTAssertEqual(t.single?.meta.source, .defaults)
        XCTAssertEqual(experiments(t.single), [])
        XCTAssertEqual(t.single?.config.string("color"), "blue")
        XCTAssertEqual(t.savedVariants, json(#"{"10":101}"#), "saved variants untouched")
        XCTAssertEqual(t.variantRequests, [])
        XCTAssertNil(t.h.queuedProps["__geo_country__"])
    }

    func testNetworkActivationErrorGivesDefaultsNotCache() {
        let t = RC()
        t.h.store.set(Data(#"{"10":101}"#.utf8), RemoteConfig.variantsKey)
        t.seedCache(config(color: "old"), age: 7200)
        let broken = #"""
            {"id":10,"status":"running","percentage":100,
             "variants":[{"id":101,"parameters":[{"key":"color","value":"{bad","merge_value":true}]}]}
            """#
        t.rc.start()
        t.rc.sessionBegan()
        t.respond(0, config(experiments: [broken]))
        XCTAssertEqual(t.single?.meta.source, .defaults, "never activate twice")
    }

    func testNoRemoteConfigOptionGivesEmptyDefaults() {
        let t = RC(options: nil)
        t.seedCache(config(), age: 7200)
        t.rc.start()
        XCTAssertTrue(t.results.isEmpty)
        t.rc.sessionBegan()
        XCTAssertEqual(t.single?.meta.source, .defaults)
        XCTAssertEqual(experiments(t.single), [])
        XCTAssertEqual(t.single?.config.string("color"), "")
        XCTAssertNil(t.single?.config.value("color"))
        t.rc.foregrounded()
        t.h.sched.advance(100)
        XCTAssertTrue(t.h.http.requests.isEmpty)
    }

    func testDefaultsAreNormalized() {
        let t = RC(options: RemoteConfigOptions(defaults: ["color": "blue", "flag": false, "n": 1, "obj": ["a": 1]]))
        t.seedCache(.object([
            "remote_config": json(#"""
                {"conditions":[],"parameters":[{"key":"flag","value":1},{"key":"n","value":"7"},
                 {"key":"obj","value":"{\"a\":2}"},{"key":"extra","value":"x"}]}
                """#),
        ]), age: 10)
        t.rc.start()
        t.rc.sessionBegan()
        let c = t.single?.config
        XCTAssertEqual(c?.string("color"), "blue")
        XCTAssertEqual(c?.bool("flag"), true)
        XCTAssertEqual(c?.int("n"), 7)
        XCTAssertEqual(c?.decode("obj", as: [String: Int].self), ["a": 2])
        XCTAssertNil(c?.value("extra"), "only keys of the defaults")
    }

    /// Defaults that are not JSON disable Mutator: no request, no assignment, empty config, `.defaults`.
    func testUnconvertibleDefaultsDisableRemoteConfig() {
        let t = RC(options: RemoteConfigOptions(defaults: ["color": "blue", "when": Date()]), random: [0.1, 0.5])
        t.seedCache(config(experiments: [exp10()]), age: 7200)
        t.rc.start()
        XCTAssertTrue(t.results.isEmpty)
        t.rc.sessionBegan()
        XCTAssertEqual(t.single?.meta.source, .defaults)
        XCTAssertEqual(experiments(t.single), [])
        XCTAssertNil(t.single?.config.value("color"))
        XCTAssertNil(t.savedVariants)
        XCTAssertNil(t.h.queuedProps["__geo_country__"])
        t.rc.foregrounded()
        t.h.sched.advance(100)
        XCTAssertTrue(t.h.http.requests.isEmpty)
        XCTAssertEqual(t.random.consumed, 0)
    }

    func testOptionDefaults() {
        let o = RemoteConfigOptions(defaults: [:])
        XCTAssertEqual(o.timeout, 3)
        XCTAssertEqual(o.ttl, 3600)
    }

    func testCustomTimeoutAndTtl() {
        let t = RC(options: RemoteConfigOptions(defaults: [:], timeout: 1, ttl: 60))
        t.seedCache(config(), age: 61)
        t.rc.start()
        XCTAssertEqual(t.configRequests, [0])
        t.rc.sessionBegan()
        t.h.sched.advance(1)
        XCTAssertEqual(t.single?.meta.source, .cache)
    }

    func testOnReadyAfterReadyGetsTheStoredResult() {
        let t = RC()
        var early = 0
        t.rc.onReady { _ in early += 1 }
        t.seedCache(config(color: "cached"), age: 10)
        t.rc.start()
        t.rc.sessionBegan()
        t.rc.sessionBegan()
        XCTAssertEqual(early, 1)
        var late: [ConfigResult] = []
        t.rc.onReady { late.append($0) }
        XCTAssertEqual(late.count, 1)
        XCTAssertEqual(late.first?.meta.source, .cache)
        XCTAssertEqual(late.first?.config.string("color"), "cached")
        XCTAssertEqual(early, 1)
        XCTAssertEqual(t.results.count, 1)
    }

    func testStartTwiceIgnored() {
        let t = RC()
        t.rc.start()
        t.rc.start()
        XCTAssertEqual(t.h.http.requests.count, 1)
    }

    func testCacheFreshAtStartButStaleAtSessionFetches() {
        let t = RC()
        t.seedCache(config(color: "cached"), age: 3590)
        t.rc.start()
        XCTAssertTrue(t.h.http.requests.isEmpty)
        t.h.sched.advance(20)
        t.rc.sessionBegan()
        XCTAssertEqual(t.configRequests, [0], "the cache expired before the session")
        XCTAssertTrue(t.results.isEmpty)
        t.respond(0, config(color: "net"))
        XCTAssertEqual(t.single?.meta.source, .network)
    }

    /// Freshness is decided once at the session: a cache aged ttl - 1 ms when the session begins activates as
    /// `.cache`, even if the clock crosses the ttl while the session is being set up (onReady must fire).
    func testCacheAtTtlBoundaryActivatesOnce() {
        let t = RC(scheduler: { TickingScheduler($0) })
        let ttlMs = 3600.0 * 1000
        t.seedCache(config(color: "cached"), age: 10)
        t.rc.start()
        XCTAssertTrue(t.h.http.requests.isEmpty, "fresh at start: no request")
        // The next clock read sees the cache aged ttl - 1 ms; every later read is past the ttl.
        let fetchTime = t.h.store.get(RemoteConfig.fetchTimeKey, as: Double.self) ?? 0
        t.h.sched.time = fetchTime + ttlMs - 1
        t.rc.sessionBegan()
        XCTAssertEqual(t.single?.meta.source, .cache)
        XCTAssertEqual(t.single?.config.string("color"), "cached")
        XCTAssertTrue(t.h.http.requests.isEmpty)
    }

    /// `start()` may come after `sessionBegan()`: no cache → the request goes out at start and the session waits
    /// `timeout` for it; a fresh cache → `.cache` at once.
    func testStartAfterSessionBegan() {
        let none = RC()
        none.rc.sessionBegan()
        XCTAssertTrue(none.h.http.requests.isEmpty, "nothing before start")
        XCTAssertTrue(none.results.isEmpty)
        none.rc.start()
        XCTAssertEqual(none.configRequests, [0])
        none.h.sched.advance(2.9)
        XCTAssertTrue(none.results.isEmpty)
        none.h.sched.advance(0.1)
        XCTAssertEqual(none.single?.meta.source, .defaults)
        XCTAssertEqual(none.single?.config.string("color"), "blue")
        none.respond(0, config(color: "late"))
        XCTAssertEqual(none.results.count, 1, "a late answer only caches")

        let fresh = RC()
        fresh.seedCache(config(color: "cached"), age: 10)
        fresh.rc.sessionBegan()
        fresh.rc.start()
        XCTAssertEqual(fresh.single?.meta.source, .cache)
        XCTAssertEqual(fresh.single?.config.string("color"), "cached")
        XCTAssertTrue(fresh.h.http.requests.isEmpty)
    }
}
