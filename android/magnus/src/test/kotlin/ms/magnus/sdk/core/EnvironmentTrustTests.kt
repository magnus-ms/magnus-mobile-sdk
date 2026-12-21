package ms.magnus.sdk.core

import android.content.Context
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Android trusts ISRG Root X1 (the endpoints' root) from API 25; below that the SDK must run quiet. */
@RunWith(RobolectricTestRunner::class)
class EnvironmentTrustTests {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    @Config(sdk = [24])
    fun api24DoesNotTrustTheEndpoints() {
        assertFalse(Environment.system(context).platformTrustsEndpoints())
    }

    @Test
    @Config(sdk = [25])
    fun api25TrustsTheEndpoints() {
        assertTrue(Environment.system(context).platformTrustsEndpoints())
    }
}
