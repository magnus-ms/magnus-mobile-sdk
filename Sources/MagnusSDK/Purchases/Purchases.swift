import Foundation

/// Purchases: the transaction goes to SubTruck (so experiment revenue links to this user's `idfm` on the
/// backend) and `ecommerce_purchase` + `subscription_success` / `in_app_success` go to EvTruck.
///
/// Delivery to SubTruck is durable (own `FileQueue`, `RetryingSender`): a lost purchase is lost revenue.
/// A transaction id is remembered (last 1000, key `purchases/seen`) from the moment the purchase is queued;
/// a repeat (StoreKit 2 `Transaction.updates` re-delivers) is ignored entirely.
///
/// Queue item: `{"transaction":{"productId","orderId"},"revenue","currency","is_subscription"}` (JSON, sorted keys).
/// The body header (ids, versions) is built at send time. Not thread-safe: core queue only.
final class Purchases {
    static let seenKey = "purchases/seen"
    static let maxSeen = 1000
    static let requestTimeout: TimeInterval = 30
    private static let url = URL(string: "https://subtruck.magnus.ms/api/v2/transaction/")

    private let token: String
    private let store: KeyValueStore
    private let queue: FileQueue
    private let identity: Identity
    private let device: DeviceInfoProvider
    private let evtruck: EvTruck
    private let sender: RetryingSender
    private var seen: [String]
    private var seenSet: Set<String>

    init(token: String, store: KeyValueStore, queue: FileQueue, http: HTTPClient, scheduler: Scheduler,
         identity: Identity, device: DeviceInfoProvider, evtruck: EvTruck) {
        self.token = token
        self.store = store
        self.queue = queue
        self.identity = identity
        self.device = device
        self.evtruck = evtruck
        let stored = store.get(Purchases.seenKey, as: [String].self) ?? []
        seen = stored
        seenSet = Set(stored)
        // `build` is set below; the sender only calls it later, so it can capture a weak self through a box.
        let box = SelfBox()
        sender = RetryingSender(queue: queue, http: http, scheduler: scheduler) { item in box.purchases?.request(for: item) }
        box.purchases = self
    }

    /// Sends transactions left in the queue by a previous run.
    func start() { sender.kick() }

    /// Core queue. Sends the queue now, also during a backoff; `completion` runs when the sender stops.
    func flush(completion: (() -> Void)? = nil) { sender.flush(completion: completion) }

    /// `timeMs`: when the purchase was reported (ms since 1970): the EvTruck events keep it, like `track`; the
    /// facade passes the time of the public call. `nil` is now.
    func track(_ p: MagnusPurchase, timeMs: Double? = nil) {
        guard !p.transactionId.isEmpty, !p.productId.isEmpty else {
            Log.warn("trackPurchase: empty transactionId or productId, ignored")
            return
        }
        let revenue = NSDecimalNumber(decimal: p.revenue).doubleValue
        guard revenue.isFinite else {
            Log.warn("trackPurchase: revenue is not a finite number, ignored")
            return
        }
        guard !seenSet.contains(p.transactionId) else {
            Log.debug("trackPurchase: transaction \(p.transactionId) already processed, ignored")
            return
        }
        let item: JSONValue = .object([
            "transaction": .object(["productId": .string(p.productId), "orderId": .string(p.transactionId)]),
            "revenue": .number(revenue),
            "currency": .string(p.currency),
            "is_subscription": .bool(p.isSubscription),
        ])
        // Enqueue first, mark seen after: a crash or a failed write must cost a duplicate at worst, never the purchase
        // (StoreKit re-delivers an unmarked transaction).
        guard queue.enqueue(item.jsonData()) else {
            Log.warn("trackPurchase: cannot queue transaction \(p.transactionId), will be processed when delivered again")
            return
        }
        markSeen(p.transactionId)

        evtruck.track("ecommerce_purchase", [
            "item_id": .string(p.productId),
            "item_name": .string(p.productId),
            "value": .number(revenue),
            "price": .number(revenue),
            "currency": .string(p.currency),
            "transaction_id": .string(p.transactionId),
            "is_promo_product": .bool(false),
        ], timeMs: timeMs)
        evtruck.track(p.isSubscription ? "subscription_success" : "in_app_success", [:], timeMs: timeMs)
        sender.kick()
    }

    private func markSeen(_ id: String) {
        seen.append(id)
        seenSet.insert(id)
        if seen.count > Purchases.maxSeen {
            let evicted = seen.prefix(seen.count - Purchases.maxSeen)
            seenSet.subtract(evicted)
            seen.removeFirst(evicted.count)
        }
        store.put(seen, Purchases.seenKey)
    }

    /// Body as in RN SubTruck `request()`: `uid` is JSON null and `adjust_uid` "" when unset (as in EvTruck's header);
    /// `firebase_instance_id` and `fcm_token` are always "" (no Firebase on iOS here); `appsflyer_uid` only when set.
    fileprivate func request(for item: QueuedItem) -> HTTPRequest? {
        guard let url = Purchases.url,
              case .object(let queued)? = JSONValue.parse(item.data),
              let transaction = queued["transaction"], case .object = transaction else { return nil }
        let props = device.props
        var body: [String: JSONValue] = [
            "token": .string(token),
            "app_version": .string(props["app_version"] ?? ""),
            "os_version": .string(props["os_version"] ?? ""),
            "sdk_version": .string(MagnusVersion.current),
            "idfm": .string(identity.idfm),
            "idfa": .string(device.idfa()),
            "idfv": .string(device.idfv()),
            "uid": identity.uid.map { .string($0) } ?? .null,
            "adjust_uid": .string(identity.adjustId ?? ""),
            "firebase_instance_id": .string(""),
            "fcm_token": .string(""),
            "transaction": transaction,
        ]
        if let appsFlyerId = identity.appsFlyerId { body["appsflyer_uid"] = .string(appsFlyerId) }
        return HTTPRequest(
            method: "POST",
            url: url,
            headers: ["Content-Type": "application/json", "Accept": "application/json"],
            body: JSONValue.object(body).jsonData(),
            timeout: Purchases.requestTimeout
        )
    }
}

private final class SelfBox {
    weak var purchases: Purchases?
}
