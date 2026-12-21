import Foundation

/// JSON value used across the SDK (properties, config, wire payloads).
enum JSONValue: Equatable, Hashable, Codable, Sendable {
    case null
    case bool(Bool)
    case number(Double)
    case string(String)
    case array([JSONValue])
    case object([String: JSONValue])

    /// Builds a value from a Foundation object. Returns nil for unsupported types
    /// and for non-finite numbers. A `nil` at any depth of `Optional`, also boxed in `Any`
    /// (`let v: Any = optionalString`), is `.null`; a non-nil `Optional` is its value.
    init?(any value: Any?) {
        guard let value = JSONValue.unwrapped(value) else { self = .null; return }
        if value is NSNull { self = .null; return }
        // Native Swift Bool (must precede the NSNumber branch: on Darwin NSNumber(1) also casts to Bool).
        if type(of: value) == Bool.self, let b = value as? Bool { self = .bool(b); return }
        if let n = value as? NSNumber {
            if JSONValue.isBoolean(n) {
                self = .bool(n.boolValue)
            } else {
                let d = n.doubleValue
                guard d.isFinite else { return nil }
                self = .number(d)
            }
            return
        }
        switch value {
        case let s as String:
            self = .string(s)
        case let i as Int: self = .number(Double(i))
        case let i as Int8: self = .number(Double(i))
        case let i as Int16: self = .number(Double(i))
        case let i as Int32: self = .number(Double(i))
        case let i as Int64: self = .number(Double(i))
        case let i as UInt: self = .number(Double(i))
        case let i as UInt8: self = .number(Double(i))
        case let i as UInt16: self = .number(Double(i))
        case let i as UInt32: self = .number(Double(i))
        case let i as UInt64: self = .number(Double(i))
        case let f as Float:
            guard f.isFinite else { return nil }
            self = .number(Double(f))
        case let d as Double:
            guard d.isFinite else { return nil }
            self = .number(d)
        case let a as [Any?]:
            var out: [JSONValue] = []
            out.reserveCapacity(a.count)
            for item in a {
                guard let v = JSONValue(any: item) else { return nil }
                out.append(v)
            }
            self = .array(out)
        case let o as [String: Any?]:
            var out: [String: JSONValue] = [:]
            for (k, item) in o {
                guard let v = JSONValue(any: item) else { return nil }
                out[k] = v
            }
            self = .object(out)
        default:
            return nil
        }
    }

    /// The value inside any number of `Optional` layers, including ones boxed in `Any` (which `guard let` does not
    /// see); `nil` when one of them is `nil`.
    private static func unwrapped(_ value: Any?) -> Any? {
        guard let value = value else { return nil }
        let mirror = Mirror(reflecting: value)
        guard mirror.displayStyle == .optional else { return value }
        guard let wrapped = mirror.children.first?.value else { return nil }
        return unwrapped(wrapped)
    }

    private static func isBoolean(_ n: NSNumber) -> Bool {
        #if canImport(Darwin)
        return CFGetTypeID(n) == CFBooleanGetTypeID()
        #else
        return n === NSNumber(value: true) || n === NSNumber(value: false)
            || String(cString: n.objCType) == "B"
        #endif
    }

    /// Back to a Foundation object (`.null` becomes `NSNull`).
    var any: Any {
        switch self {
        case .null: return NSNull()
        case .bool(let b): return b
        case .number(let d): return d
        case .string(let s): return s
        case .array(let a): return a.map { $0.any }
        case .object(let o): return o.mapValues { $0.any }
        }
    }

    /// Serialised JSON (UTF-8). Non-finite numbers cannot occur through `init?(any:)`; if built by hand they become null.
    func jsonData() -> Data {
        var out = Data()
        write(to: &out)
        return out
    }

    static func parse(_ data: Data) -> JSONValue? {
        try? JSONDecoder().decode(JSONValue.self, from: data)
    }

    private func write(to out: inout Data) {
        switch self {
        case .null: out.append(contentsOf: Array("null".utf8))
        case .bool(let b): out.append(contentsOf: Array((b ? "true" : "false").utf8))
        case .number(let d):
            if !d.isFinite {
                out.append(contentsOf: Array("null".utf8))
            } else if d == d.rounded(), abs(d) < 1e15 {
                out.append(contentsOf: Array(String(Int64(d)).utf8))
            } else {
                out.append(contentsOf: Array("\(d)".utf8))
            }
        case .string(let s): JSONValue.writeString(s, to: &out)
        case .array(let a):
            out.append(0x5B)
            for (i, v) in a.enumerated() {
                if i > 0 { out.append(0x2C) }
                v.write(to: &out)
            }
            out.append(0x5D)
        case .object(let o):
            out.append(0x7B)
            for (i, k) in o.keys.sorted().enumerated() {
                if i > 0 { out.append(0x2C) }
                JSONValue.writeString(k, to: &out)
                out.append(0x3A)
                o[k]?.write(to: &out)
            }
            out.append(0x7D)
        }
    }

    private static func writeString(_ s: String, to out: inout Data) {
        var r = "\""
        for u in s.unicodeScalars {
            switch u {
            case "\"": r += "\\\""
            case "\\": r += "\\\\"
            case "\n": r += "\\n"
            case "\r": r += "\\r"
            case "\t": r += "\\t"
            default:
                if u.value < 0x20 {
                    r += String(format: "\\u%04x", u.value)
                } else {
                    r.unicodeScalars.append(u)
                }
            }
        }
        r += "\""
        out.append(contentsOf: Array(r.utf8))
    }

    // MARK: Codable

    init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        if c.decodeNil() { self = .null }
        else if let b = try? c.decode(Bool.self) { self = .bool(b) }
        else if let d = try? c.decode(Double.self) { self = .number(d) }
        else if let s = try? c.decode(String.self) { self = .string(s) }
        else if let a = try? c.decode([JSONValue].self) { self = .array(a) }
        else if let o = try? c.decode([String: JSONValue].self) { self = .object(o) }
        else {
            throw DecodingError.dataCorruptedError(in: c, debugDescription: "Unsupported JSON value")
        }
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.singleValueContainer()
        switch self {
        case .null: try c.encodeNil()
        case .bool(let b): try c.encode(b)
        case .number(let d): try c.encode(d)
        case .string(let s): try c.encode(s)
        case .array(let a): try c.encode(a)
        case .object(let o): try c.encode(o)
        }
    }
}
