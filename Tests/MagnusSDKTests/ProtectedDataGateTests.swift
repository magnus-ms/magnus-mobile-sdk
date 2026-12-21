import XCTest
@testable import MagnusSDK

/// The storage gate's decision without UIKit. The UIKit factory only supplies `isProtectedDataAvailable` and the
/// three notifications as re-check signals.
final class ProtectedDataGateTests: XCTestCase {
    /// A re-check signal source: `fire()` plays a notification; counts subscriptions and removals.
    private final class Signals {
        var recheck: (() -> Void)?
        var subscribed = 0
        var unsubscribed = 0
        var fireDuringSubscribe = false

        func subscribe(_ recheck: @escaping () -> Void) -> () -> Void {
            subscribed += 1
            self.recheck = recheck
            if fireDuringSubscribe { recheck() }
            return { [weak self] in self?.unsubscribed += 1 }
        }

        func fire() { recheck?() }
    }

    func testOpenAtOnce() {
        let signals = Signals()
        let gate = RecheckingGate(check: { true }, subscribe: signals.subscribe)
        var opened = 0
        gate.whenAvailable { opened += 1 }
        XCTAssertEqual(opened, 1)
        XCTAssertEqual(signals.unsubscribed, signals.subscribed, "no observer left behind")
        signals.fire()
        XCTAssertEqual(opened, 1)
    }

    func testClosedUntilARecheckFindsItOpenExactlyOnce() {
        let signals = Signals()
        var available = false
        var checks = 0
        let gate = RecheckingGate(check: { checks += 1; return available }, subscribe: signals.subscribe)
        var opened = 0
        gate.whenAvailable { opened += 1 }
        XCTAssertEqual(opened, 0)
        XCTAssertEqual(signals.subscribed, 1)
        signals.fire() // e.g. didBecomeActive while the storage is still unreadable
        XCTAssertEqual(opened, 0)
        XCTAssertEqual(signals.unsubscribed, 0)
        available = true
        signals.fire() // whichever signal comes first
        XCTAssertEqual(opened, 1)
        XCTAssertEqual(signals.unsubscribed, 1)
        let checksAfterOpen = checks
        signals.fire() // a later signal (e.g. the other notification of the same unlock)
        XCTAssertEqual(opened, 1)
        XCTAssertEqual(checks, checksAfterOpen, "no re-check once open")
    }

    func testSignalDuringSubscribeOpensOnceAndUnsubscribes() {
        let signals = Signals()
        signals.fireDuringSubscribe = true
        let gate = RecheckingGate(check: { true }, subscribe: signals.subscribe)
        var opened = 0
        gate.whenAvailable { opened += 1 }
        XCTAssertEqual(opened, 1)
        XCTAssertEqual(signals.subscribed, 1)
        XCTAssertEqual(signals.unsubscribed, 1)
    }

    /// Protected data available (unlocked): open without touching the storage.
    func testStorageGateDoesNotProbeWhenProtectedDataIsAvailable() {
        let dir = tempDir().appendingPathComponent("Magnus", isDirectory: true)
        let gate = RecheckingGate.forStorage(directory: dir, isProtectedDataAvailable: { true }, subscribe: { _ in {} })
        var opened = 0
        gate.whenAvailable { opened += 1 }
        XCTAssertEqual(opened, 1)
        XCTAssertFalse(FileManager.default.fileExists(atPath: dir.path))
    }

    /// Protected data unavailable (locked) but the storage reads back a probe file (its class is readable after the
    /// first unlock): open.
    func testStorageGateOpensWhenTheProbeReadsBack() {
        let dir = tempDir().appendingPathComponent("Magnus", isDirectory: true)
        let gate = RecheckingGate.forStorage(directory: dir, isProtectedDataAvailable: { false }, subscribe: { _ in {} })
        var opened = 0
        gate.whenAvailable { opened += 1 }
        XCTAssertEqual(opened, 1)
    }

    /// Locked and the probe fails: closed. A missing idfm file is not a reason to open.
    func testStorageGateStaysClosedWhenTheProbeFails() {
        let dir = tempDir().appendingPathComponent("Magnus", isDirectory: true)
        FileManager.default.createFile(atPath: dir.path, contents: Data())
        let signals = Signals()
        let gate = RecheckingGate.forStorage(directory: dir, isProtectedDataAvailable: { false },
                                             subscribe: signals.subscribe)
        var opened = 0
        gate.whenAvailable { opened += 1 }
        XCTAssertEqual(opened, 0)
        signals.fire()
        XCTAssertEqual(opened, 0)
        XCTAssertNoThrow(try FileManager.default.removeItem(at: dir))
        signals.fire()
        XCTAssertEqual(opened, 1)
        XCTAssertEqual(signals.unsubscribed, 1)
    }
}
