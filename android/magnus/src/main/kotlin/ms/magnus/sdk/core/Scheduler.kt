package ms.magnus.sdk.core

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal interface Cancellable {
    fun cancel()
}

internal interface Scheduler {
    /** Milliseconds since 1970. */
    fun now(): Double

    /** Runs [work] on the SDK's core thread after [seconds]. */
    fun after(seconds: Double, work: () -> Unit): Cancellable
}

/** The SDK's core thread: one daemon thread named `ms.magnus.core`, so all state lives on it. */
internal object CoreExecutor {
    const val THREAD_NAME = "ms.magnus.core"

    fun create(): ScheduledExecutorService {
        val factory = ThreadFactory { r ->
            val t = Thread(r, THREAD_NAME)
            t.isDaemon = true
            t
        }
        val executor = ScheduledThreadPoolExecutor(1, factory)
        executor.removeOnCancelPolicy = true
        return executor
    }

    /**
     * Wraps [block] so that anything it throws, an `Error` such as `NoSuchMethodError` from an old stdlib included, is
     * logged and swallowed. A task that throws would otherwise die silently (and cancel a periodic one). Use it for
     * every submission, periodic ones included.
     */
    fun wrap(block: () -> Unit): Runnable = Runnable {
        try {
            block()
        } catch (e: Throwable) {
            Log.warn("core task failed: ${e.javaClass.name}: ${e.message}")
        }
    }

    /** Submits [block] wrapped by [wrap]. A rejected submission (executor shut down) is a warning, not a crash. */
    fun run(executor: ScheduledExecutorService, block: () -> Unit) {
        try {
            executor.execute(wrap(block))
        } catch (e: RejectedExecutionException) {
            Log.warn("core task rejected: $e")
        }
    }
}

/** Runs work on the core executor. */
internal class ExecutorScheduler(private val executor: ScheduledExecutorService) : Scheduler {
    override fun now(): Double = System.currentTimeMillis().toDouble()

    override fun after(seconds: Double, work: () -> Unit): Cancellable {
        val millis = if (seconds > 0) (seconds * 1000).toLong() else 0L
        val future: ScheduledFuture<*>? = try {
            executor.schedule(CoreExecutor.wrap(work), millis, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            Log.warn("core task rejected: $e")
            null
        }
        return object : Cancellable {
            override fun cancel() {
                future?.cancel(false)
            }
        }
    }
}
