import XCTest
@testable import MagnusSDK

/// Hands out a fixed sequence of numbers, like the vector generator's stubbed `Math.random`.
/// Running out is a test failure (TS would have consumed fewer numbers); it then returns 0.999999.
final class SequenceRandom: RandomSource {
    private let values: [Double]
    private let label: String
    private(set) var consumed = 0

    init(_ values: [Double], label: String = "") {
        self.values = values
        self.label = label
    }

    func next() -> Double {
        defer { consumed += 1 }
        guard consumed < values.count else {
            XCTFail("\(label): random sequence of \(values.count) exhausted")
            return 0.999999
        }
        return values[consumed]
    }
}
