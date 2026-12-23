import Foundation

/// One entry of `SavedVariants` / `SelectedVariants`: the chosen variant id, or `"skipped"` when the user fell
/// outside the experiment percentage. JSON: the number, or the string "skipped".
enum SavedVariant: Codable, Equatable {
    case variant(Int)
    case skipped

    /// JS truthiness of the stored value: a saved variant id 0 is falsy and counts as not saved.
    var isTruthy: Bool {
        if case .variant(0) = self { return false }
        return true
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        if let s = try? c.decode(String.self) {
            guard s == "skipped" else {
                throw DecodingError.dataCorruptedError(in: c, debugDescription: "Expected a variant id or \"skipped\"")
            }
            self = .skipped
        } else {
            self = .variant(try c.decode(Int.self))
        }
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.singleValueContainer()
        switch self {
        case .variant(let id): try c.encode(id)
        case .skipped: try c.encode("skipped")
        }
    }
}

/// `JSON.parse` threw where TS lets the exception escape `activate`: a `merge_value` with invalid JSON in a saved
/// variant, or invalid JSON in the default value a `merge_value` merges into.
struct InvalidJSONError: Error, Equatable {
    let text: String
}

/// Line-by-line port of `@magnus-ms/react-native-mutator` 11.0.0 `experiments.ts`.
/// Not ported: the sticky module flag `_firstLaunch` (first launch here is `saved == nil`) and `parametersSources`.
enum Experiments {
    private static let running = "running"
    private static let collecting = "collecting"

    /// Applies saved variants and enrolls the user in new experiments.
    ///
    /// Random numbers are consumed per experiment, in config order, exactly as TS does:
    /// 1. a stratification `_sample`, only when it has candidates;
    /// 2. `random * 100` for the random choice, only when stratification chose nothing;
    /// 3. `random < percentage / 100`, only when a variant was chosen and none of its keys conflicts.
    ///
    /// - Returns: the parameters with the variants' values, and the variants selected in this call
    ///   (new enrollments and `skipped`; saved variants are not repeated). Dictionary keys are unordered;
    ///   TS objects list integer keys in ascending order.
    /// - Throws: `InvalidJSONError` where TS's `JSON.parse` throws.
    static func activate(experiments: [Experiment], parameters: [Parameter], props: [String: JSONValue],
                         counters: [String: Int], saved: [Int: SavedVariant]?, strat: Stratification,
                         random: RandomSource) throws -> (parameters: [Parameter], selected: [Int: SavedVariant]) {
        let firstLaunch = saved == nil
        let savedVariants = saved ?? [:]
        var parameters = parameters
        var selected: [Int: SavedVariant] = [:]
        // TestingParameters: `true` for a plain value, the merged object for `merge_value`.
        var testing: [String: JSONValue] = [:]

        for experiment in experiments {
            var variant: Variant?
            if let s = savedVariants[experiment.id], s.isTruthy {
                if case .variant(let id) = s {
                    if experiment.status == running || experiment.status == collecting {
                        variant = experiment.variants.first { $0.id == id }
                    }
                }
            } else {
                if experiment.status == running {
                    if firstLaunch || !experiment.newUsersOnly {
                        if SegmentUtils.isFitUserProps(experiment.segments, props)
                            && SegmentUtils.isFitEventCounters(experiment.performedEvents, counters)
                            && SegmentUtils.isFitIDFM(experiment.idfm, props: props) {
                            let variants = numericPercentages(experiment.variants)
                            // Stratification.chooseVariant(experiment.id, variants) || chooseVariant(variants)
                            variant = strat.chooseVariant(experimentId: experiment.id, variants: variants, random: random)
                            if variant == nil {
                                variant = chooseVariant(variants, random)
                            }
                            if let v = variant, !v.parameters.contains(where: { conflicts(testing, $0) }) {
                                if random.next() < experiment.percentage / 100 {
                                    selected[experiment.id] = .variant(v.id)
                                } else {
                                    selected[experiment.id] = .skipped
                                    variant = nil
                                }
                            } else {
                                variant = nil
                            }
                        }
                    }
                }
            }

            guard let v = variant else { continue }
            for p in v.parameters {
                // let parameter = _find(parameters, { key: p.key }); missing: created with the variant value and pushed
                let index: Int
                if let i = parameters.firstIndex(where: { $0.key == p.key }) {
                    index = i
                } else {
                    parameters.append(Parameter(key: p.key, value: p.value, conditions: []))
                    index = parameters.count - 1
                }
                let key = parameters[index].key
                testing[key] = p.mergeValue ? mergeTesting(testing[key], try parse(p.value)) : .bool(true)
                if !p.useDefaultValue {
                    parameters[index].value = p.mergeValue
                        ? .string(JS.stringify(JS.merge(try parse(parameters[index].value), try parse(p.value))))
                        : p.value
                }
            }
        }
        return (parameters, selected)
    }

    /// `getVariantsWithNumericPercentage`: null and 0 both mean unspecified, and the unspecified variants share
    /// `(100 - sum of specified) / count of unspecified`, which can be 0 or negative.
    static func numericPercentages(_ variants: [Variant]) -> [WeightedVariant] {
        let specified = variants.compactMap { specifiedPercentage($0) }
        let sum = specified.reduce(0, +) // _sumBy: 0 for none, else left to right
        let rest = (100 - sum) / Double(variants.count - specified.count)
        return variants.map { WeightedVariant(variant: $0, percentage: specifiedPercentage($0) ?? rest) }
    }

    /// `v.percentage` when truthy.
    private static func specifiedPercentage(_ v: Variant) -> Double? {
        guard let p = v.percentage, p != 0, !p.isNaN else { return nil }
        return p
    }

    /// `chooseVariant`: one random number, `rand = random * 100`; the first variant whose cumulative share
    /// reaches `rand`, or nil when the shares sum to less.
    static func chooseVariant(_ variants: [WeightedVariant], _ random: RandomSource) -> Variant? {
        let rand = random.next() * 100
        var r = 0.0
        var res: Variant?
        for v in variants {
            r = r + v.percentage
            if r >= rand && res == nil {
                res = v.variant
            }
        }
        return res
    }

    /// The `_find` predicate over the variant parameters: a plain value conflicts with any key already tested;
    /// a `merge_value` goes through `checkTestingParametersConflict`.
    private static func conflicts(_ testing: [String: JSONValue], _ p: VariantParameter) -> Bool {
        guard p.mergeValue else {
            return testing[p.key].map { JS.truthy($0) } ?? false
        }
        // try { v = JSON.parse(value); return !_isEqual(_merge({}, t, v), _merge({}, v, t)) } catch { return true }
        guard let v = JS.parse(JS.string(p.value)) else { return true }
        let t = testing[p.key] ?? .null // lodash skips a falsy source; merging null changes nothing either
        return JS.merge(JS.merge(.object([:]), t), v) != JS.merge(JS.merge(.object([:]), v), t)
    }

    /// `_merge(testingParameters[key], parsed)`. lodash boxes a primitive target (`Object(true)`) and assigns onto
    /// the box, which then acts as an object holding those keys in later conflict checks. Only `true` (a plain
    /// value tested before) can be a primitive here.
    private static func mergeTesting(_ existing: JSONValue?, _ parsed: JSONValue) -> JSONValue {
        if case .bool? = existing {
            return JS.merge(.object([:]), parsed)
        }
        return JS.merge(existing, parsed)
    }

    /// `JSON.parse(value)`, which applies `String()` to a non-string first.
    private static func parse(_ value: JSONValue) throws -> JSONValue {
        let text = JS.string(value)
        guard let parsed = JS.parse(text) else { throw InvalidJSONError(text: text) }
        return parsed
    }
}
