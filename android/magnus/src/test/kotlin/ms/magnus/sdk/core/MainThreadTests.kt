package ms.magnus.sdk.core

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainThreadTests {
    @Test
    fun systemMainThreadPostsToTheMainLooper() {
        val seen = ArrayList<Thread>()
        val order = ArrayList<Int>()
        shadowOf(Looper.getMainLooper()).pause()
        val main = SystemMainThread()
        main.post(Runnable { order.add(1); seen.add(Thread.currentThread()) })
        main.post(Runnable { order.add(2) })
        assertTrue(order.isEmpty())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(1, 2), order)
        assertEquals(Looper.getMainLooper().thread, seen[0])
    }

    @Test
    fun postFromAnotherThreadReachesTheMainLooper() {
        val main = SystemMainThread()
        val ran = CountDownLatch(1)
        val t = Thread { main.post(Runnable { ran.countDown() }) }
        t.start(); t.join()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ran.await(5, TimeUnit.SECONDS))
    }
}
