import Foundation
#if canImport(StoreKit)
import StoreKit
#endif

/// The Magnus SDK: EvTruck analytics, Mutator remote config and A/B experiments, purchases.
///
/// Every call is thread-safe and can be made from any thread; callbacks are `@MainActor` and run on the main thread.
/// Nothing throws: an invalid argument is logged as a warning and the call does nothing.
///
/// Calls made before `start` are kept in memory and run, in order, once the SDK has started: before `start` the SDK
/// sends nothing and writes nothing to disk, so it can wait for the user's consent.
public enum Magnus {
    private static let current = Locked(Core())

    static var core: Core {
        current.withLock { $0 }
    }

    /// Starts the SDK. Call it at launch (`application(_:didFinishLaunchingWithOptions:)`) or later, after the
    /// user's consent. A second call is ignored with a warning.
    ///
    /// An empty token (after trimming whitespace) puts the SDK in quiet mode: no requests; `config` gives the defaults
    /// with source `.defaults` and `ready` gives the `idfm` with `sessionNumber` 0; other calls are ignored.
    ///
    /// The work happens off the calling thread. The SDK first checks that its files can be used: the device is
    /// unlocked, or a small file written into the SDK's storage reads back (iOS data protection; e.g. a background
    /// launch after a reboot, before the first unlock, cannot). Until then it re-checks when protected data becomes
    /// available and when the app comes to the foreground, and keeps the calls in memory.
    public static func start(token: String, options: MagnusOptions = MagnusOptions()) {
        core.start(token: token, options: options, environment: .system())
    }

    /// Tracks an event. `params` must be JSON values: `String`, finite numbers, `Bool`, `NSNull`, arrays and
    /// dictionaries of them; a `nil` `Optional` among them is sent as JSON `null`. Other values (e.g. `Date`) or an
    /// event over 32 KB of JSON: warning, event dropped. The event keeps the time of this call.
    public static func track(_ event: String, params: [String: Any]? = nil) {
        var converted: [String: JSONValue] = [:]
        if let params = params {
            guard case .object(let o)? = JSONValue(any: params) else {
                Log.warn("track: event \"\(event)\" dropped: params must be JSON values (String, finite number, Bool, "
                    + "NSNull, arrays and dictionaries of them)")
                return
            }
            converted = o
        }
        core.track(event, converted)
    }

    /// Sets a user property. `String` as is, a finite number or `Bool` as its string, `nil` as "". Other values, or
    /// over 32 KB: warning, ignored.
    public static func set(_ name: String, _ value: Any?) {
        guard let v = JSONValue(any: value) else {
            Log.warn("set: user property \"\(name)\" ignored: the value must be a String, a finite number, a Bool or nil")
            return
        }
        core.set(name, v)
    }

    /// The app's user id, sent as `uid` to EvTruck, Mutator and SubTruck. Stored. `nil` or "" clears it.
    public static func setUID(_ uid: String?) {
        core.setUID(uid)
    }

    /// The device's Adjust id (`Adjust.adid`), sent as `adjust_uid`. Stored. Ends the wait set by `mmpIdTimeout`.
    public static func setAdjustId(_ id: String) {
        guard !id.isEmpty else {
            Log.warn("setAdjustId: empty id ignored")
            return
        }
        core.setAdjustId(id)
    }

    /// The device's AppsFlyer id (`AppsFlyerLib.getAppsFlyerUID()`), sent as `appsflyer_uid`. Stored. Ends the wait
    /// set by `mmpIdTimeout`.
    public static func setAppsFlyerId(_ id: String) {
        guard !id.isEmpty else {
            Log.warn("setAppsFlyerId: empty id ignored")
            return
        }
        core.setAppsFlyerId(id)
    }

    /// The install's attribution, used for the stratification of experiments. Stored; not sent to EvTruck.
    /// Both `nil` (or empty) means organic. Ends the wait set by `attributionTimeout`.
    public static func setAttribution(source: String?, campaignId: String?) {
        core.setAttribution(Attribution(source: source, campaignId: campaignId))
    }

    /// Called once, on the main thread, when the config is ready: at the start of the first session (the first
    /// time the app is in the foreground), or at once (asynchronously) if it is ready already.
    ///
    /// The callback is main-actor isolated and runs on the main thread, so it can update UI state directly; what it
    /// captures is used on the main thread.
    public static func config(_ callback: @escaping @MainActor (MagnusConfig, ConfigMeta) -> Void) {
        core.onConfig(callback)
    }

    /// The config, once it is ready (see `config(_:)`).
    public static func config() async -> (MagnusConfig, ConfigMeta) {
        await withCheckedContinuation { continuation in
            config { continuation.resume(returning: ($0, $1)) }
        }
    }

    /// Called once, on the main thread, when the `idfm` and the session are known: at the first foreground of the
    /// process, or at once (asynchronously) if that has happened already.
    ///
    /// The callback is main-actor isolated and runs on the main thread, so it can update UI state directly; what it
    /// captures is used on the main thread.
    public static func ready(_ callback: @escaping @MainActor (ReadyInfo) -> Void) {
        core.onReady(callback)
    }

    /// Reports a purchase: the transaction goes to SubTruck (revenue in experiments) and `ecommerce_purchase` plus
    /// `subscription_success` / `in_app_success` go to EvTruck, with the time of this call. A repeated transaction id
    /// is ignored.
    public static func trackPurchase(_ purchase: MagnusPurchase) {
        core.trackPurchase(purchase)
    }

    #if canImport(StoreKit)
    /// `trackPurchase` for a verified StoreKit 2 transaction and its product. A revoked transaction (`revocationDate`
    /// set: refunded, or revoked by Apple) is not a purchase: it is skipped with a debug message.
    @available(iOS 15, macOS 12, *)
    public static func trackPurchase(transaction: Transaction, product: Product) {
        guard let purchase = MagnusPurchase(transaction: transaction, product: product) else {
            Log.debug("trackPurchase: transaction \(transaction.id) is revoked, not reported")
            return
        }
        trackPurchase(purchase)
    }
    #endif

    /// The `idfm` as a UUID, for `Product.PurchaseOption.appAccountToken(_:)` (StoreKit 2) or
    /// `SKMutablePayment.applicationUsername` (StoreKit 1), so App Store notifications link to this device.
    ///
    /// `nil` until the SDK has read its storage: before `start`, shortly after it (the read happens off the calling
    /// thread), and while data protection keeps the storage unusable (see `start`). Read it when making the purchase,
    /// not at launch; after `ready` it is always set.
    /// It stays `nil` for the whole launch when the stored `idfm` cannot be read (Magnus stays off; the next launch
    /// tries again).
    public static var appAccountToken: UUID? {
        core.appAccountToken
    }

    /// Sends the queued events and user properties now.
    public static func flush() {
        core.flush()
    }

    // MARK: - Tests

    /// `start` with fakes instead of the system (storage directory, HTTP, scheduler, lifecycle, device, random,
    /// protected data).
    static func _startForTesting(token: String, options: MagnusOptions, environment: MagnusEnvironment) {
        core.start(token: token, options: options, environment: environment)
    }

    /// A fresh SDK instance, as in a new process. Waits for the old instance's core queue.
    static func _resetForTesting() {
        let old = current.withLock { instance -> Core in
            let old = instance
            instance = Core()
            return old
        }
        old.queue.sync {}
        Log.debugEnabled = false
    }
}
