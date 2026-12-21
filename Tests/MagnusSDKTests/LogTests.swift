import XCTest
@testable import MagnusSDK

final class LogTests: XCTestCase {
    /// `debugEnabled` is written by `start` on the caller's thread and read on the core queue and others: it must be
    /// safe to use from any thread (run under the thread sanitizer to see a race).
    func testDebugFlagCanBeUsedFromManyThreads() {
        defer { Log.debugEnabled = false }
        DispatchQueue.concurrentPerform(iterations: 2000) { i in
            if i % 2 == 0 {
                Log.debugEnabled = i % 4 == 0
            } else {
                _ = Log.debugEnabled
            }
        }
        Log.debugEnabled = true
        XCTAssertTrue(Log.debugEnabled)
        Log.debugEnabled = false
        XCTAssertFalse(Log.debugEnabled)
    }
}
