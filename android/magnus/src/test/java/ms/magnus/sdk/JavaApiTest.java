package ms.magnus.sdk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import ms.magnus.sdk.AppliedExperiment;
import ms.magnus.sdk.ConfigMeta;
import ms.magnus.sdk.MagnusConfig;
import ms.magnus.sdk.RemoteConfigOptions;
import ms.magnus.sdk.MagnusPurchase;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * The whole public API from Java, without Kotlin specifics: static calls, lambdas for the callbacks, builders,
 * overloads. The SDK runs on fakes through {@link JavaTestSupport} (Java sees `internal` names mangled); every public
 * call is made from here.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class JavaApiTest {
    private final Application app = RuntimeEnvironment.getApplication();

    @Before
    public void setUp() {
        JavaTestSupport.setUp();
    }

    @After
    public void tearDown() {
        JavaTestSupport.tearDown();
    }

    @Test
    public void everyPublicCallFromJava() {
        Map<String, Object> defaults = new HashMap<>();
        defaults.put("color", "blue");
        defaults.put("count", 2);
        defaults.put("enabled", true);
        defaults.put("ratio", 0.5);
        defaults.put("list", Arrays.asList("a", "b"));

        RemoteConfigOptions remote = new RemoteConfigOptions.Builder(defaults).timeoutMs(2_000).ttlMs(60_000).build();
        assertEquals(2_000, remote.getTimeoutMs());
        assertEquals(60_000, remote.getTtlMs());
        assertEquals("blue", remote.getDefaults().get("color"));
        RemoteConfigOptions remoteDefaults = new RemoteConfigOptions.Builder(defaults).build();
        assertEquals(3_000, remoteDefaults.getTimeoutMs());
        assertEquals(3_600_000, remoteDefaults.getTtlMs());
        assertEquals(1_000, new RemoteConfigOptions.Builder(defaults).timeoutMs(1_000).build().getTimeoutMs());

        MagnusOptions options = new MagnusOptions.Builder()
                .remoteConfig(remote)
                .attributionTimeoutMs(0)
                .mmpIdTimeoutMs(0)
                .appVersion("1.0.0")
                .debug(false)
                .build();
        assertSame(remote, options.getRemoteConfig());
        assertEquals(0, options.getAttributionTimeoutMs());
        assertEquals(0, options.getMmpIdTimeoutMs());
        assertEquals("1.0.0", options.getAppVersion());
        assertFalse(options.getDebug());
        MagnusOptions plain = new MagnusOptions.Builder().build();
        assertNull(plain.getRemoteConfig());
        assertEquals("2.0", new MagnusOptions.Builder().appVersion("2.0").build().getAppVersion());

        final List<String> log = new ArrayList<>();
        final MagnusConfig[] seenConfig = new MagnusConfig[1];
        final ConfigMeta[] seenMeta = new ConfigMeta[1];
        final ReadyInfo[] seenReady = new ReadyInfo[1];
        Magnus.config((config, meta) -> {
            seenConfig[0] = config;
            seenMeta[0] = meta;
            log.add("config " + meta.getSource());
        });
        Magnus.ready(info -> {
            seenReady[0] = info;
            log.add("ready " + info.getSessionNumber());
        });
        ConfigCallback configCallback = new ConfigCallback() {
            @Override
            public void onConfig(MagnusConfig config, ConfigMeta meta) {
                log.add("config (class)");
            }
        };
        Magnus.config(configCallback);
        ReadyCallback readyCallback = new ReadyCallback() {
            @Override
            public void onReady(ReadyInfo info) {
                log.add("ready (class)");
            }
        };
        Magnus.ready(readyCallback);

        assertNull(Magnus.getObfuscatedAccountId());
        Magnus.track("before_start");

        JavaTestSupport.start(app, "TOKEN", options);
        // Both `start` overloads: a second start is ignored with a warning (so no real network here).
        Magnus.start(app, "OTHER");
        Magnus.start(app, "OTHER", plain);

        Map<String, Object> params = new HashMap<>();
        params.put("level", 3);
        params.put("name", "forest");
        params.put("nested", Collections.singletonMap("ok", true));
        params.put("nothing", null);
        Magnus.track("plain");
        Magnus.track("with_params", params);
        Magnus.track("null_params", null);
        Magnus.set("s", "v");
        Magnus.set("n", 1);
        Magnus.set("d", 2.5);
        Magnus.set("b", true);
        Magnus.set("x", null);
        Magnus.setUID("user-1");
        Magnus.setAdjustId("adj-1");
        Magnus.setAppsFlyerId("af-1");
        Magnus.setAttribution("fb", "7");
        Magnus.setAttribution(null, null);
        MagnusPurchase sub = new MagnusPurchase.Builder("pro.month", 9.99, "USD", true, "tok-1")
                .orderId("GPA.1").build();
        MagnusPurchase full = new MagnusPurchase.Builder("coins", 1.0, "EUR", false, "tok-2")
                .orderId("GPA.2").countryCode("DE").originalJson("{\"orderId\":\"GPA.2\"}").build();
        MagnusPurchase seven = new MagnusPurchase.Builder("coins", 1.0, "EUR", false, "tok-3")
                .orderId("GPA.3").countryCode("DE").build();
        assertEquals("GPA.2", full.getOrderId());
        assertEquals("coins", full.getProductId());
        assertEquals("tok-2", full.getPurchaseToken());
        assertEquals(1.0, full.getRevenue(), 0.0);
        assertEquals("EUR", full.getCurrency());
        assertFalse(full.isSubscription());
        assertEquals("DE", full.getCountryCode());
        assertEquals("", seven.getOriginalJson());
        assertEquals("", sub.getCountryCode());
        Magnus.trackPurchase(sub);
        Magnus.trackPurchase(full);
        Magnus.flush();
        JavaTestSupport.settle();

        String idfm = Magnus.getObfuscatedAccountId();
        assertNotNull(idfm);
        assertEquals(JavaTestSupport.storedIdfm(), idfm);

        List<String> events = JavaTestSupport.queuedEvents();
        for (String e : Arrays.asList("before_start", "plain", "with_params", "null_params", "ecommerce_purchase",
                "subscription_success", "in_app_success")) {
            assertTrue(e + " in " + events, events.contains(e));
        }
        assertTrue(JavaTestSupport.queuedProps().containsAll(Arrays.asList("s", "n", "d", "b", "x")));
        assertTrue(JavaTestSupport.requestHosts().contains("subtruck.magnus.ms"));
        assertTrue(JavaTestSupport.requestHosts().contains("evtruck.magnus.ms"));
        assertEquals("user-1", JavaTestSupport.lastEventUid());

        JavaTestSupport.foreground();
        JavaTestSupport.advance(2.0); // the readiness timeout: defaults (the config request is never answered)
        assertEquals(Arrays.asList("ready 1", "ready (class)", "config DEFAULTS", "config (class)"), log);

        ReadyInfo ready = seenReady[0];
        assertEquals(idfm, ready.getIdfm());
        assertEquals(1, ready.getSessionNumber());
        ConfigMeta meta = seenMeta[0];
        assertSame(ConfigMeta.Source.DEFAULTS, meta.getSource());
        List<AppliedExperiment> experiments = meta.getExperiments();
        assertTrue(experiments.isEmpty());
        MagnusConfig config = seenConfig[0];
        assertEquals("blue", config.getString("color"));
        assertEquals(2, config.getInt("count"));
        assertEquals(2.0, config.getDouble("count"), 0.0);
        assertTrue(config.getBoolean("enabled"));
        assertEquals(0.5, config.getDouble("ratio"), 0.0);
        assertEquals(Arrays.asList("a", "b"), config.getValue("list"));
        assertEquals("[\"a\",\"b\"]", config.getJson("list"));
        assertNull(config.getValue("missing"));
        assertNull(config.getJson("missing"));
    }

    /**
     * Java can pass null where Kotlin declares a non-null parameter (the library is built with
     * `-Xno-param-assertions` for this). Nothing throws into the app: each such call is one explicit warning and does
     * nothing (none goes through the catch-all "failed" path), and the SDK started afterwards works. Kotlin callers are
     * not covered: their compiler null-checks platform-typed values (e.g. `Adjust.getAdid()`) at the call site.
     */
    @Test
    @SuppressWarnings("ConstantConditions")
    public void nullsFromJavaNeverThrow() {
        Magnus.start(null, "TOKEN");
        Magnus.start(app, null);
        Magnus.start(app, "TOKEN", null);
        Magnus.track(null);
        Magnus.track(null, null);
        Magnus.set(null, "v");
        Magnus.setAdjustId(null);
        Magnus.setAppsFlyerId(null);
        Magnus.config(null);
        Magnus.ready(null);
        Magnus.trackPurchase(null);
        assertWarned("start: no context", 1);
        assertWarned("start: no token", 1);
        assertWarned("start: no options", 1);
        assertWarned("track: no event name", 2);
        assertWarned("set: no user property name", 1);
        assertWarned("setAdjustId: empty id", 1);
        assertWarned("setAppsFlyerId: empty id", 1);
        assertWarned("config: no callback", 1);
        assertWarned("ready: no callback", 1);
        assertWarned("trackPurchase: no purchase", 1);

        final List<String> log = new ArrayList<>();
        final MagnusConfig[] got = new MagnusConfig[1];
        Magnus.config((config, meta) -> {
            got[0] = config;
            log.add("config " + meta.getSource());
        });
        Magnus.ready(info -> log.add("ready " + info.getSessionNumber()));

        // Nullable options are the defaults: no remote config, the package's version.
        MagnusOptions options = new MagnusOptions.Builder().remoteConfig(null).appVersion(null).build();
        assertNull(options.getRemoteConfig());
        assertNull(options.getAppVersion());
        JavaTestSupport.start(app, "TOKEN", options);
        Magnus.track(null);
        Magnus.set(null, "v");
        Magnus.setAdjustId(null);
        Magnus.setAppsFlyerId(null);
        Magnus.trackPurchase(null);
        Magnus.trackPurchase(new MagnusPurchase.Builder(null, 1.0, null, true, null).orderId(null).build());
        JavaTestSupport.foreground();
        JavaTestSupport.settle();

        assertEquals("the null starts did not count, the valid one did",
                Arrays.asList("ready 1", "config DEFAULTS"), log);
        assertEquals(Collections.singletonList(null), JavaTestSupport.deviceAppVersions());
        assertWarned("track: no event name", 3);
        assertWarned("set: no user property name", 2);
        assertWarned("trackPurchase: no purchase", 2);
        assertWarned("trackPurchase: empty productId", 1);
        assertFalse(JavaTestSupport.queuedEvents().contains("ecommerce_purchase"));
        // Only the session's own properties: the null `set` calls queued nothing.
        assertEquals(Arrays.asList("__last_session__", "session_number", "cohort_date"), JavaTestSupport.queuedProps());
        assertTrue(JavaTestSupport.sentTransactions().isEmpty());
        for (String w : JavaTestSupport.warnings()) {
            assertFalse(w, w.contains("already started"));
            assertFalse(w, w.contains("failed"));
            assertFalse(w, w.contains("NullPointerException"));
        }

        MagnusConfig config = got[0];
        assertEquals("", config.getString(null));
        assertFalse(config.getBoolean(null));
        assertEquals(0, config.getInt(null));
        assertEquals(0.0, config.getDouble(null), 0.0);
        assertNull(config.getValue(null));
        assertNull(config.getJson(null));
    }

    /** An order id Play Billing does not give (null) is an empty one: the purchase token is the key. */
    @Test
    @SuppressWarnings("ConstantConditions")
    public void purchaseWithoutOrderIdFromJavaUsesTheToken() {
        JavaTestSupport.start(app, "TOKEN", new MagnusOptions.Builder().build());
        MagnusPurchase purchase = new MagnusPurchase.Builder("coins", 1.0, "USD", false, "tok")
                .orderId(null).build();
        assertEquals("", purchase.getOrderId());
        Magnus.trackPurchase(purchase);
        JavaTestSupport.settle();

        List<Map<String, String>> sent = JavaTestSupport.sentTransactions();
        assertEquals(1, sent.size());
        assertEquals("", sent.get(0).get("orderId"));
        assertEquals("tok", sent.get(0).get("purchaseToken"));
        assertEquals("coins", sent.get(0).get("productId"));
        assertEquals("tok", JavaTestSupport.eventParam("ecommerce_purchase", "transaction_id"));
        assertTrue(JavaTestSupport.queuedEvents().contains("in_app_success"));
        assertWarned("trackPurchase", 0);
    }

    /** Null optional fields (and a null token next to an order id) are sent as "". */
    @Test
    @SuppressWarnings("ConstantConditions")
    public void nullPurchaseFieldsFromJavaAreEmpty() {
        JavaTestSupport.start(app, "TOKEN", new MagnusOptions.Builder().build());
        MagnusPurchase purchase = new MagnusPurchase.Builder("pro", 2.0, null, true, null)
                .orderId("GPA.1").countryCode(null).originalJson(null).build();
        assertEquals("", purchase.getPurchaseToken());
        assertEquals("", purchase.getCurrency());
        assertEquals("", purchase.getCountryCode());
        assertEquals("", purchase.getOriginalJson());
        assertEquals("MagnusPurchase(orderId=GPA.1, productId=pro, revenue=2.0, currency=, isSubscription=true, "
                + "countryCode=)", purchase.toString());
        Magnus.trackPurchase(purchase);
        JavaTestSupport.settle();

        List<Map<String, String>> sent = JavaTestSupport.sentTransactions();
        assertEquals(1, sent.size());
        Map<String, String> t = sent.get(0);
        assertEquals("GPA.1", t.get("orderId"));
        assertEquals("", t.get("purchaseToken"));
        assertEquals("", t.get("currency"));
        assertEquals("", t.get("countryCode"));
        assertEquals("", t.get("transactionReceipt"));
        assertEquals("GPA.1", JavaTestSupport.eventParam("ecommerce_purchase", "transaction_id"));
        assertEquals("", JavaTestSupport.eventParam("ecommerce_purchase", "currency"));
        assertTrue(JavaTestSupport.queuedEvents().contains("subscription_success"));
        assertWarned("trackPurchase", 0);
    }

    /** A null product id, or no key at all, is rejected as an empty one: a warning and nothing else. */
    @Test
    @SuppressWarnings("ConstantConditions")
    public void purchaseWithoutProductIdOrKeyFromJavaIsRejected() {
        JavaTestSupport.start(app, "TOKEN", new MagnusOptions.Builder().build());
        Magnus.trackPurchase(new MagnusPurchase.Builder(null, 1.0, "USD", false, "tok").orderId("GPA.1").build());
        Magnus.trackPurchase(new MagnusPurchase.Builder("coins", 1.0, "USD", false, null).orderId(null).build());
        JavaTestSupport.settle();

        assertWarned("trackPurchase: empty productId", 1);
        assertWarned("trackPurchase: empty orderId and purchaseToken", 1);
        assertWarned("trackPurchase", 2);
        assertTrue(JavaTestSupport.sentTransactions().isEmpty());
        assertFalse(JavaTestSupport.requestHosts().contains("subtruck.magnus.ms"));
        List<String> events = JavaTestSupport.queuedEvents();
        assertFalse(events.contains("ecommerce_purchase"));
        assertFalse(events.contains("in_app_success"));
    }

    /**
     * Null defaults are not a JSON object, so remote config is off (no request, no experiment), with one
     * warning; `config` still arrives, empty, from `DEFAULTS`. The options keep what the app gave them.
     */
    @Test
    @SuppressWarnings("ConstantConditions")
    public void nullDefaultsFromJavaTurnRemoteConfigOff() {
        RemoteConfigOptions remote = new RemoteConfigOptions.Builder(null).timeoutMs(1_000).build();
        assertNull(remote.getDefaults());
        assertNull(new RemoteConfigOptions.Builder(null).build().getDefaults());
        final List<String> log = new ArrayList<>();
        final MagnusConfig[] got = new MagnusConfig[1];
        Magnus.config((config, meta) -> {
            got[0] = config;
            log.add("config " + meta.getSource() + " " + meta.getExperiments().size());
        });

        JavaTestSupport.start(app, "TOKEN", new MagnusOptions.Builder().remoteConfig(remote).build());
        JavaTestSupport.foreground();
        JavaTestSupport.settle();

        assertEquals(Collections.singletonList("config DEFAULTS 0"), log);
        assertEquals("", got[0].getString("color"));
        assertFalse(JavaTestSupport.requestHosts().contains("mutator.magnus.ms"));
        assertWarned("remoteConfig defaults are null", 1);
        assertWarned("Mutator", 1);
    }

    private static void assertWarned(String fragment, int times) {
        int n = 0;
        for (String w : JavaTestSupport.warnings()) {
            if (w.contains(fragment)) n++;
        }
        assertEquals("warnings containing \"" + fragment + "\": " + JavaTestSupport.warnings(), times, n);
    }
}
