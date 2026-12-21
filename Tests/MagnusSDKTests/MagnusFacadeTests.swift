import XCTest
@testable import MagnusSDK

// MARK: - Fakes behind the facade

/// The storage gate under test control. `whenAvailable` and `open` run on the main thread (as the real gate).
final class FakeProtectedData: ProtectedDataGate {
    private var isOpen: Bool
    private var waiting: [() -> Void] = []

    init(open: Bool) { isOpen = open }

    func whenAvailable(_ body: @escaping () -> Void) {
        if isOpen { body() } else { waiting.append(body) }
    }

    func open() {
        isOpen = true
        let w = waiting
        waiting = []
        w.forEach { $0() }
    }
}

/// Fakes for `Magnus._startForTesting`. The SDK uses the fakes on its core queue, so a test touches them only
/// inside `onCore { }`. The storage directory does not exist until the SDK writes to it.
final class FacadeEnv {
    let dir = tempDir().appendingPathComponent("Magnus", isDirectory: true)
    let http = FakeHTTP()
    let sched = ManualScheduler()
    let lifecycle = FakeLifecycle()
    let device = FakeDevice()
    let gate: FakeProtectedData
    /// Replaces `gate` when set (e.g. the real `RecheckingGate` over this storage directory).
    var customGate: ProtectedDataGate?
    private let lock = NSLock()
    private var built: [Bool] = []
    private var versions: [String?] = []

    init(protectedDataAvailable: Bool = true) { gate = FakeProtectedData(open: protectedDataAvailable) }

    /// `Thread.isMainThread` at every device info construction.
    var deviceBuiltOnMain: [Bool] { lock.lock(); defer { lock.unlock() }; return built }
    /// The `appVersion` passed to every device info construction.
    var deviceAppVersions: [String?] { lock.lock(); defer { lock.unlock() }; return versions }

    var environment: MagnusEnvironment {
        MagnusEnvironment(
            directory: dir,
            makeHTTP: { [http] _ in http },
            makeScheduler: { [sched] _ in sched },
            makeLifecycle: { [lifecycle] _ in lifecycle },
            makeDevice: { [self] appVersion in
                lock.lock(); built.append(Thread.isMainThread); versions.append(appVersion); lock.unlock()
                return device
            },
            random: SequenceRandom([]),
            protectedData: customGate ?? gate)
    }

    /// EvTruck queue items as `kind:name` (`event:a`, `prop:p`), oldest first. Core queue only.
    var queued: [String] {
        queuedItems.compactMap { item in
            switch item["kind"] {
            case .string("event")?: return item["event_name"]?.stringValue.map { "event:\($0)" }
            case .string("prop")?: return item["name"]?.stringValue.map { "prop:\($0)" }
            default: return nil
            }
        }
    }

    /// Core queue only; read through a fresh `FileQueue`, as after a restart.
    var queuedItems: [JSONValue] {
        let qdir = dir.appendingPathComponent(Core.evtruckQueueDirectory, isDirectory: true)
        guard FileManager.default.fileExists(atPath: qdir.path) else { return [] }
        return FileQueue(directory: qdir, cap: Core.queueCap).peek(maxItems: Int.max, maxBytes: Int.max)
            .compactMap { JSONValue.parse($0.data) }
    }

    var storedIdfm: String? { FileStore(directory: dir).get("identity/idfm", as: String.self) }

    var configRequests: [Int] { http.indices(path: "/api/v2.0/config") }
    var eventRequests: [Int] { http.indices(path: "/collector/event") }
}

/// Collects `Log.warn` output from every thread.
final class Warnings {
    private let lock = NSLock()
    private var items: [String] = []
    func append(_ m: String) { lock.lock(); items.append(m); lock.unlock() }
    var all: [String] { lock.lock(); defer { lock.unlock() }; return items }
    func count(containing s: String) -> Int { all.filter { $0.contains(s) }.count }
}

/// Runs `body` on the SDK's core queue and waits for it (and for everything queued there before it).
@discardableResult
func onCore<T>(_ body: () throws -> T) rethrows -> T { try Magnus.core.queue.sync(execute: body) }

/// Whole milliseconds of the wall clock (what the public API stamps an event with).
private func wallMs() -> Double { (Date().timeIntervalSince1970 * 1000).rounded(.down) }

private let mutatorResponse = #"""
    {"country":"DE","experiments":[],
     "remote_config":{"conditions":[],"parameters":[{"key":"color","value":"net","conditions":[]}]}}
    """#

// MARK: - Tests

final class MagnusFacadeTests: XCTestCase {
    private var warnings = Warnings()

    override func setUp() {
        super.setUp()
        warnings = Warnings()
        let w = warnings
        Log.testSink = { w.append($0) }
    }

    override func tearDown() {
        Magnus._resetForTesting()
        drainMain()
        Log.testSink = nil
        super.tearDown()
    }

    /// Lets everything already queued on the main queue run (user callbacks are delivered there).
    private func drainMain() {
        let e = expectation(description: "main queue drained")
        DispatchQueue.main.async { e.fulfill() }
        wait(for: [e], timeout: 5)
    }

    private func onGlobal(_ body: @escaping () -> Void) {
        let e = expectation(description: "global")
        DispatchQueue.global().async { body(); e.fulfill() }
        wait(for: [e], timeout: 5)
    }

    /// `Magnus.start` with the fakes, then lets its hop to the main thread (the storage gate, the device info) run.
    private func start(_ env: FacadeEnv, token: String = "TOKEN", _ options: MagnusOptions = MagnusOptions()) {
        Magnus._startForTesting(token: token, options: options, environment: env.environment)
        drainMain()
    }

    // MARK: Kept calls are capped

    /// Calls before `start` are kept in memory. Only `track`, `set` and `flush` are capped (at `pendingCap`, the oldest
    /// of them dropped, one warning): a purchase or a state setter is never dropped, and the order of the survivors holds.
    func testKeptCallsAreCapped() {
        XCTAssertEqual(Core.queueCap, Core.pendingCap)
        let core = Core(pendingCap: 3)
        let env = FacadeEnv()
        core.setUID("kept")
        core.track("1", [:])
        core.set("p", .string("v")) // counts with the tracks
        core.track("2", [:])
        core.trackPurchase(MagnusPurchase(transactionId: "t1", productId: "p1", revenue: 1, currency: "USD",
                                          isSubscription: false))
        core.track("3", [:]) // drops "1"
        core.setAttribution(Attribution(source: "src", campaignId: "camp"))
        core.track("4", [:]) // drops prop p
        XCTAssertEqual(warnings.count(containing: "dropped"), 1)
        core.start(token: "TOKEN", options: MagnusOptions(), environment: env.environment)
        drainMain()
        core.queue.sync {
            XCTAssertEqual(env.queued.filter { $0.hasPrefix("event:") && $0 != "event:session_started" },
                           ["event:2", "event:ecommerce_purchase", "event:in_app_success", "event:3", "event:4"])
            XCTAssertEqual(env.queued.filter { $0 == "prop:p" }.count, 0)
        }
        XCTAssertEqual(FileStore(directory: env.dir).get("identity/uid", as: String.self), "kept")
        XCTAssertNotNil(FileStore(directory: env.dir).get("identity/attribution", as: JSONValue.self))
    }

    /// With the real cap: 10 000+ tracks cannot push out a kept purchase or `setUID`.
    func testManyKeptTracksNeverDropPurchasesOrSetters() throws {
        let env = FacadeEnv()
        Magnus.setUID("kept-uid")
        for i in 0..<(Core.pendingCap / 2) { Magnus.track("a\(i)") }
        Magnus.trackPurchase(MagnusPurchase(transactionId: "t1", productId: "p1", revenue: 9.99, currency: "USD",
                                            isSubscription: true))
        for i in 0..<(Core.pendingCap / 2 + 100) { Magnus.track("b\(i)") }
        XCTAssertEqual(warnings.count(containing: "dropped"), 1)
        start(env)
        try onCore {
            XCTAssertEqual(FileStore(directory: env.dir).get("identity/uid", as: String.self), "kept-uid")
            let subtruck = env.http.requests.filter { $0.url.host == "subtruck.magnus.ms" }
            XCTAssertEqual(subtruck.count, 1, "the kept purchase is sent")
            let events = env.queued.filter { $0.hasPrefix("event:") }
            XCTAssertTrue(events.contains("event:ecommerce_purchase"))
            XCTAssertFalse(events.contains("event:a0"), "the oldest tracks went")
            // 10 100 tracks - 10 000 kept = 100 dropped by the pending buffer (a0...a99). The purchase then adds two
            // events to the full 10 000-item event queue, which evicts its two oldest: a100 and a101.
            XCTAssertFalse(events.contains("event:a99"), "the pending buffer drops a0...a99")
            XCTAssertFalse(events.contains("event:a101"), "the full event queue evicts a100 and a101 for the purchase")
            XCTAssertTrue(events.contains("event:a102"), "a102 is the first survivor")
            XCTAssertLessThan(try XCTUnwrap(events.firstIndex(of: "event:ecommerce_purchase")),
                              try XCTUnwrap(events.firstIndex(of: "event:b100")))
        }
    }

    // MARK: Start, quiet mode, callbacks and params

    func testCallsBeforeStartAreReplayedInOrder() {
        let env = FacadeEnv()
        Magnus.track("a", params: ["n": 1])
        Magnus.set("p", "v")
        Magnus.track("b")
        XCTAssertFalse(FileManager.default.fileExists(atPath: env.dir.path), "nothing on disk before start")
        XCTAssertNil(Magnus.appAccountToken)
        start(env)
        onCore {
            XCTAssertEqual(env.queued.filter { $0 != "prop:__last_session__" }, ["event:a", "prop:p", "event:b"])
            XCTAssertEqual(env.queuedItems.first { $0["event_name"] == .string("a") }?["event_params"],
                           .object(["n": .number(1)]))
            XCTAssertTrue(env.http.requests.isEmpty, "the first send is at the first tick")
        }
    }

    func testSecondStartIgnored() {
        let env = FacadeEnv()
        start(env, token: "TOKEN")
        let other = FacadeEnv()
        Magnus._startForTesting(token: "OTHER", options: MagnusOptions(), environment: other.environment)
        XCTAssertEqual(warnings.count(containing: "already started"), 1)
        Magnus.track("e")
        Magnus.flush()
        onCore {
            XCTAssertFalse(env.http.requests.isEmpty)
            XCTAssertEqual(Set(env.http.requests.map { $0.headers["Authorization"] }), ["Bearer TOKEN"])
            XCTAssertTrue(other.http.requests.isEmpty)
            XCTAssertEqual(env.lifecycle.started, 1)
            XCTAssertEqual(other.lifecycle.started, 0)
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: other.dir.path))
    }

    func testEmptyTokenQuietMode() {
        let env = FacadeEnv()
        var configs: [(MagnusConfig, ConfigMeta)] = []
        var readies: [ReadyInfo] = []
        Magnus.config { configs.append(($0, $1)) }
        Magnus.ready { readies.append($0) }
        Magnus.track("before")
        start(env, token: " \n", MagnusOptions(remoteConfig: RemoteConfigOptions(defaults: ["color": "blue", "n": 2])))
        Magnus.track("e")
        Magnus.set("p", 1)
        Magnus.setUID("u")
        Magnus.setAdjustId("adj")
        Magnus.setAttribution(source: "fb", campaignId: nil)
        Magnus.trackPurchase(MagnusPurchase(transactionId: "t", productId: "p", revenue: 1, currency: "USD",
                                            isSubscription: false))
        Magnus.flush()
        onCore {}
        drainMain()

        XCTAssertEqual(configs.count, 1)
        XCTAssertEqual(configs.first?.1.source, .defaults)
        XCTAssertEqual(configs.first?.1.experiments, [])
        XCTAssertEqual(configs.first?.0.string("color"), "blue")
        XCTAssertEqual(configs.first?.0.int("n"), 2)
        XCTAssertEqual(readies.count, 1, "ready without a foreground")
        XCTAssertEqual(readies.first?.sessionNumber, 0)
        XCTAssertEqual(readies.first?.idfm, env.storedIdfm)
        XCTAssertNotNil(UUID(uuidString: readies.first?.idfm ?? ""))
        XCTAssertEqual(Magnus.appAccountToken?.uuidString.lowercased(), env.storedIdfm)

        onCore {
            XCTAssertTrue(env.http.requests.isEmpty)
            XCTAssertEqual(env.lifecycle.started, 0)
            env.lifecycle.foreground()
            env.sched.advance(60)
            XCTAssertTrue(env.http.requests.isEmpty)
        }
        let files = (try? FileManager.default.contentsOfDirectory(atPath: env.dir.path)) ?? []
        XCTAssertEqual(files.filter { $0.hasSuffix(".queue") }, [], "no EvTruck, Mutator or purchase queues")
        XCTAssertNil(FileStore(directory: env.dir).get("identity/uid", as: String.self))
        XCTAssertEqual(warnings.count(containing: "quiet"), 2, "one at start, at most one for the ignored calls")
    }

    /// An `idfm` that exists but cannot be read keeps the SDK off for this launch, and nothing is written.
    func testUnreadableIdfmStaysOff() throws {
        let env = FacadeEnv()
        let idfmPath = FileStore(directory: env.dir).fileURL("identity/idfm")!
        try FileManager.default.createDirectory(at: idfmPath, withIntermediateDirectories: true)
        var configs: [(MagnusConfig, ConfigMeta)] = []
        var readies: [ReadyInfo] = []
        Magnus.config { configs.append(($0, $1)) }
        Magnus.ready { readies.append($0) }
        start(env, token: "TOKEN", MagnusOptions(remoteConfig: RemoteConfigOptions(defaults: ["color": "blue"])))
        onCore {}
        drainMain()
        Magnus.track("x")
        Magnus.flush()
        onCore {}
        drainMain()
        // Registered after the decision: never kept, never called.
        Magnus.ready { readies.append($0) }
        onCore {}
        drainMain()

        XCTAssertEqual(configs.count, 1)
        XCTAssertEqual(configs.first?.1.source, .defaults)
        XCTAssertEqual(configs.first?.0.string("color"), "blue")
        XCTAssertEqual(readies.count, 0)
        onCore { XCTAssertTrue(env.http.requests.isEmpty) }
        XCTAssertEqual(warnings.count(containing: "could not start"), 1)
        XCTAssertNil(Magnus.appAccountToken)
        var isDir: ObjCBool = false
        XCTAssertTrue(FileManager.default.fileExists(atPath: idfmPath.path, isDirectory: &isDir))
        XCTAssertTrue(isDir.boolValue)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: env.dir.path), [idfmPath.lastPathComponent],
                       "nothing was written: no queues, no other identity files")
    }

    func testCallbacksOnceOnMain() {
        let env = FacadeEnv()
        let configs = expectation(description: "config")
        configs.expectedFulfillmentCount = 3
        configs.assertForOverFulfill = true
        let readies = expectation(description: "ready")
        readies.expectedFulfillmentCount = 3
        readies.assertForOverFulfill = true
        var offMain = 0
        let register = {
            Magnus.config { _, meta in
                if !Thread.isMainThread { offMain += 1 }
                XCTAssertEqual(meta.source, .defaults)
                configs.fulfill()
            }
            Magnus.ready { info in
                if !Thread.isMainThread { offMain += 1 }
                XCTAssertEqual(info.sessionNumber, 1)
                readies.fulfill()
            }
        }
        onGlobal(register) // before start
        start(env, MagnusOptions(remoteConfig: RemoteConfigOptions(defaults: ["color": "blue"])))
        onGlobal(register) // started, not ready
        // From a global thread: `queue.sync` called on the main thread would run the block on the main thread.
        onGlobal {
            onCore {
                env.lifecycle.foreground()
                env.sched.advance(3) // no answer: defaults at the session's timeout
            }
        }
        drainMain()
        onGlobal(register) // after readiness
        wait(for: [configs, readies], timeout: 5)
        onCore { env.lifecycle.foreground() }
        drainMain()
        drainMain()
        XCTAssertEqual(offMain, 0)
    }

    /// Callbacks run in registration order, from every slot: before `start`, after it but before delivery, after
    /// delivery (after the earlier ones). The arrays are only touched on the main thread.
    func testCallbacksKeepRegistrationOrder() {
        let env = FacadeEnv()
        let configs = expectation(description: "config")
        configs.expectedFulfillmentCount = 4
        configs.assertForOverFulfill = true
        let readies = expectation(description: "ready")
        readies.expectedFulfillmentCount = 4
        readies.assertForOverFulfill = true
        var configOrder: [Int] = []
        var readyOrder: [Int] = []
        let register = { (n: Int) in
            Magnus.config { _, _ in
                configOrder.append(n)
                configs.fulfill()
            }
            Magnus.ready { _ in
                readyOrder.append(n)
                readies.fulfill()
            }
        }
        onGlobal { (1...2).forEach(register) } // before start
        start(env, MagnusOptions(remoteConfig: RemoteConfigOptions(defaults: ["color": "blue"])))
        onGlobal { register(3) } // started, before ready
        onGlobal { onCore {} } // 3 is registered on the core queue
        drainMain()
        XCTAssertEqual(configOrder, [], "nothing is delivered before the first foreground")
        XCTAssertEqual(readyOrder, [])
        // From a global thread: `queue.sync` called on the main thread would run the block on the main thread.
        onGlobal {
            onCore {
                env.lifecycle.foreground()
                env.sched.advance(3) // no answer: defaults at the session's timeout
            }
        }
        drainMain()
        XCTAssertEqual(configOrder, [1, 2, 3])
        XCTAssertEqual(readyOrder, [1, 2, 3])
        onGlobal { register(4) } // after delivery
        wait(for: [configs, readies], timeout: 5)
        XCTAssertEqual(configOrder, [1, 2, 3, 4])
        XCTAssertEqual(readyOrder, [1, 2, 3, 4])
    }

    func testReadyAfterFirstForeground() {
        let env = FacadeEnv()
        var infos: [ReadyInfo] = []
        Magnus.ready { infos.append($0) }
        start(env)
        onCore {}
        drainMain()
        XCTAssertTrue(infos.isEmpty, "no ready before the first foreground")
        onCore { XCTAssertFalse(env.queued.contains("event:session_started")) }

        onCore { env.lifecycle.foreground() }
        drainMain()
        XCTAssertEqual(infos.count, 1)
        XCTAssertEqual(infos.first?.sessionNumber, 1)
        XCTAssertEqual(infos.first?.idfm, env.storedIdfm)
        onCore {
            XCTAssertTrue(env.queued.contains("event:session_first"))
            XCTAssertTrue(env.queued.contains("event:session_started"))
            env.lifecycle.foreground()
        }
        drainMain()
        XCTAssertEqual(infos.count, 1, "a return from the background is not a new session")
    }

    func testAppAccountTokenIsIdfm() {
        let env = FacadeEnv()
        XCTAssertNil(Magnus.appAccountToken)
        start(env)
        onCore {}
        let idfm = env.storedIdfm
        XCTAssertNotNil(idfm)
        XCTAssertEqual(Magnus.appAccountToken, idfm.flatMap { UUID(uuidString: $0) })
        XCTAssertEqual(Magnus.appAccountToken?.uuidString.lowercased(), idfm)
        var fromGlobal: UUID?
        onGlobal { fromGlobal = Magnus.appAccountToken }
        XCTAssertEqual(fromGlobal, Magnus.appAccountToken)
    }

    func testUnsupportedParamsDropEvent() {
        let env = FacadeEnv()
        start(env)
        Magnus.track("bad", params: ["d": Date()])
        Magnus.track("nan", params: ["x": Double.nan])
        Magnus.set("when", Date())
        Magnus.set("inf", Double.infinity)
        Magnus.track("good", params: ["nested": ["a": [1, "two", true, NSNull()]] as [String: Any]])
        Magnus.set("null", nil)
        onCore {
            let queued = env.queued.filter { $0 != "prop:__last_session__" }
            XCTAssertEqual(queued, ["event:good", "prop:null"])
            XCTAssertEqual(env.queuedItems.first { $0["event_name"] == .string("good") }?["event_params"],
                           json(#"{"nested":{"a":[1,"two",true,null]}}"#))
        }
        XCTAssertEqual(warnings.count(containing: "\"bad\""), 1)
        XCTAssertEqual(warnings.count(containing: "\"nan\""), 1)
        XCTAssertEqual(warnings.count(containing: "\"when\""), 1)
        XCTAssertEqual(warnings.count(containing: "\"inf\""), 1)
    }

    // MARK: Protected data, threads, the background task and bad defaults

    func testCallsWhileProtectedDataIsUnavailableWaitForIt() {
        let env = FacadeEnv(protectedDataAvailable: false)
        start(env)
        Magnus.setUID("u1")
        Magnus.track("a")
        Magnus.set("p", "v")
        Magnus.track("b")
        onCore {
            XCTAssertTrue(env.http.requests.isEmpty)
            XCTAssertEqual(env.lifecycle.started, 0)
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: env.dir.path), "no file before protected data")
        XCTAssertNil(Magnus.appAccountToken, "idfm is unknown until the storage can be read")
        XCTAssertEqual(env.deviceBuiltOnMain, [])

        env.gate.open()
        onCore {
            XCTAssertEqual(env.queued.filter { $0 != "prop:__last_session__" }, ["event:a", "prop:p", "event:b"])
            XCTAssertEqual(env.lifecycle.started, 1)
        }
        XCTAssertEqual(FileStore(directory: env.dir).get("identity/uid", as: String.self), "u1")
        XCTAssertEqual(Magnus.appAccountToken?.uuidString.lowercased(), env.storedIdfm)
        XCTAssertEqual(env.deviceBuiltOnMain, [true])
    }

    /// Locked (protected data unavailable) but the storage reads back a probe file: the SDK starts at once.
    func testProbeOpensTheGateWhileProtectedDataIsUnavailable() {
        let env = FacadeEnv()
        env.customGate = RecheckingGate.forStorage(directory: env.dir, isProtectedDataAvailable: { false },
                                                   subscribe: { _ in {} })
        start(env)
        Magnus.track("a")
        onCore {
            XCTAssertEqual(env.lifecycle.started, 1)
            XCTAssertTrue(env.queued.contains("event:a"))
        }
        XCTAssertEqual(Magnus.appAccountToken?.uuidString.lowercased(), env.storedIdfm)
    }

    /// The storage cannot be read yet: calls are kept; a re-check signal (unlock, didBecomeActive,
    /// willEnterForeground) that finds it readable opens the gate, once, and removes the observers.
    func testUnreadableStorageWaitsForARecheck() throws {
        let env = FacadeEnv()
        FileManager.default.createFile(atPath: env.dir.path, contents: Data()) // writes fail: a file in its place
        var recheck: (() -> Void)?
        var unsubscribed = 0
        env.customGate = RecheckingGate.forStorage(directory: env.dir, isProtectedDataAvailable: { false },
                                                   subscribe: { r in recheck = r; return { unsubscribed += 1 } })
        start(env)
        Magnus.track("a")
        onCore { XCTAssertEqual(env.lifecycle.started, 0) }
        XCTAssertNil(Magnus.appAccountToken)
        recheck?() // still unreadable
        onCore { XCTAssertEqual(env.lifecycle.started, 0) }
        XCTAssertEqual(unsubscribed, 0)

        try FileManager.default.removeItem(at: env.dir)
        recheck?()
        onCore {
            XCTAssertEqual(env.lifecycle.started, 1)
            XCTAssertTrue(env.queued.contains("event:a"))
        }
        XCTAssertEqual(unsubscribed, 1)
        XCTAssertNotNil(Magnus.appAccountToken)
        recheck?()
        onCore { XCTAssertEqual(env.lifecycle.started, 1) }
        XCTAssertEqual(env.deviceBuiltOnMain, [true])
    }

    /// An event keeps the time of the public call, also when it was kept before `start` or while the gate was
    /// closed and replayed much later.
    func testKeptEventsKeepTheirCallTime() {
        let env = FacadeEnv(protectedDataAvailable: false)
        let beforeEarly = wallMs()
        Magnus.track("early")
        let afterEarly = wallMs()
        start(env)
        let beforeLocked = wallMs()
        Magnus.track("locked")
        let afterLocked = wallMs()
        Thread.sleep(forTimeInterval: 0.05)
        onCore { env.sched.advance(3600) }
        let opened = wallMs()
        env.gate.open()
        onCore {
            func time(_ name: String) -> Double? {
                guard case .number(let t)? = env.queuedItems.first(where: { $0["event_name"] == .string(name) })?["event_time_ms"]
                else { return nil }
                return t
            }
            let early = time("early") ?? 0
            let locked = time("locked") ?? 0
            XCTAssertTrue(beforeEarly <= early && early <= afterEarly, "\(early) not in [\(beforeEarly), \(afterEarly)]")
            XCTAssertTrue(beforeLocked <= locked && locked <= afterLocked, "\(locked) not in [\(beforeLocked), \(afterLocked)]")
            XCTAssertLessThan(locked, opened)
            env.lifecycle.foreground()
            XCTAssertEqual(time("session_started"), env.sched.time, "session events keep their own time")
        }
    }

    /// A nil `Optional` boxed in `Any` is JSON null, in `track` params (nested too) and in `set`.
    func testBoxedNilsAreNull() {
        let env = FacadeEnv()
        start(env)
        let none: String? = nil
        let doubleNone: String?? = .some(nil)
        Magnus.track("e", params: ["k": none as Any, "nested": ["n": none as Any, "d": doubleNone as Any]])
        let boxed: Any = none as Any
        Magnus.set("p", boxed)
        Magnus.set("q", doubleNone)
        Magnus.set("r", Optional<Int>.some(3) as Any)
        onCore {
            XCTAssertEqual(env.queuedItems.first { $0["event_name"] == .string("e") }?["event_params"],
                           json(#"{"k":null,"nested":{"d":null,"n":null}}"#))
            let props = env.queuedItems.filter { $0["kind"] == .string("prop") }
            XCTAssertEqual(props.first { $0["name"] == .string("p") }?["value"], .string(""))
            XCTAssertEqual(props.first { $0["name"] == .string("q") }?["value"], .string(""))
            XCTAssertEqual(props.first { $0["name"] == .string("r") }?["value"], .string("3"))
        }
        XCTAssertEqual(warnings.all, [])
    }

    func testQueuesLiveUnderTheStorageDirectory() {
        let env = FacadeEnv()
        start(env)
        Magnus.trackPurchase(MagnusPurchase(transactionId: "t", productId: "p", revenue: 1, currency: "USD",
                                            isSubscription: false))
        onCore {}
        let files = Set((try? FileManager.default.contentsOfDirectory(atPath: env.dir.path)) ?? [])
        XCTAssertTrue(files.isSuperset(of: [Core.evtruckQueueDirectory, Core.variantsQueueDirectory,
                                            Core.purchasesQueueDirectory]), "\(files)")
    }

    func testStartOffMainBuildsDeviceInfoOnMain() {
        let env = FacadeEnv()
        onGlobal { Magnus._startForTesting(token: "TOKEN", options: MagnusOptions(), environment: env.environment) }
        drainMain()
        onCore { XCTAssertEqual(env.lifecycle.started, 1) }
        XCTAssertEqual(env.deviceBuiltOnMain, [true])
    }

    /// Even on the main thread `start` only records the call: the storage is read after an asynchronous hop to main
    /// (so `UIApplication` exists when `start` runs before `UIApplicationMain`), then on the core queue.
    func testStartDoesNoWorkOnTheCallingThread() {
        let env = FacadeEnv()
        Magnus._startForTesting(token: "TOKEN", options: MagnusOptions(), environment: env.environment)
        onCore {}
        XCTAssertFalse(FileManager.default.fileExists(atPath: env.dir.path))
        XCTAssertEqual(env.deviceBuiltOnMain, [])
        drainMain()
        onCore { XCTAssertEqual(env.lifecycle.started, 1) }
        XCTAssertNotNil(env.storedIdfm)
    }

    func testBackgroundFlushHoldsTheTaskUntilTheBatchIsDone() {
        let env = FacadeEnv()
        start(env)
        Magnus.track("e")
        onCore {
            env.lifecycle.background()
            XCTAssertEqual(env.eventRequests.count, 1, "sent at once, not at the tick")
            XCTAssertEqual(env.lifecycle.backgroundDone, 0, "held while the batch is in flight")
            env.http.respondAll(http200)
            XCTAssertEqual(env.lifecycle.backgroundDone, 1)
        }
    }

    func testBackgroundHoldsTheTaskUntilEventsAndPurchasesAreDone() {
        let env = FacadeEnv()
        start(env)
        Magnus.track("e")
        Magnus.trackPurchase(MagnusPurchase(transactionId: "t1", productId: "p1", revenue: 1, currency: "USD",
                                            isSubscription: false))
        onCore {
            func subtruck() -> [HTTPRequest] { env.http.requests.filter { $0.url.host == "subtruck.magnus.ms" } }
            func evtruck() -> [Int] { env.http.indices(path: "/collector/event") }
            XCTAssertEqual(subtruck().count, 1)
            env.http.respond(env.http.requests.firstIndex { $0.url.host == "subtruck.magnus.ms" }!,
                             .failure(.status(500)))
            env.lifecycle.background()
            XCTAssertEqual(evtruck().count, 1, "events sent at once")
            XCTAssertEqual(subtruck().count, 2, "the purchase sent at once, not at the retry")
            XCTAssertEqual(env.lifecycle.backgroundDone, 0)
            env.http.respond(evtruck()[0], http200)
            XCTAssertEqual(env.lifecycle.backgroundDone, 0, "the second part of the EvTruck batch is not answered yet")
            // The `/collector/user-property` request (`__last_session__`, device props) is the second request of the
            // same EvTruck batch, sent together with the events; the purchase is not part of it.
            env.http.respond(env.http.indices(path: "/collector/user-property")[0], http200)
            XCTAssertEqual(env.lifecycle.backgroundDone, 0, "the purchase is still pending")
            env.http.respond(env.http.requests.lastIndex { $0.url.host == "subtruck.magnus.ms" }!, http200)
            XCTAssertEqual(env.lifecycle.backgroundDone, 1)
        }
    }

    func testBackgroundHoldsTheTaskUntilAPendingVariantIsSent() {
        let env = FacadeEnv()
        let variantPath = "/api/v2.0/experiment-variant"
        // A variant item left by an earlier process, as the SDK writes it.
        let item = #"{"variants":[{"experiment_id":10,"variant_id":101}],"source":null,"campaign_id":null}"#
        let variantDir = env.dir.appendingPathComponent(Core.variantsQueueDirectory, isDirectory: true)
        XCTAssertTrue(FileQueue(directory: variantDir, cap: Core.queueCap).enqueue(Data(item.utf8)))
        start(env)
        onCore {
            XCTAssertEqual(env.http.indices(path: variantPath).count, 1, "the leftover is sent at start")
            env.http.respond(env.http.indices(path: variantPath)[0], .failure(.status(500)))
            env.lifecycle.background()
            XCTAssertEqual(env.http.indices(path: variantPath).count, 2, "retried at once, not at the tick")
            for i in env.http.pending where !env.http.indices(path: variantPath).contains(i) {
                env.http.respond(i, http200)
            }
            XCTAssertEqual(env.lifecycle.backgroundDone, 0, "held while the variant is in flight")
            env.http.respond(env.http.indices(path: variantPath)[1], http200)
            XCTAssertEqual(env.lifecycle.backgroundDone, 1)
        }
    }

    func testEachBackgroundEventEndsItsTaskOnce() {
        let env = FacadeEnv()
        start(env)
        Magnus.trackPurchase(MagnusPurchase(transactionId: "t1", productId: "p1", revenue: 1, currency: "USD",
                                            isSubscription: false))
        onCore {
            func subtruck() -> [HTTPRequest] { env.http.requests.filter { $0.url.host == "subtruck.magnus.ms" } }
            XCTAssertEqual(subtruck().count, 1, "the purchase is in flight")
            env.lifecycle.background()
            env.lifecycle.background()
            XCTAssertEqual(subtruck().count, 1, "the second background does not send it again")
            XCTAssertEqual(env.lifecycle.backgroundDone, 0)
            env.http.respondAll(http200)
            XCTAssertEqual(env.lifecycle.backgroundDone, 2)
        }
    }

    func testUnconvertibleDefaultsAreNotQuietMode() {
        let env = FacadeEnv()
        var metas: [ConfigMeta] = []
        Magnus.config { metas.append($1) }
        start(env, MagnusOptions(remoteConfig: RemoteConfigOptions(defaults: ["d": Date()])))
        Magnus.track("e")
        Magnus.flush()
        onCore {
            XCTAssertEqual(env.eventRequests.count, 1, "EvTruck runs")
            XCTAssertEqual(env.configRequests, [], "remote config is off")
            env.lifecycle.foreground()
        }
        drainMain()
        XCTAssertEqual(metas.map { $0.source }, [.defaults])
        XCTAssertEqual(warnings.count(containing: "quiet"), 0)
    }

    // MARK: Wiring

    func testFirstForegroundSessionThenReadyThenConfig() {
        let env = FacadeEnv()
        var log: [String] = []
        Magnus.ready { log.append("ready \($0.sessionNumber)") }
        Magnus.config { c, m in log.append("config \(m.source) \(c.string("color"))") }
        start(env, MagnusOptions(remoteConfig: RemoteConfigOptions(defaults: ["color": "blue"])))
        onCore {
            XCTAssertEqual(env.configRequests, [0], "the request starts at start")
            env.http.respond(0, .success(Data(mutatorResponse.utf8)))
        }
        drainMain()
        XCTAssertEqual(log, [], "activation waits for the session")
        onCore {
            env.lifecycle.foreground()
            XCTAssertEqual(env.queued.filter { $0.hasPrefix("event:session") }, ["event:session_first",
                                                                                "event:session_started"])
            XCTAssertTrue(env.queued.contains("prop:__geo_country__"), "activated after the session began")
        }
        drainMain()
        XCTAssertEqual(log, ["ready 1", "config network net"])
    }

    func testLaterForegroundRefreshesAStaleConfig() {
        let env = FacadeEnv()
        start(env, MagnusOptions(remoteConfig: RemoteConfigOptions(defaults: ["color": "blue"], ttl: 60)))
        onCore {
            env.http.respond(0, .success(Data(mutatorResponse.utf8)))
            env.lifecycle.foreground()
            env.sched.advance(30)
            env.lifecycle.foreground()
            XCTAssertEqual(env.configRequests.count, 1, "cache still fresh")
            env.sched.advance(31)
            env.lifecycle.foreground()
            XCTAssertEqual(env.configRequests.count, 2, "stale: refreshed into the cache")
        }
    }

    func testSetAdjustIdEndsTheMmpIdWait() {
        let env = FacadeEnv()
        start(env, MagnusOptions(mmpIdTimeout: 8))
        Magnus.track("e")
        onCore {
            env.sched.advance(5)
            XCTAssertEqual(env.eventRequests, [], "waiting for an MMP id")
        }
        Magnus.setAdjustId("")
        onCore { XCTAssertEqual(env.eventRequests, [], "an empty id is ignored") }
        XCTAssertEqual(warnings.count(containing: "setAdjustId"), 1)
        Magnus.setAdjustId("adj-1")
        onCore {
            XCTAssertEqual(env.eventRequests.count, 1, "sent as soon as the id arrives")
            XCTAssertEqual(env.http.bodies(path: "/collector/event").first?["adjust_uid"], .string("adj-1"))
        }
    }

    func testSetAppsFlyerIdEndsTheMmpIdWait() {
        let env = FacadeEnv()
        start(env, MagnusOptions(mmpIdTimeout: 8))
        Magnus.track("e")
        Magnus.setAppsFlyerId("af-1")
        onCore {
            XCTAssertEqual(env.eventRequests.count, 1)
            XCTAssertEqual(env.http.bodies(path: "/collector/event").first?["appsflyer_uid"], .string("af-1"))
        }
    }

    func testSetAttributionEndsTheAttributionWait() {
        let env = FacadeEnv()
        start(env, MagnusOptions(remoteConfig: RemoteConfigOptions(defaults: [:]), attributionTimeout: 5))
        onCore { XCTAssertEqual(env.configRequests, [], "waiting for the attribution") }
        Magnus.setAttribution(source: "fb", campaignId: "7")
        onCore {
            XCTAssertEqual(env.configRequests.count, 1)
            let query = env.configRequests.first.flatMap { env.http.requests[$0].url.query } ?? ""
            XCTAssertTrue(query.contains("source=fb"), query)
            XCTAssertTrue(query.contains("campaign_id=7"), query)
        }
    }

    func testAttributionSetBeforeStartIsInTheFirstConfigRequest() {
        let env = FacadeEnv()
        Magnus.setAttribution(source: "tt", campaignId: nil)
        start(env, MagnusOptions(remoteConfig: RemoteConfigOptions(defaults: [:])))
        onCore {
            let query = env.configRequests.first.flatMap { env.http.requests[$0].url.query } ?? ""
            XCTAssertTrue(query.contains("source=tt"), query)
        }
    }

    func testSetUIDIsSent() {
        let env = FacadeEnv()
        start(env)
        Magnus.setUID("user-1")
        Magnus.track("e")
        Magnus.flush()
        onCore {
            XCTAssertEqual(env.http.bodies(path: "/collector/event").first?["uid"], .string("user-1"))
            env.http.respondAll(http200)
        }
        Magnus.setUID(nil)
        Magnus.track("e2")
        Magnus.flush()
        onCore { XCTAssertEqual(env.http.bodies(path: "/collector/event").last?["uid"], .null) }
    }

    func testTrackPurchase() {
        let env = FacadeEnv()
        start(env)
        Magnus.trackPurchase(MagnusPurchase(transactionId: "t1", productId: "p1", revenue: 9.99, currency: "USD",
                                            isSubscription: true))
        onCore {
            let subtruck = env.http.requests.filter { $0.url.host == "subtruck.magnus.ms" }
            XCTAssertEqual(subtruck.count, 1)
            XCTAssertTrue(env.queued.contains("event:ecommerce_purchase"))
            XCTAssertTrue(env.queued.contains("event:subscription_success"))
        }
    }

    /// Like `track`: the purchase events keep the time of the public call, also when the call was kept while
    /// the storage could not be used.
    func testKeptPurchaseEventsKeepTheirCallTime() {
        let env = FacadeEnv(protectedDataAvailable: false)
        start(env)
        let before = wallMs()
        Magnus.trackPurchase(MagnusPurchase(transactionId: "t1", productId: "p1", revenue: 1, currency: "USD",
                                            isSubscription: false))
        let after = wallMs()
        Thread.sleep(forTimeInterval: 0.05)
        onCore { env.sched.advance(3600) }
        env.gate.open()
        onCore {
            let times: [Double] = env.queuedItems.compactMap { item in
                guard item["kind"] == .string("event"), case .number(let t)? = item["event_time_ms"] else { return nil }
                return t
            }
            XCTAssertEqual(times.count, 2, "ecommerce_purchase and in_app_success")
            for t in times { XCTAssertTrue(before <= t && t <= after, "\(t) not in [\(before), \(after)]") }
        }
    }

    func testFlushSendsNow() {
        let env = FacadeEnv()
        start(env)
        Magnus.track("e")
        onCore { XCTAssertEqual(env.eventRequests, []) }
        Magnus.flush()
        onCore { XCTAssertEqual(env.eventRequests.count, 1) }
    }

    func testConfigAsync() {
        let env = FacadeEnv()
        start(env)
        let done = expectation(description: "async config")
        Task {
            let (config, meta) = await Magnus.config()
            XCTAssertEqual(meta.source, .defaults)
            XCTAssertNil(config.value("anything"))
            done.fulfill()
        }
        onCore { env.lifecycle.foreground() }
        wait(for: [done], timeout: 5)
    }

    func testDebugOption() {
        let env = FacadeEnv()
        start(env, MagnusOptions(debug: true))
        onCore { XCTAssertTrue(Log.debugEnabled) }
    }

    func testAppVersionOptionReachesTheDeviceInfo() {
        let env = FacadeEnv()
        start(env, MagnusOptions(appVersion: "9.9.9"))
        XCTAssertEqual(env.deviceAppVersions, ["9.9.9"])
    }

    /// Without UIKit (host builds) the process counts as in the foreground from `start`.
    func testProcessLifecycleForegroundsOnceAtStart() {
        let lifecycle = ProcessLifecycle()
        var seen: [Bool] = []
        lifecycle.onForeground = { seen.append($0) }
        lifecycle.start()
        lifecycle.start()
        XCTAssertEqual(seen, [true])
    }

    func testOptionDefaults() {
        let o = MagnusOptions()
        XCTAssertNil(o.remoteConfig)
        XCTAssertEqual(o.attributionTimeout, 0)
        XCTAssertEqual(o.mmpIdTimeout, 0)
        XCTAssertNil(o.appVersion)
        XCTAssertFalse(o.debug)
    }
}
