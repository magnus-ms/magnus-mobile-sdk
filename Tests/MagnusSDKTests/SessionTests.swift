import XCTest
@testable import MagnusSDK

final class SessionTests: XCTestCase {
    func testFirstSession() {
        let h = harness()
        let n = Session(store: h.store, evtruck: h.ev, scheduler: h.sched).begin()
        XCTAssertEqual(n, 1)
        XCTAssertEqual(h.queuedEvents.map { $0.name }, ["session_first", "session_started"])
        XCTAssertEqual(h.queuedEvents.first?.params["cohort_date"], .string(utcDay(h.sched.time)))
        XCTAssertEqual(h.queuedProps["session_number"], .string("1"))
        XCTAssertEqual(h.queuedProps["cohort_date"], .string(utcDay(h.sched.time)))
    }

    func testSecondProcessCountsUp() {
        let h = harness()
        _ = Session(store: h.store, evtruck: h.ev, scheduler: h.sched).begin()
        let before = h.queuedEvents.count
        let n = Session(store: h.store, evtruck: h.ev, scheduler: h.sched).begin()
        XCTAssertEqual(n, 2)
        XCTAssertEqual(h.queuedEvents.count, before + 1)
        XCTAssertEqual(h.queuedEvents.last?.name, "session_started")
        XCTAssertEqual(h.queuedProps["session_number"], .string("2"))
    }

    func testCohortDateKeptFromFirstSession() {
        let h = harness()
        _ = Session(store: h.store, evtruck: h.ev, scheduler: h.sched).begin()
        let first = utcDay(h.sched.time)
        h.sched.time += 5 * 86_400_000
        _ = Session(store: h.store, evtruck: h.ev, scheduler: h.sched).begin()
        XCTAssertEqual(h.store.get("session/cohort_date", as: String.self), first)
        XCTAssertEqual(h.queuedEvents.filter { $0.name == "session_first" }.count, 1)
    }

    func testNumberPersistedBeforeEvents() {
        let h = harness()
        _ = Session(store: h.store, evtruck: h.ev, scheduler: h.sched).begin()
        XCTAssertEqual(h.store.get("session/number", as: Int.self), 1)
        _ = Session(store: h.store, evtruck: h.ev, scheduler: h.sched).begin()
        XCTAssertEqual(h.store.get("session/number", as: Int.self), 2)
    }

    func testCorruptStoredNumberStartsOver() {
        let h = harness()
        h.store.set(Data("garbage".utf8), "session/number")
        XCTAssertEqual(Session(store: h.store, evtruck: h.ev, scheduler: h.sched).begin(), 1)
    }

    func testUtcDayHelper() {
        XCTAssertEqual(utcDay(0), "1970-01-01")
        XCTAssertEqual(utcDay(1_700_000_000_000), "2023-11-14")
    }

    func testFakeLifecycleFirstOnce() {
        let lc = FakeLifecycle()
        var seen: [Bool] = []
        var bg = 0
        lc.onForeground = { seen.append($0) }
        lc.onBackground = { done in bg += 1; done() }
        lc.foreground(); lc.background(); lc.foreground()
        XCTAssertEqual(seen, [true, false])
        XCTAssertEqual(bg, 1)
        XCTAssertEqual(lc.backgroundDone, 1)
    }
}
