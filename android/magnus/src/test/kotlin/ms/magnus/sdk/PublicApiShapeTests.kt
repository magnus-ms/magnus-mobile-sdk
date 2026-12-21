package ms.magnus.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The binary shape of the public API: input types are built by builders only, so a field can be added later. */
class PublicApiShapeTests {
    @Test
    fun inputTypesHaveNoPublicConstructors() {
        // `getConstructors` lists the public ones only; Kotlin's accessor for the nested builder is synthetic.
        for (cls in listOf(MagnusOptions::class.java, RemoteConfigOptions::class.java, MagnusPurchase::class.java)) {
            val open = cls.constructors.filter { !it.isSynthetic }
            assertEquals("${cls.simpleName} public constructors: $open", 0, open.size)
        }
    }

    @Test
    fun purchaseBuilderNormalisesNulls() {
        val p = MagnusPurchase.Builder("pro.month", 9.99, "USD", true, "tok")
            .orderId(null)
            .countryCode(null)
            .originalJson(null)
            .build()
        assertEquals("", p.orderId)
        assertEquals("tok", p.purchaseToken)
        assertEquals("", p.countryCode)
        assertEquals("", p.originalJson)
        assertEquals("pro.month", p.productId)
        assertEquals(9.99, p.revenue, 0.0)
        assertEquals("USD", p.currency)
        assertTrue(p.isSubscription)
    }
}
