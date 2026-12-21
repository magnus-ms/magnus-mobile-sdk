package ms.magnus.sdk.purchases

import ms.magnus.sdk.MagnusPurchase
import ms.magnus.sdk.core.DeviceInfoProvider
import ms.magnus.sdk.core.FileQueue
import ms.magnus.sdk.core.HttpClient
import ms.magnus.sdk.core.HttpRequest
import ms.magnus.sdk.core.Identity
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.KeyValueStore
import ms.magnus.sdk.core.Log
import ms.magnus.sdk.core.MagnusVersion
import ms.magnus.sdk.core.QueuedItem
import ms.magnus.sdk.core.RetryingSender
import ms.magnus.sdk.core.Scheduler
import ms.magnus.sdk.core.getJson
import ms.magnus.sdk.core.putJson
import ms.magnus.sdk.evtruck.EvTruck
import ms.magnus.sdk.mutator.MutatorApi

/**
 * Purchases: the transaction goes to SubTruck (so experiment revenue links to this user's `idfm` on the backend) and
 * `ecommerce_purchase` + `subscription_success` / `in_app_success` go to EvTruck.
 *
 * Delivery to SubTruck is durable (own [FileQueue], [RetryingSender]): a lost purchase is lost revenue.
 * A transaction key (`orderId`, else `purchaseToken`) is remembered (last 1000, key `purchases/seen`)
 * from the moment the purchase is queued; a repeat is ignored entirely.
 *
 * Queue item (JSON, sorted keys): `{"transaction": <RN Transaction>, "revenue", "currency", "is_subscription"}`,
 * where the transaction is `{orderId, productId, purchaseToken, revenue, currency, countryCode, isOneTimePayment,
 * transactionReceipt, product: {productId, priceValue, currency, isSubscription}}`.
 * The body header (ids, versions) is built at send time. Not thread-safe: core thread only.
 */
internal class Purchases(
    private val token: String,
    private val store: KeyValueStore,
    private val queue: FileQueue,
    http: HttpClient,
    scheduler: Scheduler,
    private val identity: Identity,
    private val device: DeviceInfoProvider,
    private val evtruck: EvTruck,
) {
    private val seen = ArrayList<String>()
    private val seenSet = HashSet<String>()
    private val sender: RetryingSender = RetryingSender(queue, http, scheduler) { item -> request(item) }

    init {
        val stored = (store.getJson(SEEN_KEY) as? JsonValue.Arr)?.value ?: emptyList()
        for (v in stored) {
            val s = (v as? JsonValue.Str)?.value ?: continue
            seen.add(s)
            seenSet.add(s)
        }
    }

    /** Sends transactions left in the queue by a previous run. */
    fun start() {
        try {
            sender.kick()
        } catch (e: Exception) {
            Log.warn("purchases: start failed: $e")
        }
    }

    /**
     * [timeMs]: when the purchase was reported (ms since 1970): the EvTruck events keep it, like `track`; the
     * facade passes the time of the public call. `null` is now.
     */
    fun track(p: MagnusPurchase, timeMs: Double? = null) {
        try {
            trackInternal(p, timeMs)
        } catch (e: Exception) {
            Log.warn("trackPurchase: failed: $e")
        }
    }

    private fun trackInternal(p: MagnusPurchase, timeMs: Double?) {
        if (p.productId.isEmpty()) {
            Log.warn("trackPurchase: empty productId, ignored")
            return
        }
        // The key is a purchase token when there is no order id: never put it in a log line.
        val key = if (p.orderId.isNotEmpty()) p.orderId else p.purchaseToken
        if (key.isEmpty()) {
            Log.warn("trackPurchase: empty orderId and purchaseToken, ignored")
            return
        }
        val revenue = p.revenue
        if (revenue.isNaN() || revenue.isInfinite()) {
            Log.warn("trackPurchase: revenue is not a finite number, ignored")
            return
        }
        if (key in seenSet) {
            Log.debug("trackPurchase: transaction already processed, ignored")
            return
        }
        val transaction = JsonValue.Obj(
            linkedMapOf(
                "orderId" to JsonValue.Str(p.orderId),
                "productId" to JsonValue.Str(p.productId),
                "purchaseToken" to JsonValue.Str(p.purchaseToken),
                "revenue" to JsonValue.Number(revenue),
                "currency" to JsonValue.Str(p.currency),
                "countryCode" to JsonValue.Str(p.countryCode),
                "isOneTimePayment" to JsonValue.Bool(!p.isSubscription),
                "transactionReceipt" to JsonValue.Str(p.originalJson),
                "product" to JsonValue.Obj(
                    linkedMapOf(
                        "productId" to JsonValue.Str(p.productId),
                        "priceValue" to JsonValue.Number(revenue),
                        "currency" to JsonValue.Str(p.currency),
                        "isSubscription" to JsonValue.Bool(p.isSubscription),
                    ),
                ),
            ),
        )
        val item = JsonValue.Obj(
            linkedMapOf(
                "transaction" to transaction,
                "revenue" to JsonValue.Number(revenue),
                "currency" to JsonValue.Str(p.currency),
                "is_subscription" to JsonValue.Bool(p.isSubscription),
            ),
        )
        // Enqueue first, mark seen after: a crash or a failed write must cost a duplicate at worst, never the
        // purchase (the app delivers an unmarked one again).
        if (!queue.enqueue(item.toJson(sortedKeys = true).toByteArray(Charsets.UTF_8))) {
            Log.warn("trackPurchase: cannot queue the transaction, will be processed when delivered again")
            return
        }
        // The transaction is queued: from here on each side effect is independent, so a failing store or EvTruck
        // cannot skip the events or the immediate send.
        guarded("cannot remember the transaction") { markSeen(key) }
        guarded("ecommerce_purchase not tracked") {
            evtruck.track(
                "ecommerce_purchase",
                linkedMapOf(
                    "item_id" to JsonValue.Str(p.productId),
                    "item_name" to JsonValue.Str(p.productId),
                    "value" to JsonValue.Number(revenue),
                    "price" to JsonValue.Number(revenue),
                    "currency" to JsonValue.Str(p.currency),
                    "transaction_id" to JsonValue.Str(key),
                    "is_promo_product" to JsonValue.Bool(false),
                ),
                timeMs,
            )
        }
        val outcome = if (p.isSubscription) "subscription_success" else "in_app_success"
        guarded("$outcome not tracked") { evtruck.track(outcome, emptyMap(), timeMs) }
        sender.kick()
    }

    private inline fun guarded(what: String, body: () -> Unit) {
        try {
            body()
        } catch (e: Exception) {
            Log.warn("trackPurchase: $what: $e")
        }
    }

    private fun markSeen(id: String) {
        seen.add(id)
        seenSet.add(id)
        if (seen.size > MAX_SEEN) {
            val evicted = seen.subList(0, seen.size - MAX_SEEN)
            seenSet.removeAll(evicted.toSet())
            evicted.clear()
        }
        store.putJson(JsonValue.Arr(seen.map { JsonValue.Str(it) }), SEEN_KEY)
    }

    /**
     * Body as in RN SubTruck `request()`: `uid` is JSON null and `adjust_uid` "" when unset (as in EvTruck's header);
     * `firebase_instance_id` and `fcm_token` are always "" (no Firebase here); `appsflyer_uid` only when set.
     */
    private fun request(item: QueuedItem): HttpRequest? {
        val url = MutatorApi.validUrl(URL) ?: return null
        val queued = JsonValue.parse(String(item.data, Charsets.UTF_8)) as? JsonValue.Obj ?: return null
        val transaction = queued.value["transaction"] as? JsonValue.Obj ?: return null
        val props = device.props
        val body = LinkedHashMap<String, JsonValue>()
        body["token"] = JsonValue.Str(token)
        body["app_version"] = JsonValue.Str(props["app_version"] ?: "")
        body["os_version"] = JsonValue.Str(props["os_version"] ?: "")
        body["sdk_version"] = JsonValue.Str(MagnusVersion.CURRENT)
        body["idfm"] = JsonValue.Str(identity.idfm)
        body["idfa"] = JsonValue.Str(device.idfa())
        body["idfv"] = JsonValue.Str(device.idfv())
        body["uid"] = identity.uid?.let { JsonValue.Str(it) } ?: JsonValue.Null
        body["adjust_uid"] = JsonValue.Str(identity.adjustId ?: "")
        body["firebase_instance_id"] = JsonValue.Str("")
        body["fcm_token"] = JsonValue.Str("")
        body["transaction"] = transaction
        identity.appsFlyerId?.let { body["appsflyer_uid"] = JsonValue.Str(it) }
        return HttpRequest(
            method = "POST",
            url = url,
            headers = linkedMapOf("Content-Type" to "application/json", "Accept" to "application/json"),
            body = JsonValue.Obj(body).toJson(sortedKeys = true).toByteArray(Charsets.UTF_8),
            timeoutMs = REQUEST_TIMEOUT_MS,
        )
    }

    companion object {
        const val SEEN_KEY = "purchases/seen"
        const val MAX_SEEN = 1000
        const val REQUEST_TIMEOUT_MS = 30_000
        private const val URL = "https://subtruck.magnus.ms/api/v2/transaction/"
    }
}
