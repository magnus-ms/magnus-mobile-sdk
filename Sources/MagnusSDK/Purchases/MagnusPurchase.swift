import Foundation
#if canImport(StoreKit)
import StoreKit
#endif

/// A purchase the app reports with `Magnus.trackPurchase`.
public struct MagnusPurchase: Sendable {
    /// Unique transaction id (StoreKit 2 `Transaction.id`); duplicates are ignored.
    public var transactionId: String
    public var productId: String
    /// Price paid, in `currency`. Must be finite.
    public var revenue: Decimal
    /// ISO 4217 code, e.g. "USD".
    public var currency: String
    /// `true` for auto-renewable subscriptions, `false` for one-time purchases.
    public var isSubscription: Bool

    public init(transactionId: String, productId: String, revenue: Decimal, currency: String, isSubscription: Bool) {
        self.transactionId = transactionId
        self.productId = productId
        self.revenue = revenue
        self.currency = currency
        self.isSubscription = isSubscription
    }
}

extension MagnusPurchase {
    /// The StoreKit 2 mapping, from the fields `init(transaction:product:)` reads (testable without StoreKit).
    /// `nil` for a revoked transaction (`revocationDate` set: refunded or revoked by Apple), which is not revenue.
    init?(storeKitTransactionId id: UInt64, productId: String, revocationDate: Date?, price: Decimal,
          currencyCode: String, isAutoRenewable: Bool) {
        guard revocationDate == nil else { return nil }
        self.init(transactionId: String(id), productId: productId, revenue: price, currency: currencyCode,
                  isSubscription: isAutoRenewable)
    }
}

#if canImport(StoreKit)
@available(iOS 15, macOS 12, *)
extension MagnusPurchase {
    /// From a verified StoreKit 2 transaction and its product. `nil` when the transaction was revoked
    /// (`revocationDate` set: refunded, or revoked by Apple): it is not a purchase to report.
    public init?(transaction: Transaction, product: Product) {
        self.init(
            storeKitTransactionId: transaction.id,
            productId: transaction.productID,
            revocationDate: transaction.revocationDate,
            price: product.price,
            currencyCode: product.priceFormatStyle.currencyCode,
            isAutoRenewable: product.type == .autoRenewable
        )
    }
}
#endif
