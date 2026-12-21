import Foundation

/// Source of the numbers TS takes from `Math.random()`: uniform in [0, 1).
/// The Mutator port consumes them in exactly the order TS does (see `Experiments.activate`).
protocol RandomSource: AnyObject {
    func next() -> Double
}

final class SystemRandom: RandomSource {
    func next() -> Double {
        Double.random(in: 0..<1)
    }
}
