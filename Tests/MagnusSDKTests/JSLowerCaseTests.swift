import XCTest
@testable import MagnusSDK

final class JSLowerCaseTests: XCTestCase {
    func testFinalSigma() {
        XCTAssertEqual(JS.toLowerCase("ΑΣ"), "ας")
        XCTAssertEqual(JS.toLowerCase("Σ"), "σ")
        XCTAssertEqual(JS.toLowerCase("ΣΑ"), "σα")
        XCTAssertEqual(JS.toLowerCase("ΟΔΟΣ ΟΔΟΣ"), "οδος οδος")
        XCTAssertEqual(JS.toLowerCase("Α.Σ"), "α.ς")
    }

    func testFullMapping() {
        XCTAssertEqual(JS.toLowerCase("ABC"), "abc")
        XCTAssertEqual(JS.toLowerCase("\u{130}"), "i\u{307}")
    }
}
