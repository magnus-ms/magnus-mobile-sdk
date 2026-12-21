package ms.magnus.sdk.core

import ms.magnus.sdk.support.CapturingLogSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class LogTests {
    private val savedSink = Log.sink

    @After
    fun restore() {
        Log.debugEnabled = false
        Log.sink = savedSink
    }

    @Test
    fun debugFlagCanBeUsedFromManyThreads() {
        val start = CountDownLatch(1)
        val threads = (0 until 8).map { t ->
            thread {
                start.await()
                for (i in 0 until 2000) {
                    if ((i + t) % 2 == 0) Log.debugEnabled = i % 4 == 0 else Log.debugEnabled
                }
            }
        }
        start.countDown()
        threads.forEach { it.join() }
        Log.debugEnabled = true
        assertTrue(Log.debugEnabled)
        Log.debugEnabled = false
        assertFalse(Log.debugEnabled)
    }

    @Test
    fun warningsAlwaysLogDebugOnlyWhenEnabled() {
        val sink = CapturingLogSink()
        Log.sink = sink
        Log.debugEnabled = false
        Log.warn("w1")
        Log.debug("d1")
        Log.debugEnabled = true
        Log.debug("d2")
        assertEquals(listOf("w1"), sink.warnings)
        assertEquals(listOf("d2"), sink.debugs)
    }

    @Test
    fun aThrowingSinkDoesNotEscape() {
        Log.sink = object : LogSink {
            override fun warn(message: String) = throw IllegalStateException("x")
            override fun debug(message: String) = throw IllegalStateException("x")
        }
        Log.debugEnabled = true
        Log.warn("a")
        Log.debug("b")
    }
}
