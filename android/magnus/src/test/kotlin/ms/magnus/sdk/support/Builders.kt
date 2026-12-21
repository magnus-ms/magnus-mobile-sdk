package ms.magnus.sdk.support

import ms.magnus.sdk.MagnusOptions
import ms.magnus.sdk.MagnusPurchase
import ms.magnus.sdk.RemoteConfigOptions

/** Kotlin tests build the input types through their builders, like every other caller. */
internal fun testOptions(
    remoteConfig: RemoteConfigOptions? = null,
    attributionTimeoutMs: Long? = null,
    mmpIdTimeoutMs: Long? = null,
    appVersion: String? = null,
    debug: Boolean? = null,
): MagnusOptions {
    // A setter is called only for a value that was given: the rest keeps the SDK's own default.
    val b = MagnusOptions.Builder()
    if (remoteConfig != null) b.remoteConfig(remoteConfig)
    if (attributionTimeoutMs != null) b.attributionTimeoutMs(attributionTimeoutMs)
    if (mmpIdTimeoutMs != null) b.mmpIdTimeoutMs(mmpIdTimeoutMs)
    if (appVersion != null) b.appVersion(appVersion)
    if (debug != null) b.debug(debug)
    return b.build()
}

internal fun testRemoteConfig(
    defaults: Map<String, Any?>,
    timeoutMs: Long? = null,
    ttlMs: Long? = null,
): RemoteConfigOptions {
    val b = RemoteConfigOptions.Builder(defaults)
    if (timeoutMs != null) b.timeoutMs(timeoutMs)
    if (ttlMs != null) b.ttlMs(ttlMs)
    return b.build()
}

internal fun testPurchase(
    orderId: String,
    productId: String,
    purchaseToken: String,
    revenue: Double,
    currency: String,
    isSubscription: Boolean,
    countryCode: String = "",
    originalJson: String = "",
): MagnusPurchase = MagnusPurchase.Builder(productId, revenue, currency, isSubscription, purchaseToken)
    .orderId(orderId)
    .countryCode(countryCode)
    .originalJson(originalJson)
    .build()
