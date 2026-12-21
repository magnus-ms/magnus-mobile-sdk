import Foundation
#if canImport(os)
import os
#endif

/// SDK logging. `warn` always logs; `debug` only when `debugEnabled`.
/// Uses `os_log` (subsystem `ms.magnus.sdk`) where available, stderr elsewhere (Linux test runs).
enum Log {
    /// Set by `start` on the caller's thread and read by every thread that logs, so it is kept under a lock.
    static var debugEnabled: Bool {
        get { state.withLock { $0.debug } }
        set { state.withLock { $0.debug = newValue } }
    }

    /// Tests only: also receives every warning (called on the warning's thread).
    static var testSink: ((String) -> Void)? {
        get { state.withLock { $0.sink } }
        set { state.withLock { $0.sink = newValue } }
    }

    private struct State {
        var debug = false
        var sink: ((String) -> Void)?
    }
    private static let state = Locked(State())

    static func warn(_ m: String) {
        testSink?(m)
        emit(m, debug: false)
    }

    static func debug(_ m: String) {
        guard debugEnabled else { return }
        emit(m, debug: true)
    }

    private static func emit(_ m: String, debug: Bool) {
        #if canImport(os)
        if #available(iOS 14.0, macOS 11.0, *) {
            if debug { logger.debug("\(m, privacy: .public)") } else { logger.warning("\(m, privacy: .public)") }
        } else {
            os_log("%{public}@", log: legacyLog, type: debug ? .debug : .default, m)
        }
        #else
        FileHandle.standardError.write(Data("[Magnus] \(debug ? "debug" : "warn"): \(m)\n".utf8))
        #endif
    }

    #if canImport(os)
    @available(iOS 14.0, macOS 11.0, *)
    private static var logger: Logger { Logger(subsystem: "ms.magnus.sdk", category: "sdk") }
    private static let legacyLog = OSLog(subsystem: "ms.magnus.sdk", category: "sdk")
    #endif
}
