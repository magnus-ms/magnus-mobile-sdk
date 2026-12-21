import Foundation

protocol Cancellable { func cancel() }

protocol Scheduler: AnyObject {
    /// Milliseconds since 1970.
    func now() -> Double
    @discardableResult
    func after(_ seconds: TimeInterval, _ work: @escaping () -> Void) -> Cancellable
}

/// Runs work on the given serial queue (the SDK's core queue).
final class QueueScheduler: Scheduler {
    private let queue: DispatchQueue

    init(queue: DispatchQueue) { self.queue = queue }

    func now() -> Double { Date().timeIntervalSince1970 * 1000 }

    @discardableResult
    func after(_ seconds: TimeInterval, _ work: @escaping () -> Void) -> Cancellable {
        let item = DispatchWorkItem(block: work)
        queue.asyncAfter(deadline: .now() + max(0, seconds), execute: item)
        return WorkItemCancellable(item)
    }
}

private final class WorkItemCancellable: Cancellable {
    private let item: DispatchWorkItem
    init(_ item: DispatchWorkItem) { self.item = item }
    func cancel() { item.cancel() }
}
