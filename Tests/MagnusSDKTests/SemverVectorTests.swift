import XCTest
@testable import MagnusSDK

final class SemverVectorTests: XCTestCase {
    func testSemver() throws {
        let cases = try loadVectors("semver")
        XCTAssertEqual(cases.count, 4498)
        var failures = 0
        var seen = 0
        func fail(_ name: String, _ got: String, _ want: JSONValue) {
            failures += 1
            if failures <= 20 { XCTFail("\(name): got \(got), want \(want)") }
        }
        for c in cases {
            seen += 1
            switch c.input["fn"]?.stringValue {
            case "clean":
                let got = SemverLite.clean(c.input["v"]?.stringValue ?? "")
                let want: JSONValue = got.map { .string($0) } ?? .null
                if want != c.output { fail(c.name, "\(String(describing: got))", c.output) }
            case "coerce":
                let got = SemverLite.coerce(c.input["v"] ?? .null)
                let want: JSONValue = got.map { .string($0) } ?? .null
                if want != c.output { fail(c.name, "\(String(describing: got))", c.output) }
            case "cmp":
                let got = SemverLite.cmp(c.input["a"]?.stringValue ?? "", c.input["op"]?.stringValue ?? "", c.input["b"]?.stringValue ?? "")
                let want: JSONValue = got.map { .bool($0) } ?? .object(["error": .bool(true)])
                if want != c.output { fail(c.name, "\(String(describing: got))", c.output) }
            default:
                fail(c.name, "unknown fn", c.output)
            }
        }
        XCTAssertEqual(seen, 4498)
        XCTAssertEqual(failures, 0, "failed cases")
    }
}
