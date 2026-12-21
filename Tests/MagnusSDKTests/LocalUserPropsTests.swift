import XCTest
@testable import MagnusSDK

final class LocalUserPropsTests: XCTestCase {
    func testCountersAndPropsPersist() {
        let store = InMemoryStore(); let p = LocalUserProps(store: store)
        p.increment("a"); p.increment("a"); p.increment("b")
        p.set("age", .number(30)); p.set("plan", .string("pro")); p.set("flag", .bool(true))
        let q = LocalUserProps(store: store)
        XCTAssertEqual(q.counters, ["a": 2, "b": 1])
        XCTAssertEqual(q.all["age"], .number(30))
        XCTAssertEqual(q.all["plan"], .string("pro"))
        XCTAssertEqual(q.all["flag"], .bool(true))
        q.increment("a")
        XCTAssertEqual(LocalUserProps(store: store).counters["a"], 3)
        q.set("age", .number(31))
        XCTAssertEqual(LocalUserProps(store: store).all["age"], .number(31))
    }
}
