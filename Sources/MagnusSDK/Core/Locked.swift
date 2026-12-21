import Foundation

/// A value shared between threads. It is reachable only through `withLock`, which holds the lock while `body` runs.
/// A value taken out of `withLock` (its result) must itself be safe to share: `Locked` does not check it.
///
/// `@unchecked Sendable`: its one mutable member, `value`, is read and written only under `lock`.
final class Locked<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Value

    init(_ value: Value) {
        self.value = value
    }

    func withLock<R>(_ body: (inout Value) throws -> R) rethrows -> R {
        lock.lock()
        defer { lock.unlock() }
        return try body(&value)
    }
}

/// A value passed to another queue or thread, which the sender does not use after the hand-off.
///
/// `@unchecked Sendable` by that rule: one side at a time uses `value`. Each hand-off says why the sender is done.
struct HandOff<Value>: @unchecked Sendable {
    let value: Value
}
