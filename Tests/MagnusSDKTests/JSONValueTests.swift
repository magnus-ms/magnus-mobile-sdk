import XCTest
@testable import MagnusSDK

final class JSONValueTests: XCTestCase {
    func testAnyBridging() {
        XCTAssertEqual(JSONValue(any: true), .bool(true))
        XCTAssertEqual(JSONValue(any: NSNumber(value: true)), .bool(true))
        XCTAssertEqual(JSONValue(any: NSNumber(value: 1)), .number(1))
        XCTAssertEqual(JSONValue(any: 3), .number(3))
        XCTAssertEqual(JSONValue(any: ["a": [1, "x", nil] as [Any?]]), .object(["a": .array([.number(1), .string("x"), .null])]))
        XCTAssertNil(JSONValue(any: Date()))
        XCTAssertNil(JSONValue(any: Double.nan))
        XCTAssertNil(JSONValue(any: ["a": Date()]))
    }

    func testNullAndNonFinite() {
        XCTAssertEqual(JSONValue(any: nil), .null)
        XCTAssertEqual(JSONValue(any: NSNull()), .null)
        XCTAssertNil(JSONValue(any: Double.infinity))
        XCTAssertNil(JSONValue(any: -Double.infinity))
        XCTAssertNil(JSONValue(any: [Double.nan]))
    }

    /// A nil `Optional` boxed in `Any` (any depth, also nested in arrays and dictionaries) is JSON null; a
    /// non-nil one is its value.
    func testBoxedOptionals() {
        let none: String? = nil
        let doubleNone: String?? = .some(nil)
        let someInt: Int? = 5
        let someBool: Bool? = true
        let nestedSome: String?? = "x"
        let someDate: Date? = Date()
        XCTAssertEqual(JSONValue(any: none as Any), .null)
        XCTAssertEqual(JSONValue(any: doubleNone as Any), .null)
        XCTAssertEqual(JSONValue(any: someInt as Any), .number(5))
        XCTAssertEqual(JSONValue(any: someBool as Any), .bool(true))
        XCTAssertEqual(JSONValue(any: nestedSome as Any), .string("x"))
        XCTAssertNil(JSONValue(any: someDate as Any), "an unsupported value stays unsupported when wrapped")
        let nested: [String: Any] = ["k": none as Any, "a": [none as Any, doubleNone as Any, 1] as [Any], "o": ["n": none as Any]]
        XCTAssertEqual(JSONValue(any: nested), .object(["k": .null, "a": .array([.null, .null, .number(1)]),
                                                       "o": .object(["n": .null])]))
    }

    func testBoolNumberDistinctionAfterParsing() throws {
        let obj = try JSONSerialization.jsonObject(with: Data("{\"t\":true,\"f\":false,\"one\":1,\"zero\":0}".utf8))
        XCTAssertEqual(JSONValue(any: obj), .object(["t": .bool(true), "f": .bool(false), "one": .number(1), "zero": .number(0)]))
    }

    func testAnyBack() {
        let v: JSONValue = .object(["a": .null, "b": .array([.bool(true), .number(2), .string("s")])])
        let back = v.any as? [String: Any]
        XCTAssertTrue(back?["a"] is NSNull)
        XCTAssertEqual(JSONValue(any: v.any), v)
    }

    func testRoundTrip() throws {
        let v: JSONValue = .object(["k": .array([.number(1.5), .bool(false), .null, .string("é")])])
        XCTAssertEqual(JSONValue.parse(v.jsonData()), v)
    }

    func testCodableOrderBoolBeforeNumber() throws {
        let v = try JSONDecoder().decode(JSONValue.self, from: Data("[true,1,\"s\",null,{\"a\":false}]".utf8))
        XCTAssertEqual(v, .array([.bool(true), .number(1), .string("s"), .null, .object(["a": .bool(false)])]))
    }

    func testParseInvalid() {
        XCTAssertNil(JSONValue.parse(Data("{".utf8)))
    }

    func testVersion() {
        XCTAssertEqual(MagnusVersion.current, "0.1.0")
        XCTAssertEqual(MagnusVersion.sdkName, "magnus-ios")
    }
}
