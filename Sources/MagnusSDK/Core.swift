import Foundation
#if canImport(UIKit)
import UIKit
#endif

// MARK: - Protected data

/// Tells when the SDK may use its files. iOS data protection can make them unusable: the SDK writes its files with the
/// class `completeUntilFirstUserAuthentication` (`FileStore.writeOptions`, whatever the app's default class is),
/// and such files cannot be created or read after a reboot until the first unlock. A background launch (silent push,
/// background fetch, BGTask) can happen at such a time. Using the files then would fail: the stored `idfm` could not
/// be read (Identity throws and Magnus stays off for the launch) and nothing could be queued. So nothing touches the
/// storage until the gate is open.
protocol ProtectedDataGate: AnyObject {
    /// Called on the main thread. Runs `body` once, on the main thread, when the storage can be used: at once if it
    /// already can.
    func whenAvailable(_ body: @escaping () -> Void)
}

/// Platforms without data protection to wait for (no UIKit: the host builds).
final class NoProtectedDataGate: ProtectedDataGate {
    func whenAvailable(_ body: @escaping () -> Void) { body() }
}

/// Open when `check()` is true; otherwise `check()` runs again on every re-check signal until it is. Opens exactly
/// once, then removes its signal subscription. Main thread only (`check`, signals and `body`).
///
/// `subscribe(recheck)` starts delivering signals (on the main thread) and returns the function that stops them. It is
/// called before the first check, so a signal between the two is not missed. While it waits, the subscription keeps
/// this object alive.
final class RecheckingGate: ProtectedDataGate {
    private let check: () -> Bool
    private let subscribe: (_ recheck: @escaping () -> Void) -> (() -> Void)
    private var body: (() -> Void)?
    private var unsubscribe: (() -> Void)?
    private var opened = false

    init(check: @escaping () -> Bool, subscribe: @escaping (_ recheck: @escaping () -> Void) -> (() -> Void)) {
        self.check = check
        self.subscribe = subscribe
    }

    func whenAvailable(_ body: @escaping () -> Void) {
        guard self.body == nil, !opened else { return }
        self.body = body
        let stop = subscribe { [self] in self.recheck() }
        if opened {
            stop() // a signal during `subscribe` already opened the gate
        } else {
            unsubscribe = stop
            recheck()
            if !opened { Log.debug("the storage cannot be used yet (data protection): Magnus waits") }
        }
    }

    private func recheck() {
        guard !opened, let body = body, check() else { return }
        opened = true
        self.body = nil
        unsubscribe?()
        unsubscribe = nil
        body()
    }

    /// Open when protected data is available (the device is unlocked), or else when a probe file written into
    /// `directory` through `FileStore`'s own write path reads back (the class the SDK's files really get is readable
    /// now: it is while locked, once the device was unlocked after the reboot). A missing file (e.g. no `idfm` yet) is
    /// never taken as open. The probe runs only while protected data is unavailable.
    static func forStorage(directory: URL, isProtectedDataAvailable: @escaping () -> Bool,
                           subscribe: @escaping (_ recheck: @escaping () -> Void) -> (() -> Void)) -> RecheckingGate {
        RecheckingGate(
            check: { isProtectedDataAvailable() || FileStore(directory: directory).canReadAndWrite() },
            subscribe: subscribe)
    }

    #if canImport(UIKit)
    /// `forStorage` with `UIApplication.isProtectedDataAvailable`, re-checked on `protectedDataDidBecomeAvailable`,
    /// `didBecomeActive` and `willEnterForeground` (whichever opens it first).
    static func uiKit(directory: URL) -> RecheckingGate {
        forStorage(
            directory: directory,
            // `check` runs only on the main thread: in `whenAvailable` (which `Core.start` calls from a main-queue
            // block) and on a signal (the observers below run on `.main`).
            isProtectedDataAvailable: { MainActor.assumeIsolated { UIApplication.shared.isProtectedDataAvailable } },
            subscribe: { recheck in
                let center = NotificationCenter.default
                let names = [UIApplication.protectedDataDidBecomeAvailableNotification,
                             UIApplication.didBecomeActiveNotification,
                             UIApplication.willEnterForegroundNotification]
                // Hand-off: `subscribe` is done with `recheck` once the observers hold it; only they call it, all on
                // the main queue (`queue: .main`), so one at a time and on the main thread, as the gate requires.
                let recheck = HandOff(value: recheck)
                let observers = names.map { name in
                    center.addObserver(forName: name, object: nil, queue: .main) { _ in recheck.value() }
                }
                return { observers.forEach { center.removeObserver($0) } }
            })
    }
    #endif
}

/// Platforms without UIKit (the host builds): the process counts as in the foreground from `start`, so the session,
/// `ready` and the config activation happen at once. It never goes to the background.
final class ProcessLifecycle: AppLifecycle {
    var onForeground: ((_ first: Bool) -> Void)?
    var onBackground: ((_ done: @escaping () -> Void) -> Void)?
    private var started = false

    /// Core queue.
    func start() {
        guard !started else { return }
        started = true
        onForeground?(true)
    }
}

// MARK: - Environment

/// What the SDK runs on. `system()` in apps; tests substitute fakes (`Magnus._startForTesting`).
struct MagnusEnvironment {
    /// The storage directory: the key-value files and, in subdirectories, the durable queues (all excluded from
    /// backups through the directory).
    var directory: URL
    var makeHTTP: (_ callbackQueue: DispatchQueue) -> HTTPClient
    var makeScheduler: (_ queue: DispatchQueue) -> Scheduler
    /// Its callbacks must arrive on `queue` (the core queue).
    var makeLifecycle: (_ queue: DispatchQueue) -> AppLifecycle
    /// Called on the main thread: the system implementation reads `UIDevice`.
    var makeDevice: (_ appVersion: String?) -> DeviceInfoProvider
    var random: RandomSource
    var protectedData: ProtectedDataGate

    static func system() -> MagnusEnvironment {
        let directory = FileStore.defaultDirectory()
        #if canImport(UIKit)
        let lifecycle: (DispatchQueue) -> AppLifecycle = { UIKitLifecycle(queue: $0) }
        let gate: ProtectedDataGate = RecheckingGate.uiKit(directory: directory)
        #else
        let lifecycle: (DispatchQueue) -> AppLifecycle = { _ in ProcessLifecycle() }
        let gate: ProtectedDataGate = NoProtectedDataGate()
        #endif
        return MagnusEnvironment(
            directory: directory,
            makeHTTP: { URLSessionHTTPClient(callbackQueue: $0) },
            makeScheduler: { QueueScheduler(queue: $0) },
            makeLifecycle: lifecycle,
            makeDevice: { SystemDeviceInfo(appVersion: $0) },
            random: SystemRandom(),
            protectedData: gate)
    }
}

// MARK: - Core

/// The engine behind `Magnus`.
///
/// Threads:
/// - Public calls come from any thread. Until the storage is up they are kept in memory, in order (`pending`, under
///   `lock`): before `start`, and after it while the storage cannot be used. Only `track`, `set` and
///   `flush` calls are capped, at `pendingCap` (the oldest of them dropped first): a purchase or a state setter
///   (`setUID`, `setAdjustId`, `setAppsFlyerId`, `setAttribution`) is never dropped. Nothing is written and nothing
///   is sent meanwhile. Afterwards each call runs on the core queue `ms.magnus.core`, where every component lives.
/// - `start` records the call and hops to the main thread once (always asynchronously, so `UIApplication` exists
///   even when `start` runs before `UIApplicationMain`). There it waits until the storage can be used and builds
///   the device info, which reads `UIDevice`; then it builds the components on the core queue.
/// - `config` and `ready` callbacks are `@MainActor`: the SDK calls each one once, in registration order, directly
///   inside a `DispatchQueue.main.async` block, which Swift treats as main-actor isolated (no hop, no runtime check).
///   So they run on the main thread, and what they capture is used there.
///
/// Startup on the core queue: Identity → EvTruck.start → Purchases.start → the calls kept before → RemoteConfig.start
/// → lifecycle.start. First foreground: Session.begin → `ready` → RemoteConfig.sessionBegan; later foregrounds:
/// RemoteConfig.foregrounded; background: the EvTruck, SubTruck and variant flushes inside one background task.
///
/// Quiet mode (an empty token only; defaults that are not JSON turn off just Mutator): only Identity is built (for
/// `idfm`); `config` gives the defaults and `ready` `{idfm, sessionNumber: 0}` at once; no network, no lifecycle;
/// every other call is ignored with one warning.
///
/// Stays off (the stored `idfm` exists but cannot be read): `config` gives the defaults, `ready` is never called, every
/// other call is ignored with one warning, nothing is written, and the next launch tries again.
///
/// `@unchecked Sendable`: every mutable member has one guard. Under `lock`: `startCalled`, `running`, `pending`,
/// `pendingCapped`, `pendingOverflowWarned`, `idfm`. Confined to `queue`: `components`, `ignoredWarned`,
/// `ignoredReason`, `readyClosed`, `configResult`, `configCallbacks`, `readyInfo`, `readyCallbacks`. Immutable:
/// `queue`, `lock`, `pendingCap`.
final class Core: @unchecked Sendable {
    static let queueCap = 10_000
    /// The most `track`/`set`/`flush` calls kept in memory before the storage is up.
    static let pendingCap = queueCap
    // Queue directories inside the storage directory. FileStore escapes `.` in its file names, so a name with a dot
    // can never collide with a key's file.
    static let evtruckQueueDirectory = "evtruck.queue"
    static let variantsQueueDirectory = "variants.queue"
    static let purchasesQueueDirectory = "purchases.queue"

    let queue = DispatchQueue(label: "ms.magnus.core")

    // MARK: Under `lock` (any thread)
    private let lock = NSLock()
    private var startCalled = false
    /// The storage is up: calls go straight to the core queue.
    private var running = false
    private struct Kept {
        let call: @Sendable () -> Void
        let capped: Bool
    }
    private var pending: [Kept] = []
    /// How many of `pending` are capped calls.
    private var pendingCapped = 0
    private var pendingOverflowWarned = false
    private let pendingCap: Int
    private var idfm: String?

    // MARK: Core queue only
    private struct Components {
        let identity: Identity
        let evtruck: EvTruck
        let session: Session
        let purchases: Purchases
        let remoteConfig: RemoteConfig
        let lifecycle: AppLifecycle
    }

    /// nil before the storage is up, in quiet mode and while the SDK stays off.
    private var components: Components?
    private var ignoredWarned = false
    /// Why calls are ignored while there are no components (quiet mode, or the stay-off after a failed start).
    private var ignoredReason: String?
    /// No `ready` will ever follow: new callbacks are dropped.
    private var readyClosed = false
    private var configResult: ConfigResult?
    private var configCallbacks: [@MainActor (MagnusConfig, ConfigMeta) -> Void] = []
    private var readyInfo: ReadyInfo?
    private var readyCallbacks: [@MainActor (ReadyInfo) -> Void] = []

    init(pendingCap: Int = Core.pendingCap) {
        self.pendingCap = pendingCap
    }

    // MARK: - Start

    func start(token rawToken: String, options: MagnusOptions, environment env: MagnusEnvironment) {
        lock.lock()
        let first = !startCalled
        startCalled = true
        lock.unlock()
        guard first else {
            Log.warn("start: Magnus is already started, this call is ignored")
            return
        }
        Log.debugEnabled = options.debug
        let token = rawToken.trimmingCharacters(in: .whitespacesAndNewlines)
        let quiet = token.isEmpty
        if quiet {
            Log.warn("start: empty token, Magnus runs in quiet mode: nothing is recorded or sent, config gives the defaults")
        }
        // Hand-off: `start` is done with `env` and `options`; the main thread, then `boot`, use them.
        let started = HandOff(value: (env: env, options: options))
        DispatchQueue.main.async { [self] in
            started.value.env.protectedData.whenAvailable { [self] in
                let device = quiet ? nil : started.value.env.makeDevice(started.value.options.appVersion)
                // Hand-off: the main thread is done with `device`, `env` and `options`; only `boot` uses them.
                let built = HandOff(value: device)
                queue.async {
                    self.boot(token: token, options: started.value.options, device: built.value, env: started.value.env)
                }
            }
        }
    }

    /// Core queue. `device == nil`: quiet mode.
    private func boot(token: String, options: MagnusOptions, device: DeviceInfoProvider?, env: MagnusEnvironment) {
        let store = FileStore(directory: env.directory)
        let identity: Identity
        do {
            identity = try Identity(store: store)
        } catch {
            Log.warn("start: cannot read the identifiers: \(error)")
            stayOff("Magnus could not start (config gives the defaults)", options: options)
            return
        }
        lock.lock()
        idfm = identity.idfm
        lock.unlock()

        guard let device = device else {
            ignoredReason = "Magnus is in quiet mode (empty token); calls other than config and ready are ignored"
            deliverConfig(Core.defaultsResult(options.remoteConfig))
            deliverReady(ReadyInfo(idfm: identity.idfm, sessionNumber: 0))
            replayPending()
            return
        }

        // The directory (and so every queue inside it) is excluded from backups before the queues create theirs.
        store.prepareDirectory()
        let userProps = LocalUserProps(store: store)
        let http = env.makeHTTP(queue)
        let scheduler = env.makeScheduler(queue)
        func fileQueue(_ name: String) -> FileQueue {
            FileQueue(directory: env.directory.appendingPathComponent(name, isDirectory: true), cap: Core.queueCap)
        }
        let evtruck = EvTruck(token: token, store: store, queue: fileQueue(Core.evtruckQueueDirectory), http: http,
                              scheduler: scheduler, identity: identity, device: device, userProps: userProps,
                              sessionId: Int.random(in: 0...32_767), mmpIdTimeout: options.mmpIdTimeout)
        let session = Session(store: store, evtruck: evtruck, scheduler: scheduler)
        let purchases = Purchases(token: token, store: store, queue: fileQueue(Core.purchasesQueueDirectory),
                                  http: http, scheduler: scheduler, identity: identity, device: device,
                                  evtruck: evtruck)
        let remoteConfig = RemoteConfig(
            token: token, options: options.remoteConfig, attributionTimeout: options.attributionTimeout,
            store: store, variantQueue: fileQueue(Core.variantsQueueDirectory), api: MutatorAPI(token: token, http: http),
            http: http, scheduler: scheduler, identity: identity, device: device, userProps: userProps,
            evtruck: evtruck, random: env.random)
        let lifecycle = env.makeLifecycle(queue)
        components = Components(identity: identity, evtruck: evtruck, session: session, purchases: purchases,
                                remoteConfig: remoteConfig, lifecycle: lifecycle)

        remoteConfig.onReady { [weak self] in self?.deliverConfig($0) }
        lifecycle.onForeground = { [weak self] first in self?.foreground(first: first) }
        lifecycle.onBackground = { [weak self] done in
            guard let c = self?.components else {
                done()
                return
            }
            // The lifecycle holds its background task until the EvTruck events, the purchases (SubTruck) and the
            // experiment variants are all sent or kept for a retry; `done` runs once, after the third.
            var left = 3
            let one = {
                left -= 1
                if left == 0 { done() }
            }
            c.evtruck.flush(completion: one)
            c.purchases.flush(completion: one)
            c.remoteConfig.flushVariants(completion: one)
        }

        evtruck.start()
        purchases.start()
        // The calls kept so far, in order: after the senders started (a kept `flush` sends), before the first
        // config request (a kept `setAttribution` is in it).
        replayPending()
        remoteConfig.start()
        lifecycle.start()
    }

    /// Core queue. `config` gives the defaults, `ready` is never called (its stored callbacks are released and later
    /// ones are not kept), other calls are ignored with one warning. Nothing is written; the next launch tries again.
    private func stayOff(_ reason: String, options: MagnusOptions) {
        ignoredReason = reason
        deliverConfig(Core.defaultsResult(options.remoteConfig))
        readyClosed = true
        readyCallbacks = []
        replayPending()
    }

    /// Core queue. Runs the kept calls; later calls go straight to the core queue, after this block.
    private func replayPending() {
        lock.lock()
        running = true
        let calls = pending
        pending = []
        pendingCapped = 0
        lock.unlock()
        calls.forEach { $0.call() }
    }

    /// Core queue.
    private func foreground(first: Bool) {
        guard let c = components else { return }
        if first {
            let number = c.session.begin()
            deliverReady(ReadyInfo(idfm: c.identity.idfm, sessionNumber: number))
            c.remoteConfig.sessionBegan()
        } else {
            c.remoteConfig.foregrounded()
        }
    }

    /// The defaults as a config with source `.defaults` (quiet mode, stay-off). Defaults that are not JSON give an empty config.
    private static func defaultsResult(_ options: RemoteConfigOptions?) -> ConfigResult {
        var defaults: [String: JSONValue] = [:]
        if let options = options {
            if case .object(let d)? = JSONValue(any: options.defaults) {
                defaults = d
            } else {
                Log.warn("Mutator: remoteConfig defaults contain values that are not JSON; the config is empty")
            }
        }
        return ConfigResult(config: MagnusConfig(values: Normalize.run(values: [:], defaults: defaults)),
                            meta: ConfigMeta(source: .defaults, experiments: []))
    }

    // MARK: - Calls

    /// Runs `call` on the core queue: kept in order until the storage is up, then dispatched directly. `capped`
    /// calls (`track`, `set`, `flush`) count against `pendingCap`; over it the oldest capped call is dropped. The
    /// others are never dropped.
    private func submit(capped: Bool = false, _ call: @escaping @Sendable () -> Void) {
        var overflow = false
        lock.lock()
        if running {
            lock.unlock()
            queue.async(execute: call)
            return
        }
        if capped {
            if pendingCapped >= pendingCap && dropOldestCapped() {
                if !pendingOverflowWarned {
                    pendingOverflowWarned = true
                    overflow = true
                }
            } else {
                pendingCapped += 1
            }
        }
        pending.append(Kept(call: call, capped: capped))
        lock.unlock()
        if overflow {
            Log.warn("Magnus is not started yet: over \(pendingCap) track/set/flush calls are kept in memory, the oldest are dropped")
        }
    }

    /// Under `lock`. Removes the oldest capped call; false if there is none.
    private func dropOldestCapped() -> Bool {
        guard let i = pending.firstIndex(where: { $0.capped }) else { return false }
        pending.remove(at: i)
        return true
    }

    /// `body` with the components; without them (quiet mode, stay-off) the call is ignored (one warning per process).
    private func withComponents(_ what: String, capped: Bool = false,
                                _ body: @escaping @Sendable (Components) -> Void) {
        submit(capped: capped) { [self] in
            guard let c = components else {
                if !ignoredWarned {
                    ignoredWarned = true
                    Log.warn("\(what) ignored: \(ignoredReason ?? "Magnus is not running")")
                }
                return
            }
            body(c)
        }
    }

    /// The event time is taken now, at the public call: a call kept before `start` or while the storage cannot
    /// be used keeps its real time.
    func track(_ event: String, _ params: [String: JSONValue]) {
        let timeMs = Date().timeIntervalSince1970 * 1000
        withComponents("track", capped: true) { $0.evtruck.track(event, params, timeMs: timeMs) }
    }

    func set(_ name: String, _ value: JSONValue) {
        withComponents("set", capped: true) { $0.evtruck.setUserProperty(name, value) }
    }

    func setUID(_ uid: String?) {
        withComponents("setUID") { $0.identity.uid = uid }
    }

    func setAdjustId(_ id: String) {
        withComponents("setAdjustId") { c in
            c.identity.adjustId = id
            c.evtruck.mmpIdChanged()
        }
    }

    func setAppsFlyerId(_ id: String) {
        withComponents("setAppsFlyerId") { c in
            c.identity.appsFlyerId = id
            c.evtruck.mmpIdChanged()
        }
    }

    func setAttribution(_ attribution: Attribution) {
        withComponents("setAttribution") { c in
            c.identity.attribution = attribution
            c.remoteConfig.attributionChanged()
        }
    }

    /// The time of the public call, as `track`: the purchase events of a kept call keep it.
    func trackPurchase(_ purchase: MagnusPurchase) {
        let timeMs = Date().timeIntervalSince1970 * 1000
        withComponents("trackPurchase") { $0.purchases.track(purchase, timeMs: timeMs) }
    }

    /// EvTruck only: the purchase and variant senders send every item as soon as it is queued and retry on their
    /// own backoff, so a kick would be a no-op.
    func flush() {
        withComponents("flush", capped: true) { $0.evtruck.flush() }
    }

    // MARK: - Callbacks

    func onConfig(_ callback: @escaping @MainActor (MagnusConfig, ConfigMeta) -> Void) {
        // Hand-off: the caller is done with `callback`; the core queue only keeps it or passes it on to the main queue.
        // It is main-actor isolated: only a main-queue block calls it, so it runs, and uses what it captures, on the
        // main thread.
        let callback = HandOff(value: callback)
        queue.async { [self] in
            if let r = configResult {
                DispatchQueue.main.async { callback.value(r.config, r.meta) }
            } else {
                configCallbacks.append(callback.value)
            }
        }
    }

    func onReady(_ callback: @escaping @MainActor (ReadyInfo) -> Void) {
        // Hand-off: the caller is done with `callback`; the core queue only keeps it or passes it on to the main queue.
        // It is main-actor isolated: only a main-queue block calls it, so it runs, and uses what it captures, on the
        // main thread.
        let callback = HandOff(value: callback)
        queue.async { [self] in
            if let info = readyInfo {
                DispatchQueue.main.async { callback.value(info) }
            } else if !readyClosed {
                readyCallbacks.append(callback.value)
            }
        }
    }

    /// Core queue. The first result is final.
    private func deliverConfig(_ r: ConfigResult) {
        guard configResult == nil else { return }
        configResult = r
        let callbacks = configCallbacks
        configCallbacks = []
        for callback in callbacks {
            // Hand-off: `configCallbacks` no longer holds `callback`; only this main-queue block calls it (main-actor
            // isolated: on the main thread, with what it captures).
            let callback = HandOff(value: callback)
            DispatchQueue.main.async { callback.value(r.config, r.meta) }
        }
    }

    /// Core queue. The first value is final.
    private func deliverReady(_ info: ReadyInfo) {
        guard readyInfo == nil else { return }
        readyInfo = info
        let callbacks = readyCallbacks
        readyCallbacks = []
        for callback in callbacks {
            // Hand-off: `readyCallbacks` no longer holds `callback`; only this main-queue block calls it (main-actor
            // isolated: on the main thread, with what it captures).
            let callback = HandOff(value: callback)
            DispatchQueue.main.async { callback.value(info) }
        }
    }

    // MARK: - Identifiers

    /// Any thread. nil until the storage is up, and while the SDK stays off.
    var appAccountToken: UUID? {
        lock.lock()
        defer { lock.unlock() }
        return idfm.flatMap { UUID(uuidString: $0) }
    }
}
