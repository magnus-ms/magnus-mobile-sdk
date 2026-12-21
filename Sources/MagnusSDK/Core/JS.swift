import Foundation

/// JavaScript value semantics on `JSONValue`, for line-by-line ports of the TypeScript Mutator logic.
/// Arrays and objects follow JS coercion rules (`[]` -> "", `{}` -> "[object Object]").
/// Verified against golden vectors generated from the real JS (`test-vectors/js.json`, `merge.json`).
enum JS {
    // MARK: String()

    /// `String(v)`.
    static func string(_ v: JSONValue) -> String {
        switch v {
        case .null: return "null"
        case .bool(let b): return b ? "true" : "false"
        case .number(let d): return numberToString(d)
        case .string(let s): return s
        case .array(let a):
            // Array.prototype.join(","): null elements become "".
            return a.map { e -> String in
                if case .null = e { return "" }
                return string(e)
            }.joined(separator: ",")
        case .object: return "[object Object]"
        }
    }

    /// `Number.prototype.toString()` for a double.
    static func numberToString(_ d: Double) -> String {
        if d.isNaN { return "NaN" }
        if d == 0 { return "0" } // also -0
        if d.isInfinite { return d < 0 ? "-Infinity" : "Infinity" }
        let negative = d < 0
        let (digits, n) = shortestDigits(abs(d))
        let k = digits.count
        var out: String
        if k <= n && n <= 21 {
            out = digits + String(repeating: "0", count: n - k)
        } else if 0 < n && n <= 21 {
            let idx = digits.index(digits.startIndex, offsetBy: n)
            out = String(digits[..<idx]) + "." + String(digits[idx...])
        } else if -6 < n && n <= 0 {
            out = "0." + String(repeating: "0", count: -n) + digits
        } else {
            let e = n - 1
            let sign = e < 0 ? "-" : "+"
            let first = String(digits.prefix(1))
            let rest = String(digits.dropFirst())
            out = (rest.isEmpty ? first : first + "." + rest) + "e" + sign + String(abs(e))
        }
        return negative ? "-" + out : out
    }

    /// Shortest round-trip digits of a positive finite double and the JS exponent `n`
    /// such that value = 0.DIGITS x 10^n.
    private static func shortestDigits(_ d: Double) -> (String, Int) {
        let desc = "\(d)" // Swift prints the shortest round-trip form: "123.456", "1e+21", "5e-324"
        var mantissa = desc
        var exp = 0
        if let eIdx = desc.firstIndex(where: { $0 == "e" || $0 == "E" }) {
            mantissa = String(desc[..<eIdx])
            exp = Int(desc[desc.index(after: eIdx)...]) ?? 0
        }
        var intPart = mantissa
        var fracPart = ""
        if let dot = mantissa.firstIndex(of: ".") {
            intPart = String(mantissa[..<dot])
            fracPart = String(mantissa[mantissa.index(after: dot)...])
        }
        var digits = intPart + fracPart
        var pointPos = intPart.count
        while digits.hasPrefix("0") && digits.count > 1 {
            digits.removeFirst()
            pointPos -= 1
        }
        while digits.hasSuffix("0") && digits.count > 1 { digits.removeLast() }
        return (digits, pointPos + exp)
    }

    // MARK: Number()

    /// `Number(v)`.
    static func number(_ v: JSONValue) -> Double {
        switch v {
        case .null: return 0
        case .bool(let b): return b ? 1 : 0
        case .number(let d): return d
        case .string(let s): return stringToNumber(s)
        case .array, .object: return stringToNumber(string(v))
        }
    }

    private static let whitespace: Set<UInt32> = [
        0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0xA0, 0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000, 0xFEFF,
    ]

    private static func isWhitespace(_ u: Unicode.Scalar) -> Bool {
        whitespace.contains(u.value) || (0x2000...0x200A).contains(u.value)
    }

    /// `String.prototype.trim()` (JS WhiteSpace and LineTerminator set).
    static func trim(_ s: String) -> String {
        var scalars = Array(s.unicodeScalars)
        while let l = scalars.last, isWhitespace(l) { scalars.removeLast() }
        var start = 0
        while start < scalars.count && isWhitespace(scalars[start]) { start += 1 }
        var out = String.UnicodeScalarView()
        out.append(contentsOf: scalars[start...])
        return String(out)
    }

    /// ASCII digits only: Swift's `Character.hexDigitValue` also accepts fullwidth forms, JS does not.
    private static func digitValue(_ u: Unicode.Scalar) -> Int? {
        switch u.value {
        case 0x30...0x39: return Int(u.value) - 0x30
        case 0x61...0x66: return Int(u.value) - 0x61 + 10
        case 0x41...0x46: return Int(u.value) - 0x41 + 10
        default: return nil
        }
    }

    private static func isDigit(_ u: Unicode.Scalar) -> Bool { u.value >= 0x30 && u.value <= 0x39 }

    /// StringToNumber: trim, empty -> 0, hex/octal/binary, Infinity, otherwise a strict decimal literal.
    private static func stringToNumber(_ raw: String) -> Double {
        let s = trim(raw)
        if s.isEmpty { return 0 }
        let chars = Array(s.unicodeScalars)
        if chars.count > 2, chars[0] == "0" {
            var radix = 0
            switch chars[1] {
            case "x", "X": radix = 16
            case "o", "O": radix = 8
            case "b", "B": radix = 2
            default: break
            }
            if radix != 0 {
                var value = 0.0
                for c in chars[2...] {
                    guard let digit = digitValue(c), digit < radix else { return .nan }
                    value = value * Double(radix) + Double(digit)
                }
                return value
            }
        }
        var i = 0
        var sign = 1.0
        if chars[0] == "+" || chars[0] == "-" {
            if chars[0] == "-" { sign = -1 }
            i = 1
        }
        var body = String.UnicodeScalarView()
        body.append(contentsOf: chars[i...])
        if String(body) == "Infinity" { return sign * Double.infinity }
        // StrDecimalLiteral: digits [. digits?] | . digits, then optional exponent.
        var j = i
        var intDigits = ""
        while j < chars.count, isDigit(chars[j]) { intDigits.unicodeScalars.append(chars[j]); j += 1 }
        var fracDigits = ""
        if j < chars.count, chars[j] == "." {
            j += 1
            while j < chars.count, isDigit(chars[j]) { fracDigits.unicodeScalars.append(chars[j]); j += 1 }
        }
        if intDigits.isEmpty && fracDigits.isEmpty { return .nan }
        var expPart = ""
        if j < chars.count, chars[j] == "e" || chars[j] == "E" {
            j += 1
            var expSign = ""
            if j < chars.count, chars[j] == "+" || chars[j] == "-" { expSign = String(chars[j]); j += 1 }
            var expDigits = ""
            while j < chars.count, isDigit(chars[j]) { expDigits.unicodeScalars.append(chars[j]); j += 1 }
            if expDigits.isEmpty { return .nan }
            expPart = "e" + expSign + expDigits
        }
        if j != chars.count { return .nan }
        let literal = (intDigits.isEmpty ? "0" : intDigits) + "." + (fracDigits.isEmpty ? "0" : fracDigits) + expPart
        guard let d = Double(literal) else { return .nan }
        return sign * d
    }

    /// `String.prototype.toLowerCase()`: full Unicode lowercase mapping plus the Final_Sigma rule
    /// (U+03A3 becomes U+03C2 after a cased letter, ignoring case-ignorable scalars, and not before one).
    static func toLowerCase(_ s: String) -> String {
        let scalars = Array(s.unicodeScalars)
        var out = String.UnicodeScalarView()
        for (index, u) in scalars.enumerated() {
            if u.value == 0x03A3 {
                var before = false
                var k = index - 1
                while k >= 0, scalars[k].properties.isCaseIgnorable { k -= 1 }
                if k >= 0, scalars[k].properties.isCased { before = true }
                var after = false
                var m = index + 1
                while m < scalars.count, scalars[m].properties.isCaseIgnorable { m += 1 }
                if m < scalars.count, scalars[m].properties.isCased { after = true }
                out.append(Unicode.Scalar(before && !after ? 0x03C2 : 0x03C3)!)
            } else {
                out.append(contentsOf: u.properties.lowercaseMapping.unicodeScalars)
            }
        }
        return String(out)
    }

    // MARK: truthiness and equality

    /// JS truthiness. Arrays and objects are always truthy.
    static func truthy(_ v: JSONValue) -> Bool {
        switch v {
        case .null: return false
        case .bool(let b): return b
        case .number(let d): return !(d == 0 || d.isNaN)
        case .string(let s): return !s.isEmpty
        case .array, .object: return true
        }
    }

    /// `a === b`. Arrays and objects compare by identity in JS; two distinct values here are never identical.
    static func strictEquals(_ a: JSONValue, _ b: JSONValue) -> Bool {
        switch (a, b) {
        case (.null, .null): return true
        case (.bool(let x), .bool(let y)): return x == y
        case (.number(let x), .number(let y)): return x == y // NaN != NaN, 0 == -0
        case (.string(let x), .string(let y)): return stringEquals(x, y)
        default: return false
        }
    }

    /// JS string equality: by UTF-16 code units. Swift `==` uses canonical equivalence ("\u{E9}" == "e\u{301}").
    static func stringEquals(_ a: String, _ b: String) -> Bool {
        a.utf16.elementsEqual(b.utf16)
    }

    /// SameValueZero (`Array.prototype.includes`): like `===` but NaN equals NaN.
    static func sameValueZero(_ a: JSONValue, _ b: JSONValue) -> Bool {
        if case .number(let x) = a, case .number(let y) = b, x.isNaN, y.isNaN { return true }
        return strictEquals(a, b)
    }

    // MARK: relational comparison

    /// `a < b`, `a <= b`, `a > b`, `a >= b` by the JS abstract relational comparison.
    /// Two strings compare by UTF-16 code units; otherwise both sides go through ToNumber and NaN gives false.
    /// An unknown operator returns false.
    static func compare(_ a: JSONValue, _ op: String, _ b: JSONValue) -> Bool {
        let pa = toPrimitive(a)
        let pb = toPrimitive(b)
        if case .string(let x) = pa, case .string(let y) = pb {
            let ux = Array(x.utf16), uy = Array(y.utf16)
            switch op {
            case "<": return ux.lexicographicallyPrecedes(uy)
            case ">": return uy.lexicographicallyPrecedes(ux)
            case "<=": return !uy.lexicographicallyPrecedes(ux)
            case ">=": return !ux.lexicographicallyPrecedes(uy)
            default: return false
            }
        }
        let x = number(pa), y = number(pb)
        switch op {
        case "<": return x < y
        case ">": return x > y
        case "<=": return x <= y
        case ">=": return x >= y
        default: return false
        }
    }

    private static func toPrimitive(_ v: JSONValue) -> JSONValue {
        switch v {
        case .array, .object: return .string(string(v))
        default: return v
        }
    }

    // MARK: JSON

    /// `JSON.stringify(v)`. Object keys are ordered like JS for integer-like keys (ascending first),
    /// then the rest sorted; the original insertion order is not kept by `JSONValue`.
    static func stringify(_ v: JSONValue) -> String {
        var out = ""
        writeJSON(v, to: &out)
        return out
    }

    /// `JSON.parse(s)`; nil when `s` is not valid JSON.
    static func parse(_ s: String) -> JSONValue? {
        JSONValue.parse(Data(s.utf8))
    }

    private static func writeJSON(_ v: JSONValue, to out: inout String) {
        switch v {
        case .null: out += "null"
        case .bool(let b): out += b ? "true" : "false"
        case .number(let d): out += d.isFinite ? numberToString(d) : "null"
        case .string(let s): writeJSONString(s, to: &out)
        case .array(let a):
            out += "["
            for (i, e) in a.enumerated() {
                if i > 0 { out += "," }
                writeJSON(e, to: &out)
            }
            out += "]"
        case .object(let o):
            out += "{"
            for (i, k) in orderedKeys(o).enumerated() {
                if i > 0 { out += "," }
                writeJSONString(k, to: &out)
                out += ":"
                writeJSON(o[k] ?? .null, to: &out)
            }
            out += "}"
        }
    }

    private static func arrayIndex(_ key: String) -> Int? {
        guard !key.isEmpty, key.utf8.count <= 10, key.utf8.allSatisfy({ $0 >= 0x30 && $0 <= 0x39 }) else { return nil }
        if key.count > 1 && key.hasPrefix("0") { return nil }
        guard let n = Int(key), n < 4_294_967_295 else { return nil }
        return n
    }

    private static func orderedKeys(_ o: [String: JSONValue]) -> [String] {
        var ints: [(Int, String)] = []
        var others: [String] = []
        for k in o.keys {
            if let n = arrayIndex(k) { ints.append((n, k)) } else { others.append(k) }
        }
        ints.sort { $0.0 < $1.0 }
        others.sort { Array($0.utf16).lexicographicallyPrecedes(Array($1.utf16)) }
        return ints.map { $0.1 } + others
    }

    private static func writeJSONString(_ s: String, to out: inout String) {
        out += "\""
        for u in s.unicodeScalars {
            switch u {
            case "\"": out += "\\\""
            case "\\": out += "\\\\"
            case "\u{08}": out += "\\b"
            case "\u{0C}": out += "\\f"
            case "\n": out += "\\n"
            case "\r": out += "\\r"
            case "\t": out += "\\t"
            default:
                if u.value < 0x20 {
                    out += String(format: "\\u%04x", u.value)
                } else {
                    out.unicodeScalars.append(u)
                }
            }
        }
        out += "\""
    }

    // MARK: lodash merge

    /// `lodash.merge(target, source)` on the JSON domain, returning the merged value (inputs are not mutated).
    /// - missing or null target: starts from `{}`;
    /// - primitive target: returned unchanged;
    /// - arrays merge by index; an object merged into an array only touches integer-index keys;
    /// - an array or object source value replaces a non-container value with a fresh container;
    /// - `null` in the source is assigned;
    /// - a top-level string source spreads its UTF-16 code units as index keys; number, bool and null sources do nothing.
    /// Divergence: an index more than 65 536 past the end of an array target is ignored (JS would build a sparse array).
    static func merge(_ target: JSONValue?, _ source: JSONValue) -> JSONValue {
        switch target {
        case nil, .some(.null): return mergeContainer(.object([:]), source)
        case .some(.object), .some(.array): return mergeContainer(target ?? .object([:]), source)
        case .some(let other): return other
        }
    }

    private static func entries(of source: JSONValue) -> [(String, JSONValue)] {
        switch source {
        case .object(let o): return o.map { ($0.key, $0.value) }
        case .array(let a): return a.enumerated().map { (String($0.offset), $0.element) }
        case .string(let s):
            return Array(s.utf16).enumerated().map { (String($0.offset), .string(String(utf16CodeUnits: [$0.element], count: 1))) }
        default: return []
        }
    }

    private static func slot(_ container: JSONValue, _ key: String) -> JSONValue? {
        switch container {
        case .object(let o): return o[key]
        case .array(let a):
            if let i = arrayIndex(key), i < a.count { return a[i] }
            return nil
        default: return nil
        }
    }

    private static func assign(_ container: JSONValue, _ key: String, _ value: JSONValue) -> JSONValue {
        switch container {
        case .object(var o):
            o[key] = value
            return .object(o)
        case .array(var a):
            guard let i = arrayIndex(key), i < a.count + 65_536 else { return container }
            while a.count <= i { a.append(.null) }
            a[i] = value
            return .array(a)
        default: return container
        }
    }

    private static func mergeContainer(_ container: JSONValue, _ source: JSONValue) -> JSONValue {
        var result = container
        for (key, sv) in entries(of: source) {
            switch sv {
            case .array:
                var inner = JSONValue.array([])
                if let existing = slot(result, key), case .array = existing { inner = existing }
                result = assign(result, key, mergeContainer(inner, sv))
            case .object:
                var inner = JSONValue.object([:])
                if let existing = slot(result, key) {
                    switch existing {
                    case .object, .array: inner = existing
                    default: break
                    }
                }
                result = assign(result, key, mergeContainer(inner, sv))
            default:
                result = assign(result, key, sv)
            }
        }
        return result
    }
}
