import XCTest
@testable import MagnusSDK

/// JS compares strings by UTF-16 code units; Swift `String ==` treats NFC and NFD as equal.
final class JSStringEqualityTests: XCTestCase {
    private let nfc = "\u{E9}", nfd = "e\u{301}"

    func testSwiftConsidersThemEqualButJSDoesNot() {
        XCTAssertTrue(nfc == nfd) // the trap
        XCTAssertFalse(JS.stringEquals(nfc, nfd))
        XCTAssertFalse(JS.strictEquals(.string(nfc), .string(nfd)))
        XCTAssertFalse(JS.sameValueZero(.string(nfc), .string(nfd)))
        XCTAssertTrue(JS.strictEquals(.string(nfc), .string(nfc)))
    }

    func testSegmentStringEquals() {
        func fit(_ condition: String, _ prop: String) -> Bool {
            SegmentUtils.isFitUserProps([Segment(type: "string", option: "k", condition: condition, value: [.string(nfc)])],
                                        ["k": .string(prop)])
        }
        XCTAssertTrue(fit("=", nfc))
        XCTAssertFalse(fit("=", nfd))
        XCTAssertTrue(fit("!=", nfd))
        XCTAssertFalse(fit("!=", nfc))
    }

    func testStratificationRowFilter() {
        let row: [String: JSONValue] = ["variant_id": .number(1), "count": .number(1), "country": .string(nfd),
                                        "source": .null, "campaign_id": .null]
        let variants = [WeightedVariant(variant: Variant(id: 1, percentage: 100), percentage: 100)]
        func pick(_ country: String) -> Variant? {
            Stratification(params: StratParams(country: country),
                           stats: [StratificationItem(experimentId: 7, stratification: [row])])
                .chooseVariant(experimentId: 7, variants: variants, random: SequenceRandom([0], label: #function))
        }
        XCTAssertNotNil(pick(nfd))
        XCTAssertNil(pick(nfc))
    }

    func testSemverStrictEquals() {
        XCTAssertEqual(SemverLite.cmp(nfc, "===", nfd), false)
        XCTAssertEqual(SemverLite.cmp(nfc, "!==", nfd), true)
    }

    func testUndefinedStratCountryMatchesNoRow() {
        let variants = [WeightedVariant(variant: Variant(id: 1, percentage: 100), percentage: 100)]
        let withKey: [String: JSONValue] = ["variant_id": .number(1), "count": .number(1), "country": .null,
                                            "source": .null, "campaign_id": .null]
        var noKey = withKey; noKey["country"] = nil
        func pick(_ row: [String: JSONValue], _ country: JSONValue?) -> Variant? {
            Stratification(params: StratParams(countryValue: country),
                           stats: [StratificationItem(experimentId: 7, stratification: [row])])
                .chooseVariant(experimentId: 7, variants: variants, random: SequenceRandom([0], label: #function))
        }
        XCTAssertNil(pick(withKey, nil))
        XCTAssertNil(pick(noKey, nil)) // lodash: `undefined` param vs a row without the key does not match either
        XCTAssertNotNil(pick(withKey, .null))
        XCTAssertNil(pick(noKey, .null))
    }
}
