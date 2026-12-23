import Foundation

/// EvTruck analytics collector: `@magnus-ms/react-native-evtruck` 11.0.0 semantics with the Magnus Web SDK's
/// refinements.
///
/// - Events and user properties go to a durable `FileQueue`, one JSON item per file:
///   `{"kind":"event","event_name","event_time_ms","event_params"}` or `{"kind":"prop","name","value"}`.
///   An item over 32 768 bytes (JSON, UTF-8) is dropped with a warning. The local counters and props (Mutator) are
///   updated only for an item that was queued.
/// - A tick every 4 s takes up to 100 items / 32 768 bytes, splits them into an events part
///   (`POST /collector/event`) and a user-properties part (`POST /collector/user-property`) and sends both at once.
///   The batch header (ids, versions, `session_id`) is built at send time.
/// - At-least-once: each part's items are removed only after its 2xx, or after a permanent rejection
///   (`HTTPError.isPermanent`, dropped with a warning). Any other failure keeps them and backs off
///   (`Backoff.delay`); a batch without failures resets the counter. An oldest item that cannot be read now
///   (`FileQueue.peek`) is kept and counts as a failure for the backoff.
/// - One send at a time: the next tick waits for both parts.
/// - User properties: only the difference with the last set the server accepted (`evtruck/user_properties`,
///   updated after a 2xx of the properties part) is sent. The set includes the device props as `__<name>__`,
///   `__sdk_version__` and `__sdk_name__`.
/// - `mmpIdTimeout > 0` and no Adjust / AppsFlyer id stored at `start()`: the first send waits for
///   `mmpIdChanged()` (with an id stored) or the timeout, whichever comes first.
///
/// Not thread-safe: core queue only; HTTP completions must arrive there too.
final class EvTruck {
    static let interval: TimeInterval = 4
    static let maxBatchItems = 100
    static let maxBatchBytes = 32_768
    static let maxItemBytes = 32_768
    static let acceptedPropsKey = "evtruck/user_properties"
    private static let eventURL = URL(string: "https://evtruck.magnus.ms/collector/event")
    private static let propsURL = URL(string: "https://evtruck.magnus.ms/collector/user-property")
    private static let requestTimeout: TimeInterval = 30

    private let token: String
    private let store: KeyValueStore
    private let queue: FileQueue
    private let http: HTTPClient
    private let scheduler: Scheduler
    private let identity: Identity
    private let device: DeviceInfoProvider
    private let userProps: LocalUserProps
    private let sessionId: Int
    private let mmpIdTimeout: TimeInterval

    private var started = false
    private var inFlight = false
    private var failures = 0
    private var flushRequested = false
    private var flushWaiters: [() -> Void] = []
    private var timer: Cancellable?
    private var waitingForMmpId = false
    private var mmpTimer: Cancellable?

    init(token: String, store: KeyValueStore, queue: FileQueue, http: HTTPClient, scheduler: Scheduler,
         identity: Identity, device: DeviceInfoProvider, userProps: LocalUserProps, sessionId: Int,
         mmpIdTimeout: TimeInterval) {
        self.token = token
        self.store = store
        self.queue = queue
        self.http = http
        self.scheduler = scheduler
        self.identity = identity
        self.device = device
        self.userProps = userProps
        self.sessionId = sessionId
        self.mmpIdTimeout = mmpIdTimeout
    }

    deinit {
        timer?.cancel()
        mmpTimer?.cancel()
    }

    /// Writes `__last_session__` and starts the send cycle: the first tick in 4 s, or at the end of the MMP id wait.
    func start() {
        guard !started else {
            Log.warn("EvTruck: start called twice, ignored")
            return
        }
        started = true
        setUserProperty("__last_session__", .string(JS.string(.number(nowMs()))))
        if mmpIdTimeout > 0 && !hasMmpId {
            waitingForMmpId = true
            mmpTimer = scheduler.after(mmpIdTimeout) { [weak self] in self?.endMmpIdWait() }
        } else {
            schedule(EvTruck.interval)
        }
    }

    /// Queues an event and counts it for Mutator's `performed_events`. Empty name or oversized item: warning, no-op.
    /// `timeMs`: when the event happened (ms since 1970; the facade passes the time of the public call, which may
    /// have been kept for a while before the SDK started); `nil` is now. Stored as whole milliseconds.
    func track(_ event: String, _ params: [String: JSONValue], timeMs: Double? = nil) {
        guard !event.isEmpty else {
            Log.warn("EvTruck: empty event name, event ignored")
            return
        }
        let item: JSONValue = .object([
            "kind": .string("event"),
            "event_name": .string(event),
            "event_time_ms": .number(timeMs.map { $0.rounded(.down) } ?? nowMs()),
            "event_params": .object(params),
        ])
        guard enqueue(item, "event \(event)") else { return }
        userProps.increment(event)
    }

    /// Queues a user property and writes it to the local props (Mutator segments).
    /// Sent as a string: numbers as JS `String(n)`, `Bool` → "true"/"false", `null` → "".
    /// Locally numbers stay numbers, the rest is stored as sent (as RN's user-props does).
    /// Object or array value, empty name or oversized item: warning, `false`.
    @discardableResult
    func setUserProperty(_ name: String, _ value: JSONValue) -> Bool {
        guard !name.isEmpty else {
            Log.warn("EvTruck: empty user property name, ignored")
            return false
        }
        let wire: String
        let local: JSONValue
        switch value {
        case .string(let s):
            wire = s
            local = value
        case .number(let d):
            guard d.isFinite else {
                Log.warn("EvTruck: user property \(name) with a non-finite number is not supported, ignored")
                return false
            }
            wire = JS.string(value)
            local = value
        case .bool(let b):
            wire = b ? "true" : "false"
            local = .string(wire)
        case .null:
            wire = ""
            local = .string("")
        case .object, .array:
            Log.warn("EvTruck: user property \(name) with an object or array value is not supported, ignored")
            return false
        }
        let item: JSONValue = .object(["kind": .string("prop"), "name": .string(name), "value": .string(wire)])
        guard enqueue(item, "user property \(name)") else { return false }
        userProps.set(name, local)
        return true
    }

    /// Sends now (app going to background), also during a backoff. While a batch is in flight the next one
    /// goes right after it completes without a failure. No-op before `start` and during the MMP id wait.
    /// `completion` (core queue, exactly once per call) runs when the batch in flight, or the one this call
    /// starts, finishes (success, permanent drop, or failure with the backoff scheduled); at once when there
    /// is nothing to send, before `start` or during the MMP id wait.
    func flush(completion: (() -> Void)? = nil) {
        guard started, !waitingForMmpId else {
            completion?()
            return
        }
        if let completion = completion { flushWaiters.append(completion) }
        if inFlight {
            flushRequested = true
            return
        }
        tick()
        if !inFlight { runFlushWaiters() }
    }

    private func runFlushWaiters() {
        let waiters = flushWaiters
        flushWaiters = []
        waiters.forEach { $0() }
    }

    /// An Adjust or AppsFlyer id was set: ends the MMP id wait at once. Later batches pick the ids up anyway.
    func mmpIdChanged() {
        guard waitingForMmpId, hasMmpId else { return }
        endMmpIdWait()
    }

    // MARK: - Send cycle

    private var hasMmpId: Bool { identity.adjustId != nil || identity.appsFlyerId != nil }

    private func endMmpIdWait() {
        guard waitingForMmpId else { return }
        waitingForMmpId = false
        mmpTimer?.cancel()
        mmpTimer = nil
        tick()
    }

    private func schedule(_ seconds: TimeInterval) {
        timer?.cancel()
        timer = scheduler.after(seconds) { [weak self] in self?.tick() }
    }

    private func tick() {
        guard started, !waitingForMmpId, !inFlight else { return }
        timer?.cancel()
        timer = nil
        guard queue.count > 0 else {
            schedule(EvTruck.interval)
            return
        }
        let items = queue.peek(maxItems: EvTruck.maxBatchItems, maxBytes: EvTruck.maxBatchBytes)
        if items.isEmpty && queue.count > 0 {
            // The oldest item cannot be read now: it is kept, and the next try backs off like a failed send
            // (never the immediate re-tick of a backlog).
            batchFinished(failed: true)
            return
        }
        var events: [JSONValue] = []
        var eventIds: [UInt64] = []
        var props: [(name: String, value: JSONValue)] = []
        var propIds: [UInt64] = []
        var bad: [UInt64] = []
        for item in items {
            guard case .object(let o)? = JSONValue.parse(item.data) else { bad.append(item.id); continue }
            switch o["kind"] {
            case .string("event")?:
                guard case .string(let name)? = o["event_name"], let time = o["event_time_ms"] else {
                    bad.append(item.id); continue
                }
                events.append(.object([
                    "event_name": .string(name),
                    "event_time_ms": time,
                    "event_params": o["event_params"] ?? .object([:]),
                ]))
                eventIds.append(item.id)
            case .string("prop")?:
                guard case .string(let name)? = o["name"], let value = o["value"] else {
                    bad.append(item.id); continue
                }
                props.append((name, value))
                propIds.append(item.id)
            default:
                bad.append(item.id)
            }
        }
        if !bad.isEmpty {
            Log.warn("EvTruck: dropping \(bad.count) undecodable queue item(s)")
            queue.remove(bad)
        }
        send(events: events, eventIds: eventIds, props: props, propIds: propIds)
    }

    private struct Part {
        let ids: [UInt64]
        let request: HTTPRequest
        let what: String
        let onAccepted: (() -> Void)?
    }

    private func send(events: [JSONValue], eventIds: [UInt64], props: [(name: String, value: JSONValue)], propIds: [UInt64]) {
        let deviceProps = device.props
        let header = makeHeader(deviceProps)
        var parts: [Part] = []

        if !events.isEmpty {
            if let request = makeRequest(EvTruck.eventURL, header, "events", .array(events)) {
                parts.append(Part(ids: eventIds, request: request, what: "events", onAccepted: nil))
            } else {
                dropUnsendable(eventIds)
            }
        }

        if !props.isEmpty {
            let stored = store.get(EvTruck.acceptedPropsKey, as: [String: JSONValue].self) ?? [:]
            var up: [String: JSONValue] = [:]
            for p in props { up[p.name] = p.value }
            for (k, v) in deviceProps { up["__\(k)__"] = .string(v) }
            up["__sdk_version__"] = .string(MagnusVersion.current)
            up["__sdk_name__"] = .string(MagnusVersion.sdkName)
            let diff = up.filter { key, value in
                guard let old = stored[key] else { return true }
                return !JS.strictEquals(old, value)
            }
            let full = stored.merging(up) { _, new in new }
            if diff.isEmpty {
                // Nothing new for the server: the items are consumed without a request.
                store.put(full, EvTruck.acceptedPropsKey)
                queue.remove(propIds)
            } else if let request = makeRequest(EvTruck.propsURL, header, "user_properties", .object(diff)) {
                let store = self.store
                parts.append(Part(ids: propIds, request: request, what: "user properties",
                                  onAccepted: { store.put(full, EvTruck.acceptedPropsKey) }))
            } else {
                dropUnsendable(propIds)
            }
        }

        guard !parts.isEmpty else {
            batchFinished(failed: false)
            return
        }
        Log.debug("EvTruck: sending \(events.count) event(s), \(props.count) user propert(ies)")
        inFlight = true
        let batch = BatchState(remaining: parts.count)
        for part in parts {
            http.send(part.request) { [weak self] result in
                guard let self = self else { return }
                switch result {
                case .success:
                    part.onAccepted?()
                    self.queue.remove(part.ids)
                case .failure(let error) where error.isPermanent:
                    Log.warn("EvTruck: \(part.what) rejected by the server (\(error)), \(part.ids.count) item(s) dropped")
                    self.queue.remove(part.ids)
                case .failure(let error):
                    Log.debug("EvTruck: \(part.what) not sent (\(error)), will retry")
                    batch.failed = true
                }
                batch.remaining -= 1
                if batch.remaining == 0 { self.batchFinished(failed: batch.failed) }
            }
        }
    }

    /// Only if an endpoint URL could not be built (constant strings: not expected). Dropping keeps the queue moving.
    private func dropUnsendable(_ ids: [UInt64]) {
        Log.warn("EvTruck: cannot build a request, \(ids.count) item(s) dropped")
        queue.remove(ids)
    }

    private func batchFinished(failed: Bool) {
        inFlight = false
        let flushNow = flushRequested
        flushRequested = false
        if failed {
            failures += 1
            schedule(Backoff.delay(afterFailures: failures))
        } else {
            failures = 0
            // A requested flush or a backlog of a full batch or more goes out right away (the backlog rule is
            // the Magnus Web SDK's), otherwise wait for the tick.
            schedule(flushNow || queue.count >= EvTruck.maxBatchItems ? 0 : EvTruck.interval)
        }
        runFlushWaiters()
    }

    private func makeHeader(_ deviceProps: [String: String]) -> [String: JSONValue] {
        var header: [String: JSONValue] = [
            "platform": .string("ios"),
            "idfm": .string(identity.idfm),
            "idfa": .string(device.idfa()),
            "idfv": .string(device.idfv()),
            "uid": identity.uid.map { .string($0) } ?? .null,
            "adjust_uid": .string(identity.adjustId ?? ""),
            "app_version": .string(deviceProps["app_version"] ?? ""),
            "os_version": .string(deviceProps["os_version"] ?? ""),
            "sdk_version": .string(MagnusVersion.current),
            "session_id": .number(Double(sessionId)),
        ]
        // Sent only once set: whether the collector accepts the field is still an open question.
        if let appsFlyerId = identity.appsFlyerId { header["appsflyer_uid"] = .string(appsFlyerId) }
        return header
    }

    private func makeRequest(_ url: URL?, _ header: [String: JSONValue], _ key: String, _ payload: JSONValue) -> HTTPRequest? {
        guard let url = url else { return nil }
        var body = header
        body[key] = payload
        return HTTPRequest(
            method: "POST",
            url: url,
            headers: [
                "Authorization": "Bearer \(token)",
                "Content-Type": "application/json",
                "Accept": "application/json",
            ],
            body: JSONValue.object(body).jsonData(),
            timeout: EvTruck.requestTimeout
        )
    }

    /// `false` when the item is not in the queue (too large, or the write failed): the caller then leaves the local
    /// counters and props alone, so Mutator never segments on something the server will not get.
    private func enqueue(_ item: JSONValue, _ what: String) -> Bool {
        let data = item.jsonData()
        guard data.count <= EvTruck.maxItemBytes else {
            Log.warn("EvTruck: \(what) dropped, larger than \(EvTruck.maxItemBytes) bytes")
            return false
        }
        // `FileQueue.enqueue` logs a failed write.
        return queue.enqueue(data)
    }

    /// Whole milliseconds, like JS `Date.now()`.
    private func nowMs() -> Double { scheduler.now().rounded(.down) }
}

private final class BatchState {
    var remaining: Int
    var failed = false
    init(remaining: Int) { self.remaining = remaining }
}
