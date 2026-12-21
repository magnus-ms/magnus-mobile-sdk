import Foundation

/// Loose-mode port of `clean`, `coerce` and `cmp` from `semver` 7 (as used by segment-utils).
/// Port of the Magnus Web SDK's semver subset; the golden vectors come from the real `semver` and win on any
/// difference.
enum SemverLite {
    private struct Parsed {
        let n: [Double]
        let pre: [Identifier]
        let version: String
    }

    private enum Identifier {
        case number(Double)
        case text(String)

        var isNumeric: Bool {
            switch self {
            case .number: return true
            case .text(let s): return SemverLite.allDigits(s)
            }
        }
        var asText: String {
            switch self {
            case .number(let d): return String(Int64(d))
            case .text(let s): return s
            }
        }
    }

    private static let maxSafe = 9_007_199_254_740_991.0
    private static let ws = "\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF"
    private static let id = "(?:[0-9]+|[0-9]*[a-zA-Z-][a-zA-Z0-9-]*)"
    private static let loose: NSRegularExpression? = try? NSRegularExpression(
        pattern: "^[v=\(ws)]*([0-9]+)\\.([0-9]+)\\.([0-9]+)(?:-?(\(id)(?:\\.\(id))*))?(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?\\z"
    )
    private static let coerceRe: NSRegularExpression? = try? NSRegularExpression(
        pattern: "(^|[^0-9])([0-9]{1,16})(?:\\.([0-9]{1,16}))?(?:\\.([0-9]{1,16}))?(?:\\z|[^0-9])"
    )

    fileprivate static func allDigits(_ s: String) -> Bool {
        !s.isEmpty && s.utf8.allSatisfy { $0 >= 0x30 && $0 <= 0x39 }
    }

    private static func group(_ m: NSTextCheckingResult, _ i: Int, _ s: NSString) -> String? {
        let r = m.range(at: i)
        return r.location == NSNotFound ? nil : s.substring(with: r)
    }

    private static func parse(_ v: String) -> Parsed? {
        if v.utf16.count > 256 { return nil }
        let trimmed = JS.trim(v)
        let ns = NSString(string: trimmed)
        guard let re = loose,
              let m = re.firstMatch(in: trimmed, options: [], range: NSRange(location: 0, length: ns.length)),
              let a = group(m, 1, ns).flatMap({ Double($0) }),
              let b = group(m, 2, ns).flatMap({ Double($0) }),
              let c = group(m, 3, ns).flatMap({ Double($0) })
        else { return nil }
        let n = [a, b, c]
        if n.contains(where: { $0 > maxSafe }) { return nil }
        var pre: [Identifier] = []
        if let p = group(m, 4, ns), !p.isEmpty {
            pre = p.split(separator: ".", omittingEmptySubsequences: false).map { part in
                let s = String(part)
                if allDigits(s), let d = Double(s), d < maxSafe { return .number(d) }
                return .text(s)
            }
        }
        var version = n.map { String(Int64($0)) }.joined(separator: ".")
        if !pre.isEmpty { version += "-" + pre.map { $0.asText }.joined(separator: ".") }
        return Parsed(n: n, pre: pre, version: version)
    }

    private static func cmpId(_ a: Identifier, _ b: Identifier) -> Int {
        let an = a.isNumeric, bn = b.isNumeric
        if an && bn {
            let x = numeric(a), y = numeric(b)
            return x == y ? 0 : (x < y ? -1 : 1)
        }
        if an && !bn { return -1 }
        if bn && !an { return 1 }
        let x = a.asText, y = b.asText
        if JS.stringEquals(x, y) { return 0 }
        return Array(x.utf16).lexicographicallyPrecedes(Array(y.utf16)) ? -1 : 1
    }

    private static func numeric(_ i: Identifier) -> Double {
        switch i {
        case .number(let d): return d
        case .text(let s): return Double(s) ?? .nan
        }
    }

    private static func compare(_ x: String, _ y: String) throws -> Int {
        guard let a = parse(x), let b = parse(y) else { throw SemverError.invalidVersion }
        for i in 0..<3 where a.n[i] != b.n[i] { return a.n[i] < b.n[i] ? -1 : 1 }
        if a.pre.isEmpty { return b.pre.isEmpty ? 0 : 1 }
        if b.pre.isEmpty { return -1 }
        var i = 0
        while true {
            if i >= a.pre.count && i >= b.pre.count { return 0 }
            if i >= b.pre.count { return 1 }
            if i >= a.pre.count { return -1 }
            let c = cmpId(a.pre[i], b.pre[i])
            if c != 0 { return c }
            i += 1
        }
    }

    private enum SemverError: Error { case invalidVersion }

    /// `semver.clean(v, { loose: true })`.
    static func clean(_ v: String) -> String? {
        var scalars = Array(JS.trim(v).unicodeScalars)
        var start = 0
        while start < scalars.count, scalars[start] == "=" || scalars[start] == "v" { start += 1 }
        scalars.removeFirst(start)
        var view = String.UnicodeScalarView()
        view.append(contentsOf: scalars)
        return parse(String(view))?.version
    }

    /// `semver.coerce(v, { loose: true })?.version`. Numbers are stringified like JS; other non-strings give nil.
    static func coerce(_ v: JSONValue) -> String? {
        let s: String
        switch v {
        case .number(let d): s = JS.numberToString(d)
        case .string(let str): s = str
        default: return nil
        }
        let ns = NSString(string: s)
        guard let re = coerceRe,
              let m = re.firstMatch(in: s, options: [], range: NSRange(location: 0, length: ns.length)),
              let major = group(m, 2, ns)
        else { return nil }
        let minor = group(m, 3, ns) ?? "0"
        let patch = group(m, 4, ns) ?? "0"
        return parse("\(major).\(minor).\(patch)")?.version
    }

    /// `semver.cmp(a, op, b)`. Returns nil for an unknown operator (the JS throws);
    /// also nil when an operand that has to be parsed is not a valid version (the JS throws there too).
    static func cmp(_ a: String, _ op: String, _ b: String) -> Bool? {
        switch op {
        case "===": return JS.stringEquals(a, b)
        case "!==": return !JS.stringEquals(a, b)
        case "", "=", "==": return (try? compare(a, b)).map { $0 == 0 }
        case "!=": return (try? compare(a, b)).map { $0 != 0 }
        case ">": return (try? compare(a, b)).map { $0 > 0 }
        case ">=": return (try? compare(a, b)).map { $0 >= 0 }
        case "<": return (try? compare(a, b)).map { $0 < 0 }
        case "<=": return (try? compare(a, b)).map { $0 <= 0 }
        default: return nil
        }
    }
}
