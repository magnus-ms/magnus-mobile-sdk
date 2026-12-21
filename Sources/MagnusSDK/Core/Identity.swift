import Foundation

/// Identifiers every request carries. Values live in the key-value store under `identity/…`.
///
/// `idfm` is minted (random lowercase UUID) and persisted only when none is stored (or the stored content is not a
/// non-empty JSON string: corrupt, warned about). A stored non-empty string is kept as-is even if it is not a valid
/// UUID. A stored `idfm` that exists but cannot be read makes `init` throw, and nothing is written. There is no way to set it
/// from outside.
///
/// Every value is read from the store once, at init, and kept in memory; getters never touch the disk, so
/// the ids do not go blank if the files cannot be read later. Setters update memory and persist immediately (a failed
/// write still leaves the new value in memory for this process); an empty string is stored as `nil`.
/// Not thread-safe: used from the SDK's core queue only.
final class Identity {
    private enum Key {
        static let idfm = "identity/idfm"
        static let uid = "identity/uid"
        static let adjustId = "identity/adjust_id"
        static let appsFlyerId = "identity/appsflyer_id"
        static let attribution = "identity/attribution"
    }

    private let store: KeyValueStore
    let idfm: String
    private var uidValue: String?
    private var adjustIdValue: String?
    private var appsFlyerIdValue: String?
    private var attributionValue: Attribution?

    /// Throws when the stored `idfm` exists but cannot be read: it is then neither used nor replaced.
    init(store: KeyValueStore) throws {
        self.store = store
        let storedBytes = try store.existingData(Key.idfm)
        if let bytes = storedBytes, let stored = try? JSONDecoder().decode(String.self, from: bytes), !stored.isEmpty {
            idfm = stored
        } else {
            if storedBytes != nil { Log.warn("identity: the stored idfm is corrupt, a new one is minted") }
            let fresh = UUID().uuidString.lowercased()
            store.put(fresh, Key.idfm)
            idfm = fresh
        }
        uidValue = Identity.nonEmpty(store.get(Key.uid, as: String.self))
        adjustIdValue = Identity.nonEmpty(store.get(Key.adjustId, as: String.self))
        appsFlyerIdValue = Identity.nonEmpty(store.get(Key.appsFlyerId, as: String.self))
        attributionValue = store.get(Key.attribution, as: Attribution.self)
    }

    var uid: String? {
        get { uidValue }
        set { uidValue = write(newValue, Key.uid) }
    }

    var adjustId: String? {
        get { adjustIdValue }
        set { adjustIdValue = write(newValue, Key.adjustId) }
    }

    var appsFlyerId: String? {
        get { appsFlyerIdValue }
        set { appsFlyerIdValue = write(newValue, Key.appsFlyerId) }
    }

    /// `nil` = never set. Organic is `Attribution(source: nil, campaignId: nil)`.
    var attribution: Attribution? {
        get { attributionValue }
        set {
            attributionValue = newValue.map {
                Attribution(source: Identity.nonEmpty($0.source), campaignId: Identity.nonEmpty($0.campaignId))
            }
            store.put(attributionValue, Key.attribution)
        }
    }

    /// Persists the value (`nil` for empty) and returns what is kept in memory.
    private func write(_ value: String?, _ key: String) -> String? {
        let v = Identity.nonEmpty(value)
        store.put(v, key)
        return v
    }

    private static func nonEmpty(_ s: String?) -> String? { (s?.isEmpty ?? true) ? nil : s }
}
