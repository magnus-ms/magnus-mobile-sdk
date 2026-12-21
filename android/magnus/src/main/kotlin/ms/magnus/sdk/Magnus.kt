package ms.magnus.sdk

import android.content.Context
import ms.magnus.sdk.core.Core
import ms.magnus.sdk.core.Environment
import ms.magnus.sdk.core.JavaNull
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.Log

/** Receives the config once it is ready (see [Magnus.config]). Called on the main thread. */
public fun interface ConfigCallback {
    public fun onConfig(config: MagnusConfig, meta: ConfigMeta)
}

/** Receives the `idfm` and the session once they are known (see [Magnus.ready]). Called on the main thread. */
public fun interface ReadyCallback {
    public fun onReady(info: ReadyInfo)
}

/**
 * The Magnus SDK: EvTruck analytics, Mutator remote config and A/B experiments, purchases.
 *
 * Every call is thread-safe and can be made from any thread; callbacks arrive on the main thread. Nothing throws:
 * an invalid argument (a `null` from Java included) is logged as a warning and the call does nothing.
 *
 * Calls made before [start] are kept in memory and run, in order, once the SDK has started: before `start` the SDK
 * sends nothing and writes nothing to disk, so it can wait for the user's consent.
 *
 * The SDK runs only in the app's main process. In any other process (`android:process`) it touches neither the disk
 * nor the network: [config] gives the defaults, [ready] is never called and [obfuscatedAccountId] stays `null`.
 */
public object Magnus {
    private val coreLock = Any()
    private var current = Core()

    internal val core: Core get() = synchronized(coreLock) { current }

    /**
     * Starts the SDK. Call it in `Application.onCreate`, or later, after the user's consent. A second call is
     * ignored with a warning. Only the application context is kept.
     *
     * An empty token (after trimming whitespace) puts the SDK in quiet mode: no requests; [config] gives the defaults
     * with source `DEFAULTS` and [ready] gives the `idfm` with `sessionNumber` 0; other calls are ignored. Android
     * 5.0 to 7.0 (API 21 to 24) always runs in quiet mode: it does not trust the certificates of the Magnus endpoints.
     *
     * The work happens off the calling thread. The SDK first checks that its files can be used: the user has
     * unlocked the device since it booted, or a small file written into the SDK's storage reads back (a
     * `directBootAware` app can run before the first unlock). Until then it re-checks at every Activity start and
     * at the unlock, and keeps the calls in memory. The `remoteConfig` defaults are read during this call.
     */
    @JvmStatic
    @JvmOverloads
    public fun start(context: Context, token: String, options: MagnusOptions = MagnusOptions.Builder().build()) {
        guard("start") {
            // Each null (from Java) ignores the call; a later valid `start` still starts the SDK.
            if (JavaNull.isNull(context)) {
                Log.warn("start: no context, this call is ignored")
                return
            }
            if (JavaNull.isNull(token)) {
                Log.warn("start: no token, this call is ignored")
                return
            }
            if (JavaNull.isNull(options)) {
                Log.warn("start: no options, this call is ignored")
                return
            }
            val app = context.applicationContext ?: context
            core.start(app, token, options, Environment.system(app))
        }
    }

    /**
     * Tracks an event. [params] must be JSON values: `String`, finite numbers, `Boolean`, `null`, lists and maps (with
     * `String` keys) of them. Other values (e.g. `Date`) or an event over 32 KB of JSON: warning, event dropped. The
     * event keeps the time of this call.
     */
    @JvmStatic
    @JvmOverloads
    public fun track(event: String, params: Map<String, Any?>? = null) {
        guard("track") {
            if (absent(event)) {
                Log.warn("track: no event name, event dropped")
                return
            }
            var converted: Map<String, JsonValue> = emptyMap()
            if (params != null) {
                val obj = JsonValue.fromAny(params) as? JsonValue.Obj
                if (obj == null) {
                    Log.warn(
                        "track: event \"$event\" dropped: params must be JSON values (String, finite number, " +
                            "Boolean, null, lists and maps of them)",
                    )
                    return
                }
                converted = obj.value
            }
            core.track(event, converted)
        }
    }

    /**
     * Sets a user property. A `String` as is, a finite number or a `Boolean` as its string, `null` as "". Other
     * values, or over 32 KB: warning, ignored.
     */
    @JvmStatic
    public fun set(name: String, value: Any?) {
        guard("set") {
            if (absent(name)) {
                Log.warn("set: no user property name, ignored")
                return
            }
            val converted = JsonValue.fromAny(value)
            if (converted == null) {
                Log.warn(
                    "set: user property \"$name\" ignored: the value must be a String, a finite number, a Boolean " +
                        "or null",
                )
                return
            }
            core.set(name, converted)
        }
    }

    /** The app's user id, sent as `uid` to EvTruck, Mutator and SubTruck. Stored. `null` or "" clears it. */
    @JvmStatic
    public fun setUID(uid: String?) {
        guard("setUID") { core.setUID(uid) }
    }

    /** The device's Adjust id (`Adjust.getAdid()`), sent as `adjust_uid`. Stored. Ends the wait set by `mmpIdTimeoutMs`. */
    @JvmStatic
    public fun setAdjustId(id: String) {
        guard("setAdjustId") {
            if (emptyId(id)) {
                Log.warn("setAdjustId: empty id ignored")
                return
            }
            core.setAdjustId(id)
        }
    }

    /**
     * The device's AppsFlyer id (`AppsFlyerLib.getAppsFlyerUID(context)`), sent as `appsflyer_uid`. Stored. Ends the
     * wait set by `mmpIdTimeoutMs`.
     */
    @JvmStatic
    public fun setAppsFlyerId(id: String) {
        guard("setAppsFlyerId") {
            if (emptyId(id)) {
                Log.warn("setAppsFlyerId: empty id ignored")
                return
            }
            core.setAppsFlyerId(id)
        }
    }

    /**
     * The install's attribution, used for the stratification of experiments. Stored; not sent to EvTruck. Both
     * `null` (or empty) means organic. Ends the wait set by `attributionTimeoutMs`.
     */
    @JvmStatic
    public fun setAttribution(source: String?, campaignId: String?) {
        guard("setAttribution") { core.setAttribution(source, campaignId) }
    }

    /**
     * Called once, on the main thread, when the config is ready: at the start of the first session (the first time
     * an Activity of the app is started), or at once (asynchronously) if it is ready already.
     */
    @JvmStatic
    public fun config(callback: ConfigCallback) {
        guard("config") {
            if (absent(callback)) {
                Log.warn("config: no callback, ignored")
                return
            }
            core.onConfig(callback)
        }
    }

    /**
     * Called once, on the main thread, when the `idfm` and the session are known: at the first foreground of the
     * process, or at once (asynchronously) if that has happened already.
     */
    @JvmStatic
    public fun ready(callback: ReadyCallback) {
        guard("ready") {
            if (absent(callback)) {
                Log.warn("ready: no callback, ignored")
                return
            }
            core.onReady(callback)
        }
    }

    /**
     * Reports a purchase: the transaction goes to SubTruck (revenue in experiments) and `ecommerce_purchase` plus
     * `subscription_success` / `in_app_success` go to EvTruck, with the time of this call. A repeated transaction is
     * ignored. Report only purchases in the `PURCHASED` state.
     */
    @JvmStatic
    public fun trackPurchase(purchase: MagnusPurchase) {
        guard("trackPurchase") {
            if (absent(purchase)) {
                Log.warn("trackPurchase: no purchase, ignored")
                return
            }
            core.trackPurchase(purchase)
        }
    }

    /**
     * The `idfm`, for `BillingFlowParams.Builder.setObfuscatedAccountId`, so Google Play notifications link to this
     * device.
     *
     * `null` until the SDK has read its storage: before [start], shortly after it (the read happens off the calling
     * thread), while the storage cannot be used yet (see [start]), and in a secondary process. Read it when making
     * the purchase, not at launch; after [ready] it is always set. It stays `null` for the
     * whole launch when the stored `idfm` cannot be read (Magnus stays off; the next launch tries again).
     */
    @JvmStatic
    public val obfuscatedAccountId: String?
        get() = try {
            core.obfuscatedAccountId
        } catch (e: Exception) {
            Log.warn("obfuscatedAccountId failed: $e")
            null
        }

    /** Sends the queued events and user properties now. */
    @JvmStatic
    public fun flush() {
        guard("flush") { core.flush() }
    }

    // region Tests

    /** `start` with fakes instead of the system (storage directory, HTTP, scheduler, lifecycle, device, gate, ...). */
    internal fun _startForTesting(context: Context, token: String, options: MagnusOptions, environment: Environment) {
        core.start(context, token, options, environment)
    }

    /** A fresh SDK instance, as in a new process. Waits for the old instance's core thread, then stops it. */
    internal fun _resetForTesting() {
        val old = synchronized(coreLock) {
            val o = current
            current = Core()
            o
        }
        old.shutdownForTesting()
        Log.debugEnabled = false
    }

    // endregion

    /** Every public call: an exception is a warning, never the app's problem. */
    private inline fun guard(what: String, body: () -> Unit) {
        try {
            body()
        } catch (e: Exception) {
            Log.warn("$what failed: $e")
        }
    }

    /** A `null` from Java (or from a Kotlin platform type) where a value is declared non-null. */
    private fun absent(value: Any?): Boolean = JavaNull.isNull(value)

    private fun emptyId(id: String?): Boolean = JavaNull.string(id).isEmpty()
}
