import Foundation

/// Line-by-line port of `@magnus-ms/react-native-segment-utils` 11.0.0. TS quirks are reproduced on purpose.
enum SegmentUtils {
    /// `isFitUserProps`: true when no segment is unfit.
    /// A TS exception inside one segment check is caught there and counts as "fits"; here every such
    /// place (`Throw` below) makes that segment fit.
    static func isFitUserProps(_ segments: [Segment], _ props: [String: JSONValue]) -> Bool {
        return !segments.contains { s in
            do {
                return try isUnfit(s, props)
            } catch {
                return false
            }
        }
    }

    /// `isFitEventCounters`. A counter of 0 or a missing counter is unfit for every comparison.
    static func isFitEventCounters(_ conditions: [PerformedEvent], _ counters: [String: Int]) -> Bool {
        return !conditions.contains { s in
            let c = counters[s.name]
            if s.condition == "not_set" {
                return c != nil
            } else if !s.condition.isEmpty, let count = s.count, JS.truthy(count) {
                guard let c = c, c != 0 else { return true }
                return !compareNumeric(.number(Double(c)), s.condition, [.number(JS.number(count))])
            }
            return false
        }
    }

    /// `isFitIDFM`: the filter applies only when both `condition` and `value` are truthy.
    static func isFitIDFM(_ filter: IdfmFilter?, _ idfm: String) -> Bool {
        guard let condition = filter?.condition, !condition.isEmpty,
              let value = filter?.value, !value.isEmpty else { return true }
        return (try? compareString(.string(idfm), condition, [.string(value)])) ?? false
    }

    // MARK: segment check

    /// A TS exception inside the segment check.
    private struct Throw: Error {}

    /// The body of the `find` callback: true means the segment is unfit.
    private static func isUnfit(_ s: Segment, _ props: [String: JSONValue]) throws -> Bool {
        let prop = props[s.option]
        if s.condition == "set" {
            return prop == nil
        } else if s.condition == "not_set" {
            return prop != nil
        } else if !s.condition.isEmpty, let value = s.value, !value.isEmpty {
            guard let prop = prop else { return true }
            if s.type == "version" && isOperator(s.condition) {
                return !compareVersion(prop, s.condition, value)
            } else if s.type == "numeric" {
                return !compareNumeric(prop, s.condition, value)
            } else if s.type == "string" {
                return !(try compareString(prop, s.condition, value))
            }
        }
        return false
    }

    private static func isOperator(_ c: String) -> Bool {
        ["===", "!==", "", "=", "==", "!=", ">", ">=", "<", "<="].contains(c)
    }

    private static func compareVersion(_ prop: JSONValue, _ condition: String, _ values: [JSONValue]) -> Bool {
        // The whole TS function sits in try/catch returning false.
        guard let pv = SemverLite.clean(JS.string(prop)) ?? SemverLite.coerce(prop), !pv.isEmpty else { return false }
        var value = values
        if condition != "=" && condition != "!=" {
            value = Array(value.prefix(1))
        }
        for v in value {
            // `semver.clean(v)` calls `v.trim()`: a non-string element throws, which fails the whole comparison
            // (elements before it were already tried by `some`, which stops at the first true).
            guard case .string(let str) = v else { return false }
            guard let vv = SemverLite.clean(str) ?? SemverLite.coerce(v), !vv.isEmpty else { continue }
            guard let r = SemverLite.cmp(pv, condition, vv) else { return false } // semver.cmp threw
            if r { return true }
        }
        return false
    }

    /// `compareNumeric`: values are not coerced, `=` / `!=` use SameValueZero (`Array.includes`).
    private static func compareNumeric(_ prop: JSONValue, _ condition: String, _ value: [JSONValue]) -> Bool {
        let p = JSONValue.number(JS.number(prop))
        guard let first = value.first else { return false }
        switch condition {
        case "<", "<=", ">", ">=": return JS.compare(p, condition, first)
        case "=": return value.contains { JS.sameValueZero($0, p) }
        case "!=": return !value.contains { JS.sameValueZero($0, p) }
        default: return false
        }
    }

    /// `compareString`: throws when a value is not a string (`i.toLowerCase()` on a number or null).
    private static func compareString(_ prop: JSONValue, _ condition: String, _ value: [JSONValue]) throws -> Bool {
        let p = JS.toLowerCase(JS.string(prop))
        var v: [String] = []
        for i in value {
            guard case .string(let s) = i else { throw Throw() }
            v.append(JS.toLowerCase(s))
        }
        guard let first = v.first else { return false }
        switch condition {
        case "<", "<=", ">", ">=": return JS.compare(.string(p), condition, .string(first))
        case "=": return v.contains { JS.stringEquals($0, p) }
        case "!=": return !v.contains { JS.stringEquals($0, p) }
        case "contains": return containsFound(p, v)
        case "not_contains": return !containsFound(p, v)
        default: return false
        }
    }

    /// `!!v.find(i => p.includes(i))`: `find` returns the first matching string, so an empty string
    /// (always included) that comes first is found and is falsy.
    private static func containsFound(_ p: String, _ v: [String]) -> Bool {
        let pu = Array(p.utf16)
        for i in v where includes(pu, Array(i.utf16)) {
            return !i.isEmpty
        }
        return false
    }

    /// `String.prototype.includes` over UTF-16 code units.
    private static func includes(_ s: [UInt16], _ sub: [UInt16]) -> Bool {
        if sub.isEmpty { return true }
        if sub.count > s.count { return false }
        for start in 0...(s.count - sub.count) where Array(s[start..<(start + sub.count)]) == sub {
            return true
        }
        return false
    }
}
