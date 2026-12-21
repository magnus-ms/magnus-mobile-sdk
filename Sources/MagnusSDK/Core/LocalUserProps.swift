import Foundation

/// User properties set through the SDK and per-event counters, kept locally so Mutator segments
/// (`user props`) and `performed_events` can read them. Values keep their JSON type.
/// Keys: `user_props/props`, `user_props/counters`. Not thread-safe: core queue only.
final class LocalUserProps {
    private static let propsKey = "user_props/props"
    private static let countersKey = "user_props/counters"

    private let store: KeyValueStore
    private(set) var all: [String: JSONValue]
    private(set) var counters: [String: Int]

    init(store: KeyValueStore) {
        self.store = store
        all = store.get(Self.propsKey, as: [String: JSONValue].self) ?? [:]
        counters = store.get(Self.countersKey, as: [String: Int].self) ?? [:]
    }

    func set(_ name: String, _ value: JSONValue) {
        all[name] = value
        store.put(all, Self.propsKey)
    }

    func increment(_ event: String) {
        counters[event, default: 0] += 1
        store.put(counters, Self.countersKey)
    }
}
