import Foundation
@testable import MagnusSDK

/// Decodes a vector input fragment with a plain `JSONDecoder()` (models map snake_case keys themselves).
func decodeVector<T: Decodable>(_ type: T.Type, _ v: JSONValue?) throws -> T {
    try JSONDecoder().decode(type, from: (v ?? .null).jsonData())
}

func vectorObject(_ v: JSONValue?) -> [String: JSONValue] {
    if case .object(let o)? = v { return o }
    return [:]
}

func vectorCounters(_ v: JSONValue?) -> [String: Int] {
    var out: [String: Int] = [:]
    for (k, x) in vectorObject(v) {
        if case .number(let d) = x { out[k] = Int(d) }
    }
    return out
}

/// `_mapValues(_keyBy(parameters, 'key'), 'value')`: with duplicate keys the last one wins.
func configValues(_ parameters: [Parameter]) -> [String: JSONValue] {
    var out: [String: JSONValue] = [:]
    for p in parameters { out[p.key] = p.value }
    return out
}

/// Equal, or both strings parse as a JSON object/array and the parsed values are equal
/// (`JSON.stringify` key order is not compared).
func sameConfigValue(_ a: JSONValue?, _ b: JSONValue?) -> Bool {
    if a == b { return true }
    guard case .string(let x)? = a, case .string(let y)? = b,
          let px = JS.parse(x), let py = JS.parse(y) else { return false }
    switch px {
    case .object, .array: return px == py
    default: return false
    }
}

/// Differences between two `values` maps, empty when they match.
func configValuesDiff(_ got: [String: JSONValue], _ want: JSONValue?) -> String? {
    let w = vectorObject(want)
    let keys = Set(got.keys).union(w.keys)
    let bad = keys.sorted().filter { !sameConfigValue(got[$0], w[$0]) }
    if bad.isEmpty { return nil }
    return bad.map { "\($0): got \(got[$0].map { JS.stringify($0) } ?? "missing"), want \(w[$0].map { JS.stringify($0) } ?? "missing")" }
        .joined(separator: "; ")
}
