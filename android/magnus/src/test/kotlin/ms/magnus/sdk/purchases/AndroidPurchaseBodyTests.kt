package ms.magnus.sdk.purchases

import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.Log
import ms.magnus.sdk.core.MagnusVersion
import ms.magnus.sdk.core.getJson
import ms.magnus.sdk.support.CapturingLogSink
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.testPurchase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The exact `POST /transaction/` body, in the RN `Transaction` shape, byte for byte (sorted keys). */
class AndroidPurchaseBodyTests {
    private val sink = CapturingLogSink()
    private var oldSink = Log.sink

    @Before
    fun captureLog() {
        oldSink = Log.sink
        Log.sink = sink
    }

    @After
    fun restoreLog() {
        Log.sink = oldSink
    }

    private fun s(v: String) = JsonValue.Str(v)

    @Test
    fun fullPurchaseBody() {
        val f = PFix()
        f.h.identity.uid = "user-1"
        f.h.identity.adjustId = "adj-1"
        f.h.identity.appsFlyerId = "af-1"
        f.purchases.track(
            testPurchase(
                "GPA.3300-1", "pro.month", "tok-abc", 9.99, "USD", true, "US", """{"orderId":"GPA.3300-1","x":1}""",
            ),
        )
        val expected = "{" +
            "\"adjust_uid\":\"adj-1\"," +
            "\"app_version\":\"1.2.3\"," +
            "\"appsflyer_uid\":\"af-1\"," +
            "\"fcm_token\":\"\"," +
            "\"firebase_instance_id\":\"\"," +
            "\"idfa\":\"\"," +
            "\"idfm\":\"${f.h.identity.idfm}\"," +
            "\"idfv\":\"IDFV\"," +
            "\"os_version\":\"14\"," +
            "\"sdk_version\":\"${MagnusVersion.CURRENT}\"," +
            "\"token\":\"TOKEN\"," +
            "\"transaction\":{" +
            "\"countryCode\":\"US\"," +
            "\"currency\":\"USD\"," +
            "\"isOneTimePayment\":false," +
            "\"orderId\":\"GPA.3300-1\"," +
            "\"product\":{\"currency\":\"USD\",\"isSubscription\":true,\"priceValue\":9.99,\"productId\":\"pro.month\"}," +
            "\"productId\":\"pro.month\"," +
            "\"purchaseToken\":\"tok-abc\"," +
            "\"revenue\":9.99," +
            "\"transactionReceipt\":\"{\\\"orderId\\\":\\\"GPA.3300-1\\\",\\\"x\\\":1}\"" +
            "}," +
            "\"uid\":\"user-1\"" +
            "}"
        assertEquals(expected, f.bodyText(f.h.http.requests.last()))
    }

    @Test
    fun purchaseWithoutOptionalFieldsSendsEmptyStrings() {
        val f = PFix()
        f.purchases.track(testPurchase("GPA.1", "coins", "tok", 1.0, "EUR", false))
        val expected = "{" +
            "\"adjust_uid\":\"\"," +
            "\"app_version\":\"1.2.3\"," +
            "\"fcm_token\":\"\"," +
            "\"firebase_instance_id\":\"\"," +
            "\"idfa\":\"\"," +
            "\"idfm\":\"${f.h.identity.idfm}\"," +
            "\"idfv\":\"IDFV\"," +
            "\"os_version\":\"14\"," +
            "\"sdk_version\":\"${MagnusVersion.CURRENT}\"," +
            "\"token\":\"TOKEN\"," +
            "\"transaction\":{" +
            "\"countryCode\":\"\"," +
            "\"currency\":\"EUR\"," +
            "\"isOneTimePayment\":true," +
            "\"orderId\":\"GPA.1\"," +
            "\"product\":{\"currency\":\"EUR\",\"isSubscription\":false,\"priceValue\":1,\"productId\":\"coins\"}," +
            "\"productId\":\"coins\"," +
            "\"purchaseToken\":\"tok\"," +
            "\"revenue\":1," +
            "\"transactionReceipt\":\"\"" +
            "}," +
            "\"uid\":null" +
            "}"
        assertEquals(expected, f.bodyText(f.h.http.requests.last()))
    }

    @Test
    fun emptyOrderIdUsesPurchaseToken() {
        val f = PFix()
        f.purchases.track(testPurchase("", "pro.month", "tok-only", 4.5, "USD", true))
        assertEquals(s("tok-only"), f.events[0].params["transaction_id"])
        val t = f.bodyOf(f.h.http.requests.last())!!["transaction"] as JsonValue.Obj
        assertEquals(s(""), t["orderId"])
        assertEquals(s("tok-only"), t["purchaseToken"])
        assertEquals(JsonValue.Arr(listOf(s("tok-only"))), f.h.store.getJson(Purchases.SEEN_KEY))
        // The same token again is a duplicate, also after a restart.
        f.remake().track(testPurchase("", "pro.month", "tok-only", 4.5, "USD", true))
        assertEquals(1, f.subTruckRequests.size)
        assertEquals(2, f.events.size)
    }

    @Test
    fun orderIdWinsOverPurchaseToken() {
        val f = PFix()
        f.purchases.track(sub("GPA.7", "tok-7"))
        assertEquals(s("GPA.7"), f.events[0].params["transaction_id"])
        f.remake().track(sub("GPA.7", "other-token"))
        assertEquals("same order id is a duplicate", 1, f.subTruckRequests.size)
    }

    @Test
    fun bothKeysEmptyIsRejected() {
        val f = PFix()
        f.purchases.track(testPurchase("", "pro.month", "", 4.5, "USD", true))
        assertTrue(f.h.http.requests.isEmpty())
        assertTrue(f.events.isEmpty())
        assertEquals(0, f.queueCount)
        assertEquals(1, sink.warnings.size)
    }

    @Test
    fun nanRevenueIsRejected() {
        val f = PFix()
        f.purchases.track(testPurchase("GPA.1", "pro.month", "tok", Double.NaN, "USD", true))
        f.purchases.track(testPurchase("GPA.2", "pro.month", "tok", Double.NEGATIVE_INFINITY, "USD", true))
        assertTrue(f.h.http.requests.isEmpty())
        assertTrue(f.events.isEmpty())
        assertEquals(0, f.queueCount)
        assertEquals(2, sink.warnings.size)
    }

    @Test
    fun queueItemKeepsTheFullTransactionAndSwiftFields() {
        val f = PFix()
        f.purchases.track(testPurchase("GPA.1", "coins", "tok", 1.5, "EUR", false, "DE", "{}"))
        val item = ms.magnus.sdk.core.FileQueue(f.dir, 10_000).peek(1, Int.MAX_VALUE).single()
        val text = String(item.data, Charsets.UTF_8)
        assertTrue(text.startsWith("{\"currency\":\"EUR\",\"is_subscription\":false,\"revenue\":1.5,\"transaction\":{"))
    }
}
