# Magnus SDK for iOS and Android

Analytics events (EvTruck), remote config and A/B experiments (Mutator) and purchase tracking (SubTruck) for iOS and
Android apps. The behaviour matches the Magnus React Native SDK, and both platforms share one version number.

- [iOS](#ios): Swift Package, `Sources/MagnusSDK`, example in `examples/ios`.
- [Android](#android): Kotlin library, `android/magnus`, example in `examples/android`.

## iOS

- Requirements: iOS 13+, Swift tools 5.9 (Xcode 15 or newer). No third-party dependencies.
- System frameworks: Foundation, UIKit, AdSupport, AppTrackingTransparency, StoreKit.

### Installation

Swift Package Manager. In Xcode: File > Add Package Dependencies, then enter
`https://github.com/magnus-ms/magnus-mobile-sdk`. Or in `Package.swift`:

```swift
dependencies: [
    .package(url: "https://github.com/magnus-ms/magnus-mobile-sdk.git", from: "0.1.0")
],
targets: [
    .target(name: "App", dependencies: [.product(name: "MagnusSDK", package: "magnus-mobile-sdk")])
]
```

```swift
import MagnusSDK
```

A runnable SwiftUI app is in `examples/ios` (generate its project with XcodeGen: `cd examples/ios && xcodegen`). The
example is written in the Swift 6 language mode, so it needs Xcode 16 or newer; the SDK itself needs only what is
listed above.

### Start

```swift
Magnus.start(
    token: "YOUR_TOKEN",
    options: MagnusOptions(
        remoteConfig: RemoteConfigOptions(defaults: ["title": "Hello", "limit": 3]),
        attributionTimeout: 0,
        mmpIdTimeout: 8,
        debug: false
    )
)
```

Call it at launch (`application(_:didFinishLaunchingWithOptions:)` or the SwiftUI `App.init`), or later, after the
user's consent. A second call is ignored with a warning. The work happens off the calling thread.

| Option | Default | Meaning |
|---|---|---|
| `remoteConfig` | `nil` | `RemoteConfigOptions(defaults:, timeout: 3, ttl: 3600)`, seconds. Without it Mutator does not run: `config` gives an empty config with source `.defaults`. |
| `attributionTimeout` | `0` | Seconds the first config request waits for `setAttribution`, while no attribution was ever stored. `0`: no wait. |
| `mmpIdTimeout` | `0` | Seconds the first EvTruck send waits for `setAdjustId` / `setAppsFlyerId`, while neither id is stored. `0`: no wait. `8` is advised for apps with an MMP SDK, as in the React Native SDK. |
| `appVersion` | `CFBundleShortVersionString` | The app version sent with requests. |
| `debug` | `false` | Debug messages in the unified log (subsystem `ms.magnus.sdk`). Warnings are always logged. |

The whole API is thread-safe and can be called from any thread. Nothing throws: an invalid argument is logged as a
warning and the call does nothing.

Swift 6: `MagnusConfig`, `ConfigMeta`, `AppliedExperiment`, `ReadyInfo` and `MagnusPurchase` are `Sendable`, so they
can be passed between tasks and actors. The `config` and `ready` callbacks are `@MainActor` and run on the main thread,
so code built in the Swift 6 language mode can update UI state in them directly.

#### Consent: calls before `start`

Calls made before `start` are kept in memory and run, in order, after it. Before `start` the SDK sends nothing and
writes nothing to disk, so you can start it after the user's consent. The buffer holds up to 10,000 `track`, `set` and
`flush` calls; past that the oldest of them are dropped, with a warning. A `trackPurchase` or a state setter
(`setUID`, `setAdjustId`, `setAppsFlyerId`, `setAttribution`) is never dropped.

#### Quiet mode

An empty token (after trimming whitespace) logs a warning and puts the SDK in quiet mode: no network requests and
nothing queued. `config` returns your defaults with source `.defaults`, `ready` fires without waiting for a session
(`sessionNumber` is `0`), and every other call is ignored.

#### Sessions

A session is a process (a cold start); coming back from the background is not a new session. The session starts at
the first time the app is in the foreground, not at `start`: a background launch (silent push, background fetch)
does not count. `track` and `set` work as usual before that, but `session_*` events are not written, `ready` does not
fire and the config is not activated until the first foreground. At the start of a session the SDK sets the user
property `session_number` and sends `session_started`; in the first session it also sends `session_first` and sets
`cohort_date` (UTC, `YYYY-MM-DD`). When the app goes to the background the SDK sends the event queue, the purchases
and the experiment variants within one background task.

#### Storage availability

The SDK keeps its files in `Application Support/Magnus/` (excluded from backup). On iOS it writes them with the
data protection class `completeUntilFirstUserAuthentication`, whatever default class your app uses: they cannot be
read after a reboot until the device is unlocked for the first time, and from then on they can, also while the device
is locked. So a background launch (silent push, background fetch) on a locked device works normally once the user has
unlocked it since the reboot. These files hold queued events and ids, not secrets; if your app sets the stricter
`complete` class as its default, the SDK's files still use the class above.

Before that first unlock the SDK cannot use its storage. It checks this: it holds your calls in memory until its
storage is readable, and re-checks when protected data becomes available and when the app comes to the foreground.
Meanwhile `Magnus.appAccountToken` is `nil`.

### Events and user properties

```swift
Magnus.track("level_completed", params: ["level": 3, "tags": ["a", "b"], "bonus": NSNull()])
Magnus.set("plan", "premium")
Magnus.setUID("user-42")     // your own user id; setUID(nil) clears it
Magnus.flush()               // send the queue now
```

- `track` params must be JSON-compatible: `String`, finite numbers, `Bool`, `NSNull`, and arrays and dictionaries of
  them. An event with other values (for example a `Date`, `NaN`) is dropped with a warning. So is an event over 32 KB
  of JSON (UTF-8). A `nil` inside the params becomes `null`.
- `set` takes a `String`, a finite number or a `Bool` (stored as its string), or `nil` (stored as an empty string).
  Other values, or a value over 32 KB, are ignored with a warning.
- `setUID` is sent as `uid` to EvTruck, Mutator and SubTruck. It is stored.
- Events and properties are queued on disk and sent in batches every few seconds, with retries and backoff.
  The queue holds up to 10,000 items; the oldest are dropped first.

#### Ad network ids (MMP)

```swift
Magnus.setAdjustId(adid)              // Adjust.adid, sent as adjust_uid
Magnus.setAppsFlyerId(appsFlyerUID)   // AppsFlyerLib.getAppsFlyerUID(), sent as appsflyer_uid
```

Both are stored. With `mmpIdTimeout` above 0, the first EvTruck send waits for either call (or the timeout) while no id
was stored yet. An empty id is ignored with a warning.

#### Attribution

```swift
Magnus.setAttribution(source: "facebook", campaignId: "123")   // both nil or empty: organic
```

Attribution is used to stratify experiments. It is stored and is not sent to EvTruck. With `attributionTimeout` above
0, the first config request waits for this call (an empty, organic call ends the wait at once). An attribution that
arrives before the config is activated (at the start of the first session) is used by that activation, even if the
request was already sent. One that arrives after the activation is stored: the next config request carries it, and
the next launch's activation uses it. The worst case on the first launch is `attributionTimeout + remoteConfig.timeout`.

### Remote config and experiments

```swift
Magnus.config { config, meta in
    let title = config.string("title")
    print(meta.source, meta.experiments)   // .network / .cache / .defaults
}

let (config, meta) = await Magnus.config()   // async variant
```

- The callback fires once, when the config is ready; if it is ready already, it fires at once (asynchronously).
- The config is activated once per process, at the start of the first session (see Sessions). The request itself may
  start right after `start`. At the session, in this order:
  1. a response received earlier in this process and still younger than `ttl` is used (`.network`);
  2. otherwise a cache younger than `ttl` is used at once (`.cache`);
  3. otherwise the SDK requests the config and waits up to `timeout` from the session start: an answer in time is
     used (`.network`); on a timeout or an error the old cache is used if there is one (`.cache`), else your defaults
     (`.defaults`), and then no experiments are assigned.

  A late answer is only cached for the next launch. When the app comes back from the background and the cache is older
  than `ttl`, it is refreshed in the cache only.
- Getters: `string`, `bool`, `int`, `double`, `value` (Foundation objects) and `decode(_:as:)` (a `Decodable`). They
  work only for the keys of your `defaults`; values are normalized to the types of the defaults.
- `meta.experiments` lists the applied experiments as `(experimentId, variantId)`. Chosen variants are saved on the
  device and sent to the server through a retrying queue.
- If the defaults cannot be represented as JSON (a `Date`, `NaN`, a custom object), remote config is disabled with a
  warning: the config is empty, with no experiments.
- `merge_value` parameters: the keys of the merged object come out sorted, whereas the TypeScript SDK keeps insertion
  order. The values are identical; only the key order differs.

`ready` gives the device id and the session once both are known (at the first foreground):

```swift
Magnus.ready { info in
    print(info.idfm, info.sessionNumber)
}
```

`idfm` is the Magnus device id, a lowercase UUID created once on the first start. It cannot be set or changed from the
app; to link it to your own user, use `setUID`.

If the SDK cannot read its stored device id, it stays off for that launch: `config` gives your defaults, `ready` is not
called, and the next launch tries again.

### Purchases

#### Path A: `trackPurchase`

```swift
// StoreKit 2 (iOS 15+), a verified transaction and its product
Magnus.trackPurchase(transaction: transaction, product: product)

// any iOS version
Magnus.trackPurchase(MagnusPurchase(
    transactionId: "1000000123456789", productId: "premium.monthly",
    revenue: 9.99, currency: "USD", isSubscription: true))
```

The transaction goes to SubTruck (revenue in experiment statistics) through a persistent retrying queue. EvTruck gets
`ecommerce_purchase`, then `subscription_success` or `in_app_success`, with the time of the call. A repeated
transaction id is ignored. Call it once for each purchase, including those that arrive from `Transaction.updates`.
A revoked StoreKit 2 transaction (`revocationDate` set: refunded, or revoked by Apple) is not a purchase:
`trackPurchase(transaction:product:)` skips it (debug log), and `MagnusPurchase(transaction:product:)` returns `nil`.

#### Path B: `appAccountToken`

`Magnus.appAccountToken` is the `idfm` as a `UUID`, so App Store Server notifications can be linked to this device:

```swift
if let token = Magnus.appAccountToken {
    _ = try await product.purchase(options: [.appAccountToken(token)])   // StoreKit 2
    // StoreKit 1: payment.applicationUsername = token.uuidString
}
```

- It is `nil` before `start`, shortly after it, and while the storage is unreadable (see Storage availability). Read it
  when making a purchase, not at launch; after `ready` it is set.
- **If your app already puts its own id into `appAccountToken` or `applicationUsername`, path B is not available:
  use path A only.**
- Matching the notifications by this field is done on the Magnus backend, not by the SDK.

### Privacy

- The SDK bundles `PrivacyInfo.xcprivacy`. Tracking: no, no tracking domains, no required-reason API. Collected data
  types, linked to the user, not used for tracking, for analytics: Device ID, User ID (the id given to `setUID`),
  Product Interaction, Purchase History.
  Merge it with your app's own declarations.
- The IDFA is sent only if the app itself obtained permission: on iOS 14+ the ATT status must be `.authorized`
  (on iOS 13, advertising tracking must be enabled), otherwise it is an empty string. The SDK never shows the ATT
  prompt; to use the IDFA, request it yourself and add `NSUserTrackingUsageDescription` to your Info.plist.
- The IDFV is sent too.

### Development

CI (`.github/workflows/ci.yml`) runs every check below on each push and pull request: `swift test` on macOS and on
Linux (Swift 5.10), the two scripts, and the Android unit tests, release build and lint.

Two checks for SDK maintainers (macOS with Xcode), besides `swift test`:

- `scripts/check-strict-concurrency.sh` builds the SDK for macOS and for the iOS simulator with the current Xcode,
  with complete concurrency checking and every warning an error.
- `scripts/check-swift6-client.sh` compiles the Swift 6 client patterns (`checks/swift6-client/Patterns.swift`)
  against the SDK in the Swift 6 language mode, with every warning an error, data-race analysis included.

## Android

- Requirements: Android 5.0 (API 21) or newer (the library is built against compileSdk 35). Kotlin and Java apps.
  No third-party dependencies: the library needs only `kotlin-stdlib` 1.8, no AndroidX, OkHttp or coroutines.
- Permission: `INTERNET` (added by the library's manifest). All traffic goes over HTTPS to `*.magnus.ms`.
- Android 5.0 to 7.0 (API 21 to 24) is not supported for data: the certificates of the Magnus endpoints chain to
  ISRG Root X1 (Let's Encrypt), which these versions do not trust. The library still installs there, and the SDK runs
  in [quiet mode](#quiet-mode-1): nothing is recorded or sent, `config` gives your defaults and `ready` fires, so your
  app works as usual. `obfuscatedAccountId` is still available.
- Classes, all in the package `ms.magnus.sdk`: `Magnus` (an object with static methods for Java), `MagnusOptions`,
  `RemoteConfigOptions`, `MagnusConfig`, `ConfigMeta`, `AppliedExperiment`, `ConfigCallback`, `ReadyCallback`,
  `ReadyInfo` and `MagnusPurchase`. `MagnusLifecycleProvider` is public only because Android requires it; do not call
  it (its name matters only for `tools:node="remove"`, see below).

```kotlin
import ms.magnus.sdk.Magnus
import ms.magnus.sdk.MagnusOptions
import ms.magnus.sdk.MagnusPurchase
import ms.magnus.sdk.RemoteConfigOptions
```

### Installation

**Maven Central.** Once version `0.1.0` is published, make sure your project uses `mavenCentral()` and add the SDK to your app:

```kotlin
dependencies {
    implementation("ms.magnus:sdk:0.1.0")
}
```

To upgrade, change the version in the dependency declaration.

**A local AAR.** Build it (JDK 17, Android SDK) and copy it into your app:

```bash
cd android && ./gradlew :magnus:assembleRelease
# the AAR: android/magnus/build/outputs/aar/magnus-release.aar
```

```kotlin
// app/build.gradle.kts
dependencies {
    implementation(files("libs/magnus-release.aar"))
    // An AAR carries no dependency list: keep kotlin-stdlib 1.8 or newer on your classpath (Kotlin apps have it).
}
```

The library ships consumer ProGuard/R8 rules; you need none of your own. A runnable app (plain `Activity`, no AndroidX)
is in `examples/android`. Put your token in `android/local.properties` (git-ignored) as `magnus.token=YOUR_TOKEN`
and run `cd android && ./gradlew :example:installDebug`. Without a token the app builds and runs in quiet mode.

### Start

Kotlin:

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Magnus.start(
            this, "YOUR_TOKEN",
            MagnusOptions.Builder()
                .remoteConfig(RemoteConfigOptions.Builder(mapOf("title" to "Hello", "limit" to 3)).build())
                .attributionTimeoutMs(0)
                .mmpIdTimeoutMs(8_000)
                .debug(false)
                .build(),
        )
    }
}
```

Java:

```java
public class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Map<String, Object> defaults = new HashMap<>();
        defaults.put("title", "Hello");
        defaults.put("limit", 3);
        Magnus.start(this, "YOUR_TOKEN", new MagnusOptions.Builder()
                .remoteConfig(new RemoteConfigOptions.Builder(defaults).timeoutMs(3_000).ttlMs(3_600_000).build())
                .attributionTimeoutMs(0)
                .mmpIdTimeoutMs(8_000)
                .debug(false)
                .build());
    }
}
```

Call it in `Application.onCreate`, or later, after the user's consent. A second call is ignored with a warning. The work
happens off the calling thread. Only the application context is kept.

| Option | Default | Meaning |
|---|---|---|
| `remoteConfig` | `null` | `RemoteConfigOptions.Builder(defaults).timeoutMs(3_000).ttlMs(3_600_000).build()`, milliseconds (the values shown are the defaults). Without it Mutator does not run: `config` gives an empty config with source `DEFAULTS`. |
| `attributionTimeoutMs` | `0` | Milliseconds the first config request waits for `setAttribution`, while no attribution was ever stored. `0`: no wait. |
| `mmpIdTimeoutMs` | `0` | Milliseconds the first EvTruck send waits for `setAdjustId` / `setAppsFlyerId`, while neither id is stored. `0`: no wait. `8000` is advised for apps with an MMP SDK, as in the React Native SDK. |
| `appVersion` | the package's `versionName` | The app version sent with requests. |
| `debug` | `false` | Debug messages in Logcat (tag `Magnus`). Warnings are always logged. |

The whole API is thread-safe and can be called from any thread. Callbacks arrive on the main thread. Nothing throws: an
invalid argument (a `null` passed from Java included) is logged as a warning and the call does nothing.

#### Consent: calls before `start`

Calls made before `start` are kept in memory and run, in order, after it. Before `start` the SDK sends nothing and
writes nothing to disk, so you can start it after the user's consent. The buffer holds up to 10,000 `track`, `set` and
`flush` calls; past that the oldest of them are dropped, with a warning. A `trackPurchase` or a state setter
(`setUID`, `setAdjustId`, `setAppsFlyerId`, `setAttribution`) is never dropped.

#### Quiet mode

An empty token (after trimming whitespace), or Android below 7.1 (API 25), logs a warning and puts the SDK in quiet
mode: no network requests and nothing queued. `config` returns your defaults with source `DEFAULTS`, `ready` fires
without waiting for a session (`sessionNumber` is `0`), and every other call is ignored. The same happens if the SDK
cannot set itself up at start (for example a failure while creating its components): `config` gives the defaults, and
`ready` fires with `sessionNumber` `0` once the `idfm` is known.

If the SDK cannot read its stored device id, it stays off for that launch: `config` gives your defaults, `ready` is not
called, and the next launch tries again.

#### Only the main process

The SDK runs in the app's main process only. If your app has other processes (`android:process`) and their
`Application.onCreate` calls `Magnus.start`, the SDK does nothing there: it touches neither the disk nor the network,
`config` gives your defaults with source `DEFAULTS`, `ready` is never called, `Magnus.obfuscatedAccountId` is `null`,
and the other calls are ignored with one warning. So two processes never create two different device ids. Events,
sessions and purchases of a secondary process are not recorded.

#### Sessions

A session is a process (a cold start) in which the app shows UI; going to the background and coming back, or
rotating the screen, is not a new session. The session starts the first time an Activity of the app is started, not at
`start`: a launch without UI (a service, a broadcast receiver, a content provider, a `WorkManager` job) does not count.
`track` and `set` work as usual before that, but `session_*` events are not written, `ready` does not fire and the
config is not activated until the first Activity starts. At the start of a session the SDK sets the user property
`session_number` and sends `session_started`; in the first session it also sends `session_first` and sets
`cohort_date` (UTC, `YYYY-MM-DD`). When the last started Activity stops, the SDK flushes the event queue. If `start`
is called after an Activity is already on screen (for example a consent screen), the session begins at once.

To know about Activities from the start of the process, the library's manifest adds a `ContentProvider`,
`MagnusLifecycleProvider` (not exported, direct-boot aware, authority `${applicationId}.magnus-lifecycle`). Its only job
is to count the started Activities from process start. It collects nothing and touches neither the disk nor the
network. If your app removes it (`tools:node="remove"`), the SDK falls back to an approximate mode (it looks at the
process importance when `start` is called) and logs a warning; it can then misjudge the first session in rare cases.

```xml
<!-- Only if you really want the fallback mode. The <manifest> tag needs xmlns:tools. -->
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">
    <application>
        <provider
            android:name="ms.magnus.sdk.MagnusLifecycleProvider"
            android:authorities="${applicationId}.magnus-lifecycle"
            tools:node="remove" />
    </application>
</manifest>
```

#### Storage availability (Direct Boot)

The SDK keeps its files in `Context.getNoBackupFilesDir()/magnus` (excluded from backups by the system). The queues
hold events and ids, not secrets.

If your app is `directBootAware`, it can run before the user unlocks the device for the first time after a reboot; the
credential-protected storage cannot be used then. The SDK checks this: its storage counts as available when the user
is unlocked, or a small test file written into the SDK's directory reads back (on API 23 and older it is
always available). Until then it holds your calls in memory, writes and sends nothing, and re-checks at every
Activity start and when the device is unlocked. `config` and `ready` arrive once the storage is available.
Meanwhile `Magnus.obfuscatedAccountId` is `null`. Apps that are not direct-boot aware are not started before the
unlock, so they never see this.

### Events and user properties

Kotlin:

```kotlin
Magnus.track("level_completed", mapOf("level" to 3, "tags" to listOf("a", "b"), "bonus" to null))
Magnus.set("plan", "premium")
Magnus.setUID("user-42")     // your own user id; setUID(null) clears it
Magnus.flush()               // send the queue now
```

Java:

```java
Map<String, Object> params = new HashMap<>();
params.put("level", 3);
params.put("tags", Arrays.asList("a", "b"));
params.put("bonus", null);
Magnus.track("level_completed", params);
Magnus.set("plan", "premium");
Magnus.setUID("user-42");    // setUID(null) clears it
Magnus.flush();
```

- `track` params must be JSON-compatible: `String`, finite numbers, `Boolean`, `null`, and lists and maps (with `String`
  keys) of them. An event with other values (for example a `Date`, `NaN`) is dropped with a warning. So is an event over
  32 KB of JSON (UTF-8). A `null` inside the params becomes JSON `null`.
- `set` takes a `String`, a finite number or a `Boolean` (stored as its string), or `null` (stored as an empty string).
  Other values, or a value over 32 KB, are ignored with a warning.
- `setUID` is sent as `uid` to EvTruck, Mutator and SubTruck. It is stored.
- Events and properties are queued on disk and sent in batches every few seconds, with retries and backoff.
  The queue holds up to 10,000 items; the oldest are dropped first.

#### Ad network ids (MMP)

```kotlin
Magnus.setAdjustId(adid)              // Adjust.getAdid(), sent as adjust_uid
Magnus.setAppsFlyerId(appsFlyerUid)   // AppsFlyerLib.getInstance().getAppsFlyerUID(context), sent as appsflyer_uid
```

Both are stored. With `mmpIdTimeoutMs` above 0, the first EvTruck send waits for either call (or the timeout) while no
id was stored yet. An empty id is ignored with a warning.

MMP SDKs are Java libraries, so their ids come as platform types that can be `null` (for example before Adjust knows
its id). **Kotlin callers must check for `null` themselves before calling `setAdjustId` / `setAppsFlyerId`**: the Kotlin
compiler inserts a null check at the call site of a platform-typed value and throws on `null`, before the SDK sees it.

```kotlin
val appsFlyerUid: String? = AppsFlyerLib.getInstance().getAppsFlyerUID(context)
if (!appsFlyerUid.isNullOrEmpty()) Magnus.setAppsFlyerId(appsFlyerUid)
```

From Java a `null` is safe: the SDK logs a warning and does nothing.

#### Attribution

```kotlin
Magnus.setAttribution("facebook", "123")   // both null or empty: organic
```

```java
Magnus.setAttribution("facebook", "123");
```

Attribution is used to stratify experiments. It is stored and is not sent to EvTruck. With `attributionTimeoutMs` above
0, the first config request waits for this call (an empty, organic call ends the wait at once). An attribution that
arrives before the config is activated (at the start of the first session) is used by that activation, even if the
request was already sent. One that arrives after the activation is stored: the next config request carries it, and
the next launch's activation uses it. The worst case on the first launch is `attributionTimeoutMs + timeoutMs`.

### Remote config and experiments

Kotlin:

```kotlin
Magnus.config { config, meta ->
    val title = config.getString("title")
    Log.d("App", "${meta.source} ${meta.experiments.size}")   // NETWORK / CACHE / DEFAULTS
}
```

Java:

```java
Magnus.config((config, meta) -> {
    String title = config.getString("title");
    Log.d("App", meta.getSource() + " " + meta.getExperiments().size());
});
```

- The callback fires once, on the main thread, when the config is ready; if it is ready already, it fires at once
  (asynchronously).
- The config is activated once per process, at the start of the first session (see Sessions). The request itself may
  start right after `start`. At the session, in this order:
  1. a response received earlier in this process and still younger than `ttlMs` is used (`NETWORK`);
  2. otherwise a cache younger than `ttlMs` is used at once (`CACHE`);
  3. otherwise the SDK requests the config and waits up to `timeoutMs` from the session start: an answer in time is
     used (`NETWORK`); on a timeout or an error the old cache is used if there is one (`CACHE`), else your defaults
     (`DEFAULTS`), and then no experiments are assigned.

  A late answer is only cached for the next launch. When the app comes back from the background and the cache is older
  than `ttlMs`, it is refreshed in the cache only.
- Getters: `getString`, `getBoolean`, `getInt`, `getDouble`, `getValue` (a `Map`, `List`, `String`, `Double`,
  `Boolean` or `null`) and `getJson` (the JSON text of the value, or `null`). They work only for the keys of your
  `defaults`; values are normalized to the types of the defaults. There is no `decode`: parse `getJson` with the JSON
  library you use.
- `meta.experiments` lists the applied experiments as `AppliedExperiment(experimentId, variantId)`. Chosen variants
  are saved on the device and sent to the server through a retrying queue.
- If the defaults cannot be represented as JSON (a `Date`, `NaN`, a custom object), remote config is disabled with a
  warning: the config is empty, with no experiments.
- `merge_value` parameters: the keys of the merged object come out sorted, whereas the TypeScript SDK keeps insertion
  order. The values are identical; only the key order differs.

`ready` gives the device id and the session once both are known (at the first start of an Activity):

```kotlin
Magnus.ready { info ->
    Log.d("App", "${info.idfm} ${info.sessionNumber}")
}
```

```java
Magnus.ready(info -> Log.d("App", info.getIdfm() + " " + info.getSessionNumber()));
```

`idfm` is the Magnus device id, a lowercase UUID created once on the first start. It cannot be set or changed from the
app; to link it to your own user, use `setUID`. In a secondary process `ready` is never called.

### Purchases

#### Path A: `trackPurchase`

Kotlin, with the Google Play Billing Library (call it from `PurchasesUpdatedListener` and when you query purchases):

```kotlin
fun report(purchase: Purchase, priceAmountMicros: Long, currencyCode: String, isSubscription: Boolean) {
    if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) return   // not PENDING, not UNSPECIFIED
    Magnus.trackPurchase(
        MagnusPurchase.Builder(
            purchase.products.first(),
            priceAmountMicros / 1_000_000.0,
            currencyCode,
            isSubscription,
            purchase.purchaseToken,                 // required
        )
            .orderId(purchase.orderId)              // may be null: taken as ""
            .countryCode("")                        // optional
            .originalJson(purchase.originalJson)
            .build()
    )
}
```

Java:

```java
void report(Purchase purchase, long priceAmountMicros, String currencyCode, boolean isSubscription) {
    if (purchase.getPurchaseState() != Purchase.PurchaseState.PURCHASED) return;
    Magnus.trackPurchase(new MagnusPurchase.Builder(
                    purchase.getProducts().get(0),
                    priceAmountMicros / 1_000_000.0,
                    currencyCode,
                    isSubscription,
                    purchase.getPurchaseToken())    // required
            .orderId(purchase.getOrderId())         // may be null: see below
            .countryCode("")                        // optional
            .originalJson(purchase.getOriginalJson())
            .build());
}
```

The transaction goes to SubTruck (revenue in experiment statistics) through a persistent retrying queue. EvTruck gets
`ecommerce_purchase`, then `subscription_success` or `in_app_success`, with the time of the call. A repeated
transaction is ignored. Call it once for each purchase, including those that arrive later through the listener.

- **Pass only purchases in the `PURCHASED` state.** A `PENDING` purchase is not paid yet: report it when it becomes
  `PURCHASED`. Refunds are not reported.
- `originalJson` is `Purchase.getOriginalJson()`. Both it and the purchase token are sent to SubTruck and are never
  logged.
- `productId` is required. `revenue` must be a finite number.
- The dedup key, and the `transaction_id` sent to EvTruck, is `orderId`. If `orderId` is empty or `null` (not every
  Google Play purchase has an order id, for example test purchases), the `purchaseToken` becomes the key and is sent to
  EvTruck as `transaction_id`. A purchase needs at least one of the two. SubTruck, however, accepts only a Google Play
  order id (`GPA.` followed by 4-4-4-5 digits, 24 characters): a purchase without one still reaches EvTruck, but
  SubTruck rejects it and the SDK drops it from its queue.
- The same purchase reported once with an `orderId` and once without counts twice, because the key differs. Be
  consistent: pass the same fields every time you report a purchase.

#### Path B: `obfuscatedAccountId`

`Magnus.obfuscatedAccountId` is the `idfm`, so Google Play notifications can be linked to this device:

```kotlin
val params = BillingFlowParams.newBuilder().setProductDetailsParamsList(productDetailsParams)
Magnus.obfuscatedAccountId?.let { params.setObfuscatedAccountId(it) }
billingClient.launchBillingFlow(activity, params.build())
```

```java
BillingFlowParams.Builder params = BillingFlowParams.newBuilder()
        .setProductDetailsParamsList(productDetailsParams);
String accountId = Magnus.getObfuscatedAccountId();
if (accountId != null) params.setObfuscatedAccountId(accountId);
billingClient.launchBillingFlow(activity, params.build());
```

- It is `null` before `start`, shortly after it (the SDK reads its storage off the calling thread), while the storage
  cannot be used yet (see Storage availability), and in a secondary process. Read it when making a purchase, not at
  launch; after `ready` it is set.
- **If your app already puts its own id into `setObfuscatedAccountId`, path B is not available: use path A only.**
- Matching the notifications by this field is done on the Magnus backend, not by the SDK.

### Privacy and permissions

- The SDK adds one permission, `INTERNET`. It does not ask the user for anything.
- It sends the `idfm` (its own random device id), the app's `uid` if you call `setUID`, the Android ID
  (`Settings.Secure.ANDROID_ID`, as the device id `idfv`), the app and OS versions, the device model and locale, your
  events and user properties, and purchases. Reflect this in your Google Play Data safety form.
- The Google advertising id (GAID) is sent only if your app itself provides it: the SDK reads it by reflection and has
  no dependency on Google Play services. Add `com.google.android.gms:play-services-ads-identifier` to your app and, if
  you target Android 13 (API 33) or newer, declare `<uses-permission android:name="com.google.android.gms.permission.AD_ID" />`.
  Without them, or when the user turned ad personalization off (limit ad tracking), or on devices without Google Play
  services, the advertising id is an empty string. The read happens on a background thread at start and each time the
  app comes to the foreground, so the first batch of events can go out without it. The library's consumer rules keep the
  three methods it calls (`AdvertisingIdClient.getAdvertisingIdInfo`, `AdvertisingIdClient.Info.getId` and
  `AdvertisingIdClient.Info.isLimitAdTrackingEnabled`), and tell R8 not to warn if the Play services class is missing.
- The SDK's storage directory is `noBackupFilesDir`, which the system excludes from backups.

## License

Apache License 2.0: see [LICENSE](LICENSE).
