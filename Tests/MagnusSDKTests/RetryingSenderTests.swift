import XCTest
@testable import MagnusSDK
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

final class HTTPErrorTests: XCTestCase {
    func testPermanentIs4xxExcept408And429() {
        for code in [400, 401, 403, 404, 413, 422, 499] { XCTAssertTrue(HTTPError.status(code).isPermanent, "\(code)") }
        for code in [408, 429, 500, 502, 503, 399, 300, 304] { XCTAssertFalse(HTTPError.status(code).isPermanent, "\(code)") }
        XCTAssertFalse(HTTPError.transport("offline").isPermanent)
    }

    func testBackoffDoublesFrom8UpTo30() {
        XCTAssertEqual((1...6).map { Backoff.delay(afterFailures: $0) }, [8, 16, 30, 30, 30, 30])
        XCTAssertEqual(Backoff.delay(afterFailures: 10_000), 30)
    }
}

final class URLSessionHTTPClientTests: XCTestCase {
    private let url = URL(string: "https://evtruck.magnus.ms/collector/event")!

    private func response(_ code: Int) -> HTTPURLResponse {
        HTTPURLResponse(url: url, statusCode: code, httpVersion: "HTTP/1.1", headerFields: nil)!
    }

    func testResultMapping() {
        let body = Data("{\"a\":1}".utf8)
        XCTAssertEqual(try URLSessionHTTPClient.result(data: body, response: response(200), error: nil).get(), body)
        XCTAssertEqual(try URLSessionHTTPClient.result(data: nil, response: response(204), error: nil).get(), Data())
        guard case .failure(.status(503)) = URLSessionHTTPClient.result(data: body, response: response(503), error: nil) else {
            return XCTFail("503 must be .status(503)")
        }
        guard case .failure(.status(404)) = URLSessionHTTPClient.result(data: nil, response: response(404), error: nil) else {
            return XCTFail("404 must be .status(404)")
        }
        guard case .failure(.transport) = URLSessionHTTPClient.result(data: nil, response: nil, error: URLError(.notConnectedToInternet)) else {
            return XCTFail("an error must be .transport")
        }
        let plain = URLResponse(url: url, mimeType: nil, expectedContentLength: 0, textEncodingName: nil)
        guard case .failure(.transport) = URLSessionHTTPClient.result(data: nil, response: plain, error: nil) else {
            return XCTFail("a non-HTTP response must be .transport")
        }
    }

    func testTransportErrorDeliveredOnCallbackQueue() {
        let key = DispatchSpecificKey<String>()
        let queue = DispatchQueue(label: "test.callback")
        queue.setSpecific(key: key, value: "callback")
        let client = URLSessionHTTPClient(callbackQueue: queue)
        let done = expectation(description: "completion")
        // Port 1 on loopback: connection refused, no external network involved.
        let r = HTTPRequest(method: "POST", url: URL(string: "http://127.0.0.1:1/collector/event")!,
                            headers: ["Content-Type": "application/json"], body: Data("{}".utf8), timeout: 5)
        client.send(r) { result in
            XCTAssertEqual(DispatchQueue.getSpecific(key: key), "callback")
            if case .failure(.transport) = result {} else { XCTFail("expected a transport error, got \(result)") }
            done.fulfill()
        }
        wait(for: [done], timeout: 15)
    }
}

final class RetryingSenderTests: XCTestCase {
    private var dir: URL!
    private var queue: FileQueue!
    private var http: FakeHTTP!
    private var sched: ManualScheduler!
    private var sender: RetryingSender!
    private var built: [UInt64] = []

    override func setUp() {
        dir = tempDir()
        queue = FileQueue(directory: dir, cap: 100)
        http = FakeHTTP()
        sched = ManualScheduler()
        built = []
        sender = makeSender(queue)
    }

    private func makeSender(_ q: FileQueue) -> RetryingSender {
        RetryingSender(queue: q, http: http, scheduler: sched) { [unowned self] item in
            self.built.append(item.id)
            let text = String(decoding: item.data, as: UTF8.self)
            if text == "bad" { return nil }
            return HTTPRequest(method: "POST", url: URL(string: "https://example.test/\(text)")!,
                               headers: [:], body: item.data, timeout: 30)
        }
    }

    private var paths: [String] { http.requests.map { $0.url.lastPathComponent } }

    func testSendsOneItemAtATimeInOrderAndRemovesAfterSuccess() {
        queue.enqueue(Data("a".utf8)); queue.enqueue(Data("b".utf8))
        sender.kick()
        XCTAssertEqual(paths, ["a"])
        sender.kick(); sched.advance(60)
        XCTAssertEqual(paths, ["a"], "one request in flight at a time")
        XCTAssertEqual(queue.count, 2)
        http.respond(0, http200)
        XCTAssertEqual(paths, ["a", "b"], "the next item goes right after a success")
        XCTAssertEqual(queue.count, 1)
        http.respond(1, http200)
        XCTAssertEqual(queue.count, 0)
        sched.advance(60)
        XCTAssertEqual(paths, ["a", "b"])
    }

    func testTransientFailuresBackOff8_16_30AndResetOnSuccess() {
        queue.enqueue(Data("a".utf8)); queue.enqueue(Data("b".utf8))
        sender.kick()
        http.respond(0, .failure(.status(500)))
        sched.advance(7); XCTAssertEqual(http.requests.count, 1)
        sched.advance(1); XCTAssertEqual(paths, ["a", "a"])
        http.respond(1, .failure(.transport("offline")))
        sched.advance(15); XCTAssertEqual(http.requests.count, 2)
        sched.advance(1); XCTAssertEqual(http.requests.count, 3)
        http.respond(2, .failure(.status(408)))
        sched.advance(29); XCTAssertEqual(http.requests.count, 3)
        sched.advance(1); XCTAssertEqual(http.requests.count, 4)
        http.respond(3, .failure(.status(429)))
        sched.advance(29); XCTAssertEqual(http.requests.count, 4)
        sched.advance(1); XCTAssertEqual(http.requests.count, 5)
        XCTAssertEqual(queue.count, 2, "nothing removed on transient failures")
        http.respond(4, http200)
        XCTAssertEqual(paths.last, "b")
        http.respond(5, .failure(.status(503)))
        sched.advance(7); XCTAssertEqual(http.requests.count, 6)
        sched.advance(1); XCTAssertEqual(http.requests.count, 7, "the counter was reset by the success: 8 s again")
    }

    func testPermanentFailureDropsItemAndMovesOn() {
        queue.enqueue(Data("a".utf8)); queue.enqueue(Data("b".utf8))
        sender.kick()
        http.respond(0, .failure(.status(400)))
        XCTAssertEqual(paths, ["a", "b"])
        XCTAssertEqual(queue.count, 1)
        http.respond(1, .failure(.status(404)))
        XCTAssertEqual(queue.count, 0)
    }

    func testUnbuildableItemIsRemoved() {
        queue.enqueue(Data("bad".utf8)); queue.enqueue(Data("bad".utf8)); queue.enqueue(Data("c".utf8))
        sender.kick()
        XCTAssertEqual(paths, ["c"])
        XCTAssertEqual(queue.count, 1)
        XCTAssertEqual(built.count, 3)
    }

    func testKickDuringBackoffWaitsForTheTimer() {
        queue.enqueue(Data("a".utf8))
        sender.kick()
        http.respond(0, .failure(.status(500)))
        queue.enqueue(Data("b".utf8))
        sender.kick()
        XCTAssertEqual(http.requests.count, 1)
        sched.advance(8)
        XCTAssertEqual(paths, ["a", "a"])
    }

    func testRequestIsBuiltAtSendTime() {
        queue.enqueue(Data("a".utf8))
        sender.kick()
        http.respond(0, .failure(.status(500)))
        XCTAssertEqual(built.count, 1)
        sched.advance(8)
        XCTAssertEqual(built.count, 2, "each attempt builds the request again")
    }

    func testEmptyQueueKickDoesNothing() {
        sender.kick()
        sched.advance(100)
        XCTAssertTrue(http.requests.isEmpty)
        XCTAssertEqual(sched.pendingCount, 0, "no retry timer for an empty queue")
    }

    /// While nothing can be read (every queued file is unreadable) the queue is kept, nothing is dropped, and
    /// the sender tries again on its backoff.
    func testUnreadableQueueIsKeptAndRetried() throws {
        queue.enqueue(Data("a".utf8)); queue.enqueue(Data("b".utf8))
        let files = [UInt64(1), 2].map { dir.appendingPathComponent(String(format: "%020llu", $0)) }
        for f in files {
            try FileManager.default.removeItem(at: f)
            try FileManager.default.createDirectory(at: f, withIntermediateDirectories: false)
        }
        sender.kick()
        XCTAssertTrue(http.requests.isEmpty)
        XCTAssertEqual(queue.count, 2, "nothing dropped")
        sched.advance(8)
        XCTAssertTrue(http.requests.isEmpty, "still unreadable")

        for (f, t) in zip(files, ["a", "b"]) {
            try FileManager.default.removeItem(at: f)
            try Data(t.utf8).write(to: f)
        }
        sched.advance(15.9)
        XCTAssertTrue(http.requests.isEmpty, "the second try is 16 s after the first")
        sched.advance(0.1)
        XCTAssertEqual(paths, ["a"])
        http.respond(0, http200)
        XCTAssertEqual(paths, ["a", "b"])
    }

    func testFlushWithNothingToSendCompletesAtOnce() {
        var done = 0
        sender.flush { done += 1 }
        XCTAssertEqual(done, 1)
        XCTAssertTrue(http.requests.isEmpty)
    }

    func testFlushSendsNowAndCompletesWhenTheQueueIsDrained() {
        queue.enqueue(Data("a".utf8)); queue.enqueue(Data("b".utf8))
        var done = 0
        sender.flush { done += 1 }
        XCTAssertEqual(paths, ["a"])
        XCTAssertEqual(done, 0)
        http.respond(0, http200)
        XCTAssertEqual(paths, ["a", "b"])
        XCTAssertEqual(done, 0)
        http.respond(1, http200)
        XCTAssertEqual(done, 1)
        XCTAssertEqual(queue.count, 0)
    }

    func testFlushWaitsForTheRequestInFlight() {
        queue.enqueue(Data("a".utf8))
        sender.kick()
        var done = 0
        sender.flush { done += 1 }
        XCTAssertEqual(paths, ["a"], "no second request")
        XCTAssertEqual(done, 0)
        http.respond(0, http200)
        XCTAssertEqual(done, 1)
    }

    func testFlushDuringBackoffSendsAtOnce() {
        queue.enqueue(Data("a".utf8))
        sender.kick()
        http.respond(0, .failure(.status(500)))
        var done = 0
        sender.flush { done += 1 }
        XCTAssertEqual(paths, ["a", "a"], "sent without waiting for the timer")
        http.respond(1, .failure(.status(500)))
        XCTAssertEqual(done, 1)
        sched.advance(15)
        XCTAssertEqual(http.requests.count, 2)
        sched.advance(1)
        XCTAssertEqual(http.requests.count, 3, "the counter kept growing: 16 s, not 8")
    }

    func testFlushStopsAtTheFirstTransientFailure() {
        queue.enqueue(Data("a".utf8)); queue.enqueue(Data("b".utf8))
        var done = 0
        sender.flush { done += 1 }
        http.respond(0, .failure(.transport("offline")))
        XCTAssertEqual(done, 1)
        XCTAssertEqual(paths, ["a"])
        XCTAssertEqual(queue.count, 2)
        sched.advance(8)
        XCTAssertEqual(paths, ["a", "a"])
    }

    func testFlushCompletesEveryCaller() {
        queue.enqueue(Data("a".utf8))
        var c1 = 0, c2 = 0
        sender.flush { c1 += 1 }
        sender.flush { c2 += 1 }
        XCTAssertEqual(http.requests.count, 1)
        http.respond(0, http200)
        XCTAssertEqual(c1, 1)
        XCTAssertEqual(c2, 1)
    }

    func testFlushDropsPermanentFailuresAndCompletes() {
        queue.enqueue(Data("a".utf8))
        var done = 0
        sender.flush { done += 1 }
        http.respond(0, .failure(.status(400)))
        XCTAssertEqual(queue.count, 0)
        XCTAssertEqual(done, 1)
    }

    func testFlushOnAnUnreadableQueueCompletesAndKeepsIt() throws {
        queue.enqueue(Data("a".utf8)); queue.enqueue(Data("b".utf8))
        let files = [UInt64(1), 2].map { dir.appendingPathComponent(String(format: "%020llu", $0)) }
        for f in files {
            try FileManager.default.removeItem(at: f)
            try FileManager.default.createDirectory(at: f, withIntermediateDirectories: false)
        }
        var done = 0
        sender.flush { done += 1 }
        XCTAssertEqual(done, 1)
        XCTAssertTrue(http.requests.isEmpty)
        XCTAssertEqual(queue.count, 2)
        for (f, t) in zip(files, ["a", "b"]) {
            try FileManager.default.removeItem(at: f)
            try Data(t.utf8).write(to: f)
        }
        sched.advance(8)
        XCTAssertEqual(paths, ["a"])
    }

    func testCompletionThatFlushesAgainIsSafe() {
        var done = 0
        sender.flush { done += 1; self.sender.flush { done += 1 } }
        XCTAssertEqual(done, 2)
    }

    /// An unreadable head does not block the item behind it: that one is sent and the head is dropped.
    func testUnreadableHeadIsDroppedAndTheNextItemIsSent() throws {
        queue.enqueue(Data("a".utf8)); queue.enqueue(Data("b".utf8))
        let head = dir.appendingPathComponent(String(format: "%020llu", UInt64(1)))
        try FileManager.default.removeItem(at: head)
        try FileManager.default.createDirectory(at: head, withIntermediateDirectories: false)
        sender.kick()
        XCTAssertEqual(paths, ["b"])
        XCTAssertFalse(FileManager.default.fileExists(atPath: head.path))
        XCTAssertEqual(queue.count, 1)
        http.respond(0, http200)
        XCTAssertEqual(queue.count, 0)
        XCTAssertEqual(sched.pendingCount, 0, "no retry timer")
    }

    func testUnconfirmedItemSurvivesRestart() {
        queue.enqueue(Data("a".utf8))
        sender.kick()
        XCTAssertEqual(http.requests.count, 1)
        // The process dies with the request in flight: a new queue and sender on the same directory send it again.
        let reopened = FileQueue(directory: dir, cap: 100)
        XCTAssertEqual(reopened.count, 1)
        let again = makeSender(reopened)
        again.kick()
        XCTAssertEqual(paths, ["a", "a"])
        http.respond(1, http200)
        XCTAssertEqual(FileQueue(directory: dir, cap: 100).count, 0)
    }

    func testSynchronousCompletionDoesNotBreakOrdering() {
        let sync = SyncHTTP()
        let q = FileQueue(directory: tempDir(), cap: 100)
        q.enqueue(Data("a".utf8)); q.enqueue(Data("b".utf8)); q.enqueue(Data("c".utf8))
        let s = RetryingSender(queue: q, http: sync, scheduler: sched) { item in
            HTTPRequest(method: "POST", url: URL(string: "https://example.test/\(String(decoding: item.data, as: UTF8.self))")!,
                        headers: [:], body: nil, timeout: 30)
        }
        s.kick()
        XCTAssertEqual(sync.paths, ["a", "b", "c"])
        XCTAssertEqual(q.count, 0)
    }
}

/// Completes every request synchronously with 200.
private final class SyncHTTP: HTTPClient {
    var paths: [String] = []
    func send(_ r: HTTPRequest, _ completion: @escaping (Result<Data, HTTPError>) -> Void) {
        paths.append(r.url.lastPathComponent)
        completion(.success(Data()))
    }
}
