import Foundation

/// Typed access to the remote config values, for the keys of the app's `defaults` only.
/// Values are already normalized to the types of the defaults (`Normalize`).
public struct MagnusConfig: Sendable {
    private let values: [String: JSONValue]

    init(values: [String: JSONValue]) { self.values = values }

    /// A string as is; a number or a bool as its JS string; anything else, and a missing key, is "".
    public func string(_ key: String) -> String {
        switch values[key] {
        case .string(let s)?: return s
        case .number(let d)?: return JS.numberToString(d)
        case .bool(let b)?: return b ? "true" : "false"
        default: return ""
        }
    }

    /// `true` or `false` as is, otherwise JS truthiness; a missing key is false.
    public func bool(_ key: String) -> Bool {
        switch values[key] {
        case .bool(let b)?: return b
        case let v?: return JS.truthy(v)
        case nil: return false
        }
    }

    /// A number (truncated toward zero) or a numeric string; anything else is 0.
    public func int(_ key: String) -> Int {
        let d = double(key)
        guard d.isFinite else { return 0 }
        if d >= Double(Int.max) { return Int.max }
        if d <= Double(Int.min) { return Int.min }
        return Int(d)
    }

    /// A number or a numeric string; anything else is 0.
    public func double(_ key: String) -> Double {
        switch values[key] {
        case .number(let d)?: return d.isFinite ? d : 0
        case .string(let s)?:
            guard let d = Double(s.trimmingCharacters(in: .whitespacesAndNewlines)), d.isFinite else { return 0 }
            return d
        default: return 0
        }
    }

    /// The value as Foundation objects (`NSNull`, `Bool`, `Double`, `String`, arrays, dictionaries); nil for a
    /// key that is not in the defaults.
    public func value(_ key: String) -> Any? {
        values[key]?.any
    }

    /// Decodes the value as `T`; nil when the key is missing or the value does not fit.
    public func decode<T: Decodable>(_ key: String, as type: T.Type) -> T? {
        guard let v = values[key] else { return nil }
        return try? JSONDecoder().decode(type, from: v.jsonData())
    }
}

public struct AppliedExperiment: Equatable, Sendable {
    public let experimentId: Int
    public let variantId: Int

    public init(experimentId: Int, variantId: Int) {
        self.experimentId = experimentId; self.variantId = variantId
    }
}

public struct ConfigMeta: Sendable {
    public enum Source: String, Sendable { case network, cache, defaults }

    public let source: Source
    public let experiments: [AppliedExperiment]

    public init(source: Source, experiments: [AppliedExperiment]) {
        self.source = source; self.experiments = experiments
    }
}

/// Port of the Magnus Web SDK's `appliedExperiments`: a saved variant counts only for an experiment present in the
/// config, running or collecting, whose variants include it. Ascending experiment-id order, as JS lists integer keys.
func appliedExperiments(_ cache: FetchConfigResponse, _ all: [Int: SavedVariant]) -> [AppliedExperiment] {
    var out: [AppliedExperiment] = []
    for id in all.keys.sorted() {
        guard case .variant(let v)? = all[id],
              let exp = cache.experiments.first(where: { $0.id == id }),
              exp.status == "running" || exp.status == "collecting",
              exp.variants.contains(where: { $0.id == v }) else { continue }
        out.append(AppliedExperiment(experimentId: id, variantId: v))
    }
    return out
}
