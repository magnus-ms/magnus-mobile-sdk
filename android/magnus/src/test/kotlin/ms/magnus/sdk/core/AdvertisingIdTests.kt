package ms.magnus.sdk.core

import android.content.Context
import ms.magnus.sdk.support.CapturingLogSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Stand-ins for the Play Services classes, found by name through reflection. */
object FakeAdsClient {
    @Volatile var id: String? = null
    @Volatile var limited = false
    @Volatile var failure: Throwable? = null

    @JvmStatic
    fun getAdvertisingIdInfo(context: Context): FakeAdsInfo {
        failure?.let { throw it }
        return FakeAdsInfo(id, limited)
    }
}

class FakeAdsInfo(private val id: String?, private val limited: Boolean) {
    fun isLimitAdTrackingEnabled(): Boolean = limited
    fun getId(): String? = id
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdvertisingIdTests {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val source = ReflectiveAdvertisingIdSource(FakeAdsClient::class.java.name)

    @After
    fun reset() {
        FakeAdsClient.id = null; FakeAdsClient.limited = false; FakeAdsClient.failure = null
    }

    @Test
    fun missingClassReadsEmpty() {
        assertEquals("", ReflectiveAdvertisingIdSource().read(context))
        assertEquals("", ReflectiveAdvertisingIdSource("no.such.Client").read(context))
    }

    @Test
    fun normalIdIsReturned() {
        FakeAdsClient.id = "11111111-2222-3333-4444-555555555555"
        assertEquals("11111111-2222-3333-4444-555555555555", source.read(context))
    }

    @Test
    fun limitAdTrackingReadsEmpty() {
        FakeAdsClient.id = "11111111-2222-3333-4444-555555555555"; FakeAdsClient.limited = true
        assertEquals("", source.read(context))
    }

    @Test
    fun zerosNullAndEmptyReadEmpty() {
        FakeAdsClient.id = "00000000-0000-0000-0000-000000000000"
        assertEquals("", source.read(context))
        FakeAdsClient.id = null
        assertEquals("", source.read(context))
        FakeAdsClient.id = ""
        assertEquals("", source.read(context))
    }

    @Test
    fun anyThrowableReadsEmpty() {
        FakeAdsClient.failure = IllegalStateException("boom")
        assertEquals("", source.read(context))
        FakeAdsClient.failure = NoClassDefFoundError("x")
        assertEquals("", source.read(context))
    }

    @Test
    fun methodMissingReadsEmpty() {
        assertEquals("", ReflectiveAdvertisingIdSource(String::class.java.name).read(context))
    }

    @Test
    fun idArrivesAfterRefreshAndIsEmptyBefore() {
        val queue = ArrayList<Runnable>()
        val executor = Executor { queue.add(it) }
        val info = AndroidDeviceInfo(context, "1.0", source, executor)
        FakeAdsClient.id = "11111111-2222-3333-4444-555555555555"
        assertEquals("", info.idfa())
        info.refreshAdvertisingId()
        assertEquals("", info.idfa())
        queue.forEach { it.run() }
        assertEquals("11111111-2222-3333-4444-555555555555", info.idfa())
    }

    @Test
    fun refreshOnARealThreadLeavesMainThread() {
        val latch = CountDownLatch(1)
        var thread: Thread? = null
        val src = object : AdvertisingIdSource {
            override fun read(context: Context): String {
                thread = Thread.currentThread()
                latch.countDown()
                return "abc"
            }
        }
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val info = AndroidDeviceInfo(context, "1.0", src, pool)
            info.refreshAdvertisingId()
            assertEquals(true, latch.await(5, TimeUnit.SECONDS))
            assertEquals(false, thread === Thread.currentThread())
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun rejectedExecutorIsWarningNotCrash() {
        val sink = CapturingLogSink()
        val old = Log.sink
        Log.sink = sink
        try {
            val executor = Executor { throw java.util.concurrent.RejectedExecutionException("down") }
            AndroidDeviceInfo(context, "1.0", source, executor).refreshAdvertisingId()
            assertEquals(1, sink.warnings.size)
        } finally {
            Log.sink = old
        }
    }
}
