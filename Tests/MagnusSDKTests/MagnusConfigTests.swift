import XCTest
@testable import MagnusSDK

final class MagnusConfigTests: XCTestCase {
    func testGettersFollowDefaults() {
        let c = MagnusConfig(values: Normalize.run(
            values: ["n": .string("5"), "b": .string("false"), "s": .number(3)],
            defaults: ["n": .number(1), "b": .bool(true), "s": .string("x"), "o": .object([:])]))
        XCTAssertEqual(c.int("n"), 5)
        XCTAssertEqual(c.double("n"), 5)
        XCTAssertEqual(c.bool("b"), true)
        XCTAssertEqual(c.string("s"), "3")
        XCTAssertNotNil(c.value("o") as? [String: Any])
        XCTAssertEqual(c.string("missing"), "")
        XCTAssertEqual(c.int("missing"), 0)
        XCTAssertEqual(c.double("missing"), 0)
        XCTAssertEqual(c.bool("missing"), false)
        XCTAssertNil(c.value("missing"))
    }

    func testGettersOnOtherTypes() {
        let c = MagnusConfig(values: ["t": .bool(true), "f": .number(2.5), "x": .string("abc"), "z": .number(0),
                                      "n": .null, "arr": .array([.number(1)])])
        XCTAssertEqual(c.string("t"), "true")
        XCTAssertEqual(c.string("f"), "2.5")
        XCTAssertEqual(c.int("f"), 2)
        XCTAssertEqual(c.double("f"), 2.5)
        XCTAssertEqual(c.int("x"), 0)
        XCTAssertEqual(c.string("n"), "")
        XCTAssertEqual(c.bool("z"), false)
        XCTAssertEqual(c.bool("x"), true)
        XCTAssertEqual(c.bool("arr"), true)
        XCTAssertEqual(c.int(" 7 "), 0) // missing key
    }

    func testDecode() {
        struct P: Decodable, Equatable { let a: Int }
        let c = MagnusConfig(values: ["o": .object(["a": .number(1)]), "bad": .string("x")])
        XCTAssertEqual(c.decode("o", as: P.self), P(a: 1))
        XCTAssertNil(c.decode("bad", as: P.self))
        XCTAssertNil(c.decode("missing", as: P.self))
    }

    func testAppliedExperimentsSkipsStoppedAndUnknown() throws {
        func exp(_ id: Int, _ status: String, _ variants: [Int]) -> String {
            #"{"id":\#(id),"status":"\#(status)","variants":[\#(variants.map { #"{"id":\#($0)}"# }.joined(separator: ","))]}"#
        }
        let json = #"{"country":"US","experiments":[\#(exp(1, "running", [11, 12])),\#(exp(2, "collecting", [21])),"#
            + #"\#(exp(3, "skipped", [31])),\#(exp(4, "completed", [41])),\#(exp(5, "running", [51]))],"remote_config":{"conditions":[],"parameters":[]}}"#
        let cache = try JSONDecoder().decode(FetchConfigResponse.self, from: Data(json.utf8))
        let all: [Int: SavedVariant] = [5: .variant(99), 3: .variant(31), 2: .variant(21), 1: .variant(12),
                                        4: .variant(41), 6: .variant(61), 7: .skipped]
        XCTAssertEqual(appliedExperiments(cache, all), [
            AppliedExperiment(experimentId: 1, variantId: 12),
            AppliedExperiment(experimentId: 2, variantId: 21),
        ])
    }

    func testConfigMetaIsPublicShape() {
        let m = ConfigMeta(source: .network, experiments: [AppliedExperiment(experimentId: 1, variantId: 2)])
        XCTAssertEqual(m.source.rawValue, "network")
        XCTAssertEqual(m.experiments.count, 1)
    }
}
