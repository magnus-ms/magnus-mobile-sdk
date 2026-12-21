package ms.magnus.sdk

import ms.magnus.sdk.core.JavaNull

/**
 * A purchase the app reports with `Magnus.trackPurchase`. Pass only purchases in the `PURCHASED` state.
 *
 * - [orderId]: the Google Play order id (`Purchase.getOrderId()`). It is the dedup key and the EvTruck
 *   `transaction_id`; when it is empty (not every purchase has one) [purchaseToken] takes its place.
 * - [productId]: required.
 * - [purchaseToken]: `Purchase.getPurchaseToken()`. Sensitive: it is sent to SubTruck, never logged.
 * - [revenue]: price paid in [currency]. Must be finite.
 * - [currency]: ISO 4217 code, e.g. "USD".
 * - [isSubscription]: `true` for subscriptions, `false` for one-time purchases.
 * - [countryCode], [originalJson]: optional. [originalJson] is `Purchase.getOriginalJson()`. Sensitive.
 *
 * Built with [Builder]. A `null` string from Java (e.g. `getOrderId()` of a purchase without an order id) is taken
 * as "": the getters never return null, and the usual rules apply (an empty [productId] is rejected, an empty
 * [orderId] falls back to [purchaseToken]).
 *
 * Not a data class on purpose: no generated `copy` or `componentN` in the public API.
 */
public class MagnusPurchase private constructor(
    orderId: String?,
    productId: String?,
    purchaseToken: String?,
    public val revenue: Double,
    currency: String?,
    public val isSubscription: Boolean,
    countryCode: String?,
    originalJson: String?,
) {
    public val orderId: String = JavaNull.string(orderId)
    public val productId: String = JavaNull.string(productId)
    public val purchaseToken: String = JavaNull.string(purchaseToken)
    public val currency: String = JavaNull.string(currency)
    public val countryCode: String = JavaNull.string(countryCode)
    public val originalJson: String = JavaNull.string(originalJson)

    /**
     * The only way to build a [MagnusPurchase]. The five required values (the purchase token included) go to the
     * constructor; the optional ones have setters. A `null` string (from Java, e.g. `Purchase.getOrderId()`) is taken
     * as "".
     */
    public class Builder(
        private val productId: String,
        private val revenue: Double,
        private val currency: String,
        private val isSubscription: Boolean,
        purchaseToken: String,
    ) {
        private val purchaseToken: String = JavaNull.string(purchaseToken)
        private var orderId: String = ""
        private var countryCode: String = ""
        private var originalJson: String = ""

        public fun orderId(value: String?): Builder {
            orderId = JavaNull.string(value)
            return this
        }

        public fun countryCode(value: String?): Builder {
            countryCode = JavaNull.string(value)
            return this
        }

        public fun originalJson(value: String?): Builder {
            originalJson = JavaNull.string(value)
            return this
        }

        public fun build(): MagnusPurchase =
            MagnusPurchase(
                orderId, productId, purchaseToken, revenue, currency, isSubscription, countryCode, originalJson,
            )
    }

    /** Leaves out [purchaseToken] and [originalJson]. */
    override fun toString(): String =
        "MagnusPurchase(orderId=$orderId, productId=$productId, revenue=$revenue, currency=$currency, " +
            "isSubscription=$isSubscription, countryCode=$countryCode)"
}
