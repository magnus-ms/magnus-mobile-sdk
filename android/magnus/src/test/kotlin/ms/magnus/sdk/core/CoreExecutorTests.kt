package ms.magnus.sdk.core

import ms.magnus.sdk.support.CapturingLogSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CoreExecutorTests {
    private val savedSink = Log.sink
    private val executor = CoreExecutor.create()

    @After
    fun cleanup() {
        executor.shutdownNow()
        Log.sink = savedSink
    }

    @Test
    fun threadIsDaemonNamedAndSingle() {
        val names = java.util.Collections.synchronizedSet(HashSet<String>())
        val daemon = java.util.concurrent.atomic.AtomicBoolean(false)
        val latch = CountDownLatch(3)
        repeat(3) {
            CoreExecutor.run(executor) {
                names.add(Thread.currentThread().name)
                daemon.set(Thread.currentThread().isDaemon)
                latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(setOf("ms.magnus.core"), names)
        assertTrue(daemon.get())
    }

    @Test
    fun exceptionInTaskKeepsCoreAlive() {
        val sink = CapturingLogSink()
        Log.sink = sink
        CoreExecutor.run(executor) { throw IOException("disk") }
        CoreExecutor.run(executor) { throw SecurityException("system") }
        val next = CountDownLatch(1)
        CoreExecutor.run(executor) { next.countDown() }
        assertTrue(next.await(5, TimeUnit.SECONDS))
        assertTrue(sink.warnings.any { it.contains("disk") })
        assertTrue(sink.warnings.any { it.contains("system") })
    }

    @Test
    fun errorInTaskIsLoggedAndKeepsCoreAlive() {
        val sink = CapturingLogSink()
        Log.sink = sink
        CoreExecutor.run(executor) { throw NoSuchMethodError("kotlin.text.Foo.bar") }
        val next = CountDownLatch(1)
        CoreExecutor.run(executor) { next.countDown() }
        assertTrue(next.await(5, TimeUnit.SECONDS))
        assertTrue(sink.warnings.any { it.contains("java.lang.NoSuchMethodError") && it.contains("kotlin.text.Foo.bar") })
    }

    @Test
    fun periodicTaskKeepsTickingAfterAnException() {
        Log.sink = CapturingLogSink()
        val ticks = AtomicInteger(0)
        val enough = CountDownLatch(4)
        val future = executor.scheduleWithFixedDelay(CoreExecutor.wrap {
            ticks.incrementAndGet()
            enough.countDown()
            throw IOException("every time")
        }, 0, 5, TimeUnit.MILLISECONDS)
        assertTrue(enough.await(5, TimeUnit.SECONDS))
        assertTrue(!future.isDone)
        future.cancel(false)
    }

    @Test
    fun runAfterShutdownDoesNotThrow() {
        Log.sink = CapturingLogSink()
        executor.shutdownNow()
        CoreExecutor.run(executor) { }
    }

    @Test
    fun schedulerRunsAfterDelayAndCancels() {
        val scheduler = ExecutorScheduler(executor)
        assertTrue(Math.abs(scheduler.now() - System.currentTimeMillis()) < 1000)
        val ran = CountDownLatch(1)
        val cancelledRan = AtomicInteger(0)
        scheduler.after(0.01) { ran.countDown() }
        scheduler.after(0.05) { cancelledRan.incrementAndGet() }.cancel()
        assertTrue(ran.await(5, TimeUnit.SECONDS))
        Thread.sleep(150)
        assertEquals(0, cancelledRan.get())
    }

    @Test
    fun schedulerSurvivesAThrowingTask() {
        Log.sink = CapturingLogSink()
        val scheduler = ExecutorScheduler(executor)
        scheduler.after(0.0) { throw IOException("boom") }
        val ran = CountDownLatch(1)
        scheduler.after(0.01) { ran.countDown() }
        assertTrue(ran.await(5, TimeUnit.SECONDS))
    }
}
