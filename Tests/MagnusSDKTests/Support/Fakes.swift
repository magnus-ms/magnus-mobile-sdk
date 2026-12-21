import XCTest
@testable import MagnusSDK

/// New empty directory under the system temp folder.
func tempDir() -> URL {
    let url = FileManager.default.temporaryDirectory
        .appendingPathComponent("magnus-tests-\(UUID().uuidString)", isDirectory: true)
    try? FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    return url
}

final class InMemoryStore: KeyValueStore {
    var storage: [String: Data] = [:]
    func data(_ key: String) -> Data? { storage[key] }
    func set(_ data: Data?, _ key: String) { storage[key] = data }
}

/// Deterministic scheduler: `advance` runs due work synchronously in due-time order,
/// including work scheduled by work while the window is still open.
final class ManualScheduler: Scheduler {
    /// Milliseconds since 1970.
    var time: Double
    private var seq = 0
    private var tasks: [(id: Int, due: Double, work: () -> Void)] = []

    init(time: Double = 1_700_000_000_000) { self.time = time }

    func now() -> Double { time }

    @discardableResult
    func after(_ seconds: TimeInterval, _ work: @escaping () -> Void) -> Cancellable {
        seq += 1
        let id = seq
        tasks.append((id, time + max(0, seconds) * 1000, work))
        return ManualCancellable { [weak self] in self?.tasks.removeAll { $0.id == id } }
    }

    func advance(_ seconds: TimeInterval) {
        let end = time + seconds * 1000
        while true {
            // earliest due task; ties by scheduling order
            guard let next = tasks.filter({ $0.due <= end }).min(by: { ($0.due, $0.id) < ($1.due, $1.id) }) else { break }
            tasks.removeAll { $0.id == next.id }
            time = max(time, next.due)
            next.work()
        }
        time = end
    }

    var pendingCount: Int { tasks.count }
}

private final class ManualCancellable: Cancellable {
    private let onCancel: () -> Void
    init(_ onCancel: @escaping () -> Void) { self.onCancel = onCancel }
    func cancel() { onCancel() }
}

final class FakesTests: XCTestCase {
    func testManualSchedulerOrderAndNesting() {
        let s = ManualScheduler(time: 0)
        var log: [String] = []
        s.after(2) { log.append("b") }
        s.after(1) { log.append("a"); s.after(0.5) { log.append("a2") }; s.after(5) { log.append("late") } }
        let c = s.after(1.5) { log.append("cancelled") }
        c.cancel()
        s.advance(3)
        XCTAssertEqual(log, ["a", "a2", "b"])
        XCTAssertEqual(s.time, 3000)
        s.advance(5)
        XCTAssertEqual(log, ["a", "a2", "b", "late"])
    }

    func testInMemoryStoreCodable() {
        let st = InMemoryStore()
        st.put(["x": 1], "k")
        XCTAssertEqual(st.get("k", as: [String: Int].self), ["x": 1])
        st.put(nil as [String: Int]?, "k")
        XCTAssertNil(st.data("k"))
    }
}

// MARK: - HTTP, device and the EvTruck harness

/// Records requests and holds each completion until `respond` is called, so a request can stay "in flight".
final class FakeHTTP: HTTPClient {
    private(set) var requests: [HTTPRequest] = []
    private var completions: [((Result<Data, HTTPError>) -> Void)?] = []

    func send(_ r: HTTPRequest, _ completion: @escaping (Result<Data, HTTPError>) -> Void) {
        requests.append(r)
        completions.append(completion)
    }

    /// Completes request `index` (each request can be answered once).
    func respond(_ index: Int, _ result: Result<Data, HTTPError>, file: StaticString = #filePath, line: UInt = #line) {
        guard index >= 0, index < completions.count, let c = completions[index] else {
            XCTFail("FakeHTTP: no pending request #\(index)", file: file, line: line)
            return
        }
        completions[index] = nil
        c(result)
    }

    /// Indices of requests not answered yet, oldest first.
    var pending: [Int] { completions.indices.filter { completions[$0] != nil } }

    /// Answers every request pending at the moment of the call, oldest first.
    func respondAll(_ result: Result<Data, HTTPError>) {
        for i in pending { respond(i, result) }
    }

    /// Parsed JSON bodies of the requests sent to `path`, in send order.
    func bodies(path: String) -> [JSONValue] {
        requests.filter { $0.url.path == path }.compactMap { $0.body.flatMap(JSONValue.parse) }
    }

    /// Indices of the requests sent to `path`.
    func indices(path: String) -> [Int] {
        requests.indices.filter { requests[$0].url.path == path }
    }
}

/// A 200 response with an empty JSON object.
let http200: Result<Data, HTTPError> = .success(Data("{}".utf8))

final class FakeDevice: DeviceInfoProvider {
    var idfaValue = ""
    func idfa() -> String { idfaValue }
    func idfv() -> String { "IDFV" }
    var props: [String: String] = [
        "app_version": "1.2.3",
        "os_version": "17.4",
        "device_type": "phone",
        "device_vendor": "Apple",
        "device_model": "iPhone 15 Pro",
        "device_vid": "iPhone16,1",
        "device_locale": "en",
        "device_country": "US",
    ]
}

/// EvTruck wired to fakes: token "TOKEN", sessionId 42, queue in a fresh temp directory.
final class Harness {
    let store = InMemoryStore()
    let http = FakeHTTP()
    let sched = ManualScheduler()
    let device = FakeDevice()
    let identity: Identity
    let userProps: LocalUserProps
    let queueDir: URL
    let queue: FileQueue
    let ev: EvTruck
    let purchaseQueueDir: URL

    init(mmpIdTimeout: TimeInterval) {
        identity = try! Identity(store: store)  // an in-memory store cannot fail
        userProps = LocalUserProps(store: store)
        queueDir = tempDir().appendingPathComponent("evtruck", isDirectory: true)
        queue = FileQueue(directory: queueDir, cap: 10_000)
        purchaseQueueDir = tempDir().appendingPathComponent("purchases", isDirectory: true)
        ev = EvTruck(token: "TOKEN", store: store, queue: queue, http: http, scheduler: sched,
                     identity: identity, device: device, userProps: userProps, sessionId: 42, mmpIdTimeout: mmpIdTimeout)
    }

    /// A new `Purchases` over the same store, queue directory and fakes (call again to simulate a restart).
    func makePurchases() -> Purchases {
        Purchases(token: "TOKEN", store: store, queue: FileQueue(directory: purchaseQueueDir, cap: 10_000), http: http,
                  scheduler: sched, identity: identity, device: device, evtruck: ev)
    }

    lazy var purchases: Purchases = makePurchases()

    /// Items currently on disk in the EvTruck queue, read through a fresh `FileQueue` (as after a restart).
    var queuedItems: [JSONValue] {
        FileQueue(directory: queueDir, cap: 10_000)
            .peek(maxItems: Int.max, maxBytes: Int.max)
            .compactMap { JSONValue.parse($0.data) }
    }

    var queuedEvents: [(name: String, params: [String: JSONValue])] {
        queuedItems.compactMap { item in
            guard item["kind"] == .string("event"), let name = item["event_name"]?.stringValue else { return nil }
            guard case .object(let params)? = item["event_params"] else { return (name, [:]) }
            return (name, params)
        }
    }

    /// Queued user properties by name (a later item wins).
    var queuedProps: [String: JSONValue] {
        var out: [String: JSONValue] = [:]
        for item in queuedItems where item["kind"] == .string("prop") {
            if let name = item["name"]?.stringValue, let value = item["value"] { out[name] = value }
        }
        return out
    }
}

func harness(mmpIdTimeout: TimeInterval = 0) -> Harness { Harness(mmpIdTimeout: mmpIdTimeout) }

/// Test lifecycle: `foreground()` passes `first: true` once, then `false`; `background()` fires `onBackground`.
final class FakeLifecycle: AppLifecycle {
    var onForeground: ((_ first: Bool) -> Void)?
    var onBackground: ((_ done: @escaping () -> Void) -> Void)?
    private(set) var started = 0
    private(set) var backgroundDone = 0
    private var sawForeground = false

    func start() { started += 1 }

    func foreground() {
        let first = !sawForeground
        sawForeground = true
        onForeground?(first)
    }

    func background() { onBackground?({ [weak self] in self?.backgroundDone += 1 }) }
}

/// UTC `yyyy-MM-dd` of a millisecond timestamp.
func utcDay(_ ms: Double) -> String {
    var cal = Calendar(identifier: .gregorian)
    cal.timeZone = TimeZone(identifier: "UTC") ?? TimeZone(secondsFromGMT: 0) ?? .current
    let c = cal.dateComponents([.year, .month, .day], from: Date(timeIntervalSince1970: ms / 1000))
    return String(format: "%04d-%02d-%02d", c.year ?? 0, c.month ?? 0, c.day ?? 0)
}
