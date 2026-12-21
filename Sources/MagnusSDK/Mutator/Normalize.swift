import Foundation

/// Port of the Magnus Web SDK's normalization: coerces config values to the types of the app's defaults.
/// Only keys of `defaults` survive.
enum Normalize {
    static func run(values: [String: JSONValue], defaults: [String: JSONValue]) -> [String: JSONValue] {
        var out: [String: JSONValue] = [:]
        for (key, def) in defaults {
            out[key] = convertType(values[key], def)
        }
        return out
    }

    /// `convertType(value, def)`; nil is JS `undefined`.
    private static func convertType(_ value: JSONValue?, _ def: JSONValue) -> JSONValue {
        guard let value = value, value != .null else { return def }
        switch def {
        case .string:
            // `value || def`
            return JS.truthy(value) ? value : def
        case .object, .array:
            // `JSON.parse(value as string)`: a non-string goes through String() first; failure gives the default
            return JS.parse(JS.string(value)) ?? def
        case .bool:
            return .bool(JS.truthy(value))
        default:
            return value
        }
    }
}
