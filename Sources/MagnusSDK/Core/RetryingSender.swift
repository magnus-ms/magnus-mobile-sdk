import Foundation

/// Retry delay shared by the durable senders: exponential backoff up to 30 s.
enum Backoff {
    /// After the N-th consecutive failure the next attempt is in `min(30, 4 × 2^N)` s: 8, 16, 30, 30…
    static func delay(afterFailures n: Int) -> TimeInterval {
        let exponent = Double(min(max(n, 0), 10)) // 4 × 2^10 is already far above the cap
        return min(30, 4 * pow(2, exponent))
    }
}

/// Drains a durable `FileQueue` one item at a time, oldest first (experiment variants, SubTruck transactions).
///
/// An item leaves the queue only when the server accepted it or rejected it for good (`HTTPError.isPermanent`),
/// so a process killed mid-request sends it again on the next launch (at-least-once).
/// Any other failure keeps the item and retries after `Backoff.delay`; a success resets the counter.
/// A head item that cannot be read now (`FileQueue.peekOne`) is dropped once a later item reads; while nothing
/// can be read (or `lookAhead` or more head items are unreadable) the queue is kept and retried the same way.
/// `build` makes the request at send time (so identifiers set later apply); `nil` drops the item with a warning.
/// Not thread-safe: core queue only; the HTTP completion must arrive there too.
final class RetryingSender {
    /// How many head items one send may look at: an unreadable head is skipped (and dropped) if one of the next
    /// `lookAhead - 1` items reads.
    static let lookAhead = 8

    private let queue: FileQueue
    private let http: HTTPClient
    private let scheduler: Scheduler
    private let build: (QueuedItem) -> HTTPRequest?
    private var inFlight = false
    private var retryTimer: Cancellable?
    private var failures = 0
    private var flushWaiters: [() -> Void] = []

    init(queue: FileQueue, http: HTTPClient, scheduler: Scheduler, build: @escaping (QueuedItem) -> HTTPRequest?) {
        self.queue = queue
        self.http = http
        self.scheduler = scheduler
        self.build = build
    }

    /// Starts sending if idle. No-op while a request is in flight or a retry is scheduled
    /// (the queue is FIFO: the head item is the one waiting for its retry).
    func kick() {
        guard !inFlight, retryTimer == nil else { return }
        sendNext()
    }

    /// Sends now and tells when the sender stops. A scheduled retry is cancelled and the head item goes out at once;
    /// a request already in flight is waited for. Successes and permanent drops chain to the next item as usual.
    /// `completion` runs once per call, on the core queue, when the sender stops: the queue is empty, a transient
    /// failure scheduled a retry, or nothing near the head can be read (a retry is scheduled). With nothing to send
    /// it runs at once. Waiters run copy-then-clear, so a completion may call `flush` or `kick`.
    /// The failure counter is not reset here: only a success (or a permanent drop) resets it.
    func flush(completion: (() -> Void)? = nil) {
        if let completion = completion { flushWaiters.append(completion) }
        if inFlight { return }
        retryTimer?.cancel()
        retryTimer = nil
        sendNext()
    }

    private func runFlushWaiters() {
        let waiters = flushWaiters
        flushWaiters = []
        waiters.forEach { $0() }
    }

    private func sendNext() {
        while let item = queue.peekOne(lookAhead: RetryingSender.lookAhead) {
            guard let request = build(item) else {
                Log.warn("sender: dropping queued item \(item.id) that cannot be sent")
                queue.remove([item.id])
                continue
            }
            inFlight = true
            http.send(request) { [weak self] result in self?.finished(item.id, result) }
            return
        }
        if queue.count > 0 {
            // Nothing near the head can be read now: kept, tried again later.
            retryLater("sender: queued item cannot be read now")
        } else {
            runFlushWaiters()
        }
    }

    private func finished(_ id: UInt64, _ result: Result<Data, HTTPError>) {
        inFlight = false
        switch result {
        case .success:
            failures = 0
            queue.remove([id])
            sendNext()
        case .failure(let error) where error.isPermanent:
            Log.warn("sender: item \(id) rejected by the server (\(error)), dropped")
            failures = 0
            queue.remove([id])
            sendNext()
        case .failure(let error):
            retryLater("sender: item \(id) failed (\(error))")
        }
    }

    private func retryLater(_ why: String) {
        failures += 1
        let delay = Backoff.delay(afterFailures: failures)
        Log.debug("\(why), retry in \(delay) s")
        retryTimer = scheduler.after(delay) { [weak self] in
            guard let self = self else { return }
            self.retryTimer = nil
            self.kick()
        }
        runFlushWaiters()
    }
}
