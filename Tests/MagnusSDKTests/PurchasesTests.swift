import XCTest
@testable import MagnusSDK

final class PurchasesTests: XCTestCase {
    private func sub(_ id: String = "2000001") -> MagnusPurchase {
        MagnusPurchase(transactionId: id, productId: "pro.month", revenue: 9.99, currency: "USD", isSubscription: true)
    }

    private func subTruckRequests(_ h: Harness) -> [HTTPRequest] {
        h.http.requests.filter { $0.url.host == "subtruck.magnus.ms" }
    }

    /// A revoked (refunded) StoreKit 2 transaction is not a purchase. `MagnusPurchase(transaction:product:)`
    /// goes through this init (StoreKit itself does not exist on Linux).
    func testRevokedStoreKitTransactionIsNotAPurchase() {
        XCTAssertNil(MagnusPurchase(storeKitTransactionId: 7, productId: "pro.month",
                                    revocationDate: Date(timeIntervalSince1970: 1_700_000_000), price: 9.99,
                                    currencyCode: "USD", isAutoRenewable: true))
        let p = MagnusPurchase(storeKitTransactionId: 7, productId: "pro.month", revocationDate: nil, price: 9.99,
                               currencyCode: "USD", isAutoRenewable: true)
        XCTAssertEqual(p?.transactionId, "7")
        XCTAssertEqual(p?.productId, "pro.month")
        XCTAssertEqual(p?.revenue, 9.99)
        XCTAssertEqual(p?.currency, "USD")
        XCTAssertEqual(p?.isSubscription, true)
        XCTAssertEqual(MagnusPurchase(storeKitTransactionId: 8, productId: "coins", revocationDate: nil, price: 1,
                                      currencyCode: "EUR", isAutoRenewable: false)?.isSubscription, false)
    }

    /// The EvTruck events keep the time of the public call, like `track`.
    func testEvTruckEventsKeepTheGivenTime() {
        let h = harness()
        h.purchases.track(sub(), timeMs: 1_234_567.8)
        let times = h.queuedItems.filter { $0["kind"] == .string("event") }.map { $0["event_time_ms"] }
        XCTAssertEqual(times, [.number(1_234_567), .number(1_234_567)])
    }

    func testSubTruckBody() throws {
        let h = harness()
        h.identity.uid = "user-1"
        h.identity.adjustId = "adj-1"
        h.purchases.track(sub())
        let r = try XCTUnwrap(h.http.requests.last)
        XCTAssertEqual(r.method, "POST")
        XCTAssertEqual(r.url.absoluteString, "https://subtruck.magnus.ms/api/v2/transaction/")
        XCTAssertNil(r.headers["Authorization"])
        XCTAssertEqual(r.headers["Content-Type"], "application/json")
        let b = try XCTUnwrap(r.body.flatMap(JSONValue.parse))
        XCTAssertEqual(b["token"], .string("TOKEN"))
        XCTAssertEqual(b["transaction"], .object(["productId": .string("pro.month"), "orderId": .string("2000001")]))
        XCTAssertEqual(b["firebase_instance_id"], .string(""))
        XCTAssertEqual(b["fcm_token"], .string(""))
        XCTAssertEqual(b["idfm"], .string(h.identity.idfm))
        XCTAssertEqual(b["idfv"], .string("IDFV"))
        XCTAssertEqual(b["idfa"], .string(""))
        XCTAssertEqual(b["uid"], .string("user-1"))
        XCTAssertEqual(b["adjust_uid"], .string("adj-1"))
        XCTAssertEqual(b["app_version"], .string("1.2.3"))
        XCTAssertEqual(b["os_version"], .string("17.4"))
        XCTAssertEqual(b["sdk_version"], .string(MagnusVersion.current))
        XCTAssertNil(b["appsflyer_uid"])
        guard case .object(let keys)? = Optional(b) else { return XCTFail("not an object") }
        XCTAssertEqual(Set(keys.keys), ["token", "app_version", "os_version", "sdk_version", "idfm", "idfa", "idfv",
                                        "uid", "adjust_uid", "firebase_instance_id", "fcm_token", "transaction"])
    }

    func testUnsetIdsAndAppsFlyer() throws {
        let h = harness()
        h.purchases.track(sub())
        let b = try XCTUnwrap(h.http.requests.last?.body.flatMap(JSONValue.parse))
        XCTAssertEqual(b["uid"], .null)
        XCTAssertEqual(b["adjust_uid"], .string(""))
        XCTAssertNil(b["appsflyer_uid"])
        h.http.respondAll(http200)
        h.identity.appsFlyerId = "af-1"
        h.purchases.track(sub("2000002"))
        let b2 = try XCTUnwrap(h.http.requests.last?.body.flatMap(JSONValue.parse))
        XCTAssertEqual(b2["appsflyer_uid"], .string("af-1"))
    }

    func testHeaderIdsReadAtSendTime() throws {
        let h = harness()
        h.purchases.track(sub())
        h.http.respond(0, .failure(.status(500)))
        h.identity.uid = "late"
        h.sched.advance(8)
        let b = try XCTUnwrap(h.http.requests.last?.body.flatMap(JSONValue.parse))
        XCTAssertEqual(b["uid"], .string("late"))
    }

    func testEvTruckEvents() {
        let h = harness()
        h.purchases.track(sub())
        let events = h.queuedEvents
        XCTAssertEqual(events.map { $0.name }, ["ecommerce_purchase", "subscription_success"])
        XCTAssertEqual(events[0].params, [
            "item_id": .string("pro.month"), "item_name": .string("pro.month"),
            "value": .number(9.99), "price": .number(9.99), "currency": .string("USD"),
            "transaction_id": .string("2000001"), "is_promo_product": .bool(false),
        ])
        XCTAssertEqual(events[1].params, [:])

        let h2 = harness()
        h2.purchases.track(MagnusPurchase(transactionId: "9", productId: "coins", revenue: 1, currency: "EUR", isSubscription: false))
        XCTAssertEqual(h2.queuedEvents.map { $0.name }, ["ecommerce_purchase", "in_app_success"])
    }

    func testDuplicateTransactionIgnoredAcrossRestart() {
        let h = harness()
        h.purchases.track(sub())
        h.purchases.track(sub())
        XCTAssertEqual(subTruckRequests(h).count, 1)
        XCTAssertEqual(h.queuedEvents.count, 2)
        h.http.respondAll(http200)

        let again = h.makePurchases()
        again.track(sub())
        XCTAssertEqual(subTruckRequests(h).count, 1)
        XCTAssertEqual(h.queuedEvents.count, 2)
        XCTAssertEqual(FileQueue(directory: h.purchaseQueueDir, cap: 10_000).count, 0)

        again.track(sub("2000002"))
        XCTAssertEqual(subTruckRequests(h).count, 2)
        XCTAssertEqual(h.queuedEvents.count, 4)
    }

    func testSeenKeepsLastThousand() {
        let h = harness()
        for i in 0..<1001 {
            h.purchases.track(MagnusPurchase(transactionId: "t\(i)", productId: "p", revenue: 1, currency: "USD", isSubscription: false))
        }
        let seen = h.store.get("purchases/seen", as: [String].self)
        XCTAssertEqual(seen?.count, 1000)
        XCTAssertFalse(seen?.contains("t0") ?? true)
        XCTAssertTrue(seen?.contains("t1000") ?? false)
    }

    func testRetriedUntilAccepted() {
        let h = harness()
        h.purchases.track(sub())
        XCTAssertEqual(subTruckRequests(h).count, 1)
        h.http.respond(0, .failure(.status(500)))
        h.sched.advance(7)
        XCTAssertEqual(subTruckRequests(h).count, 1)
        h.sched.advance(1)
        XCTAssertEqual(subTruckRequests(h).count, 2)
        h.http.respond(1, .failure(.transport("offline")))
        h.sched.advance(16)
        XCTAssertEqual(subTruckRequests(h).count, 3)
        h.http.respond(2, http200)
        XCTAssertEqual(FileQueue(directory: h.purchaseQueueDir, cap: 10_000).count, 0)
    }

    func testFlushSendsDuringBackoffAndCompletesOnAnswer() {
        let h = harness()
        h.purchases.track(sub())
        h.http.respond(0, .failure(.status(500)))
        XCTAssertEqual(subTruckRequests(h).count, 1)
        var completed = 0
        h.purchases.flush { completed += 1 }
        XCTAssertEqual(subTruckRequests(h).count, 2, "sent at once, not at the retry")
        XCTAssertEqual(completed, 0)
        h.http.respond(1, http200)
        XCTAssertEqual(completed, 1)
        XCTAssertEqual(FileQueue(directory: h.purchaseQueueDir, cap: 10_000).count, 0)
    }

    func testPermanentRejectionRemoved() {
        let h = harness()
        h.purchases.track(sub())
        h.http.respond(0, .failure(.status(400)))
        XCTAssertEqual(FileQueue(directory: h.purchaseQueueDir, cap: 10_000).count, 0)
        h.sched.advance(60)
        XCTAssertEqual(subTruckRequests(h).count, 1)
    }

    func testStartSendsLeftoversFromPreviousRun() {
        let h = harness()
        h.purchases.track(sub()) // never answered: the process is "killed"
        XCTAssertEqual(subTruckRequests(h).count, 1)
        let next = h.makePurchases()
        next.start()
        XCTAssertEqual(subTruckRequests(h).count, 2)
        let b = h.http.requests.last?.body.flatMap(JSONValue.parse)
        XCTAssertEqual(b?["transaction"], .object(["productId": .string("pro.month"), "orderId": .string("2000001")]))
    }

    func testInvalidPurchasesIgnored() {
        let h = harness()
        h.purchases.track(MagnusPurchase(transactionId: "", productId: "p", revenue: 1, currency: "USD", isSubscription: true))
        h.purchases.track(MagnusPurchase(transactionId: "1", productId: "", revenue: 1, currency: "USD", isSubscription: true))
        h.purchases.track(MagnusPurchase(transactionId: "2", productId: "p", revenue: Decimal.nan, currency: "USD", isSubscription: true))
        XCTAssertTrue(h.http.requests.isEmpty)
        XCTAssertTrue(h.queuedEvents.isEmpty)
        // A rejected purchase is not marked as seen: a corrected retry goes through.
        h.purchases.track(MagnusPurchase(transactionId: "2", productId: "p", revenue: 1, currency: "USD", isSubscription: true))
        XCTAssertEqual(subTruckRequests(h).count, 1)
    }

    func testFailedEnqueueDoesNotMarkSeenOrLogEvents() throws {
        let h = harness()
        try? FileManager.default.removeItem(at: h.purchaseQueueDir)
        XCTAssertTrue(FileManager.default.createFile(atPath: h.purchaseQueueDir.path, contents: Data("x".utf8)))
        h.purchases.track(sub())
        XCTAssertTrue(subTruckRequests(h).isEmpty)
        XCTAssertTrue(h.queuedEvents.isEmpty)
        XCTAssertNil(h.store.get(Purchases.seenKey, as: [String].self))

        // The queue works again; the same transaction delivered later is processed.
        try FileManager.default.removeItem(at: h.purchaseQueueDir)
        h.makePurchases().track(sub())
        XCTAssertEqual(subTruckRequests(h).count, 1)
        XCTAssertEqual(h.queuedEvents.count, 2)
        XCTAssertEqual(h.store.get(Purchases.seenKey, as: [String].self), ["2000001"])
    }

    func testItemIsQueuedBeforeIdIsMarkedSeen() {
        final class Spy: KeyValueStore {
            let inner: KeyValueStore
            var queueCountAtSeenWrite: Int?
            var dir: URL?
            init(_ inner: KeyValueStore) { self.inner = inner }
            func data(_ key: String) -> Data? { inner.data(key) }
            func set(_ data: Data?, _ key: String) {
                if key == Purchases.seenKey, let dir = dir { queueCountAtSeenWrite = FileQueue(directory: dir, cap: 10_000).count }
                inner.set(data, key)
            }
        }
        let h = harness()
        let spy = Spy(h.store)
        spy.dir = h.purchaseQueueDir
        let p = Purchases(token: "TOKEN", store: spy, queue: FileQueue(directory: h.purchaseQueueDir, cap: 10_000), http: h.http,
                          scheduler: h.sched, identity: h.identity, device: h.device, evtruck: h.ev)
        p.track(sub())
        XCTAssertEqual(spy.queueCountAtSeenWrite, 1)
    }
}
