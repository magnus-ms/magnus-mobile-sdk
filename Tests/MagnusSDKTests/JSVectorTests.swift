import XCTest
@testable import MagnusSDK

final class JSVectorTests: XCTestCase {
    func testValues() throws {
        var count = 0
        for c in try loadVectors("js") where c.input["kind"] == .string("value") {
            count += 1
            let v = c.input["v"] ?? .null
            XCTAssertEqual(JS.string(v), c.output["string"]?.stringValue, c.name)
            let n = JS.number(v)
            let e = c.output["number"]
            if e == .null { XCTAssertTrue(n.isNaN, c.name) } else { XCTAssertEqual(JSONValue.number(n), e, c.name) }
            XCTAssertEqual(JSONValue.bool(JS.truthy(v)), c.output["truthy"], c.name)
        }
        XCTAssertGreaterThan(count, 40)
    }

    func testCompare() throws {
        var count = 0
        for c in try loadVectors("js") where c.input["kind"] == .string("compare") {
            count += 1
            let a = c.input["a"] ?? .null
            let b = c.input["b"] ?? .null
            XCTAssertEqual(JSONValue.bool(JS.compare(a, "<", b)), c.output["lt"], c.name)
            XCTAssertEqual(JSONValue.bool(JS.compare(a, "<=", b)), c.output["le"], c.name)
            XCTAssertEqual(JSONValue.bool(JS.compare(a, ">", b)), c.output["gt"], c.name)
            XCTAssertEqual(JSONValue.bool(JS.compare(a, ">=", b)), c.output["ge"], c.name)
            XCTAssertEqual(JSONValue.bool(JS.strictEquals(a, b)), c.output["strictEq"], c.name)
            XCTAssertEqual(JSONValue.bool(JS.sameValueZero(a, b)), c.output["sameValueZero"], c.name)
        }
        XCTAssertEqual(count, 36)
    }

    func testMerge() throws {
        let cases = try loadVectors("merge")
        XCTAssertEqual(cases.count, 41)
        for c in cases {
            XCTAssertEqual(JS.merge(c.input["target"], c.input["source"] ?? .null), c.output, c.name)
        }
    }

    func testNaNAndStringify() {
        XCTAssertEqual(JS.string(.number(.nan)), "NaN")
        XCTAssertTrue(JS.sameValueZero(.number(.nan), .number(.nan)))
        XCTAssertFalse(JS.strictEquals(.number(.nan), .number(.nan)))
        XCTAssertEqual(JS.stringify(.object(["b": .array([.number(1.5), .null]), "a": .string("x\"\n")])), "{\"a\":\"x\\\"\\n\",\"b\":[1.5,null]}")
        XCTAssertEqual(JS.stringify(.object(["b": .number(1), "10": .number(2), "2": .number(3)])), "{\"2\":3,\"10\":2,\"b\":1}")
        XCTAssertEqual(JS.parse("{\"a\":[1,2,{\"b\":null}]}"), .object(["a": .array([.number(1), .number(2), .object(["b": .null])])]))
        XCTAssertEqual(JS.parse("5"), .number(5))
        XCTAssertNil(JS.parse("{bad"))
    }
}
