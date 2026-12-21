package ms.magnus.sdk.core

import android.app.ActivityManager
import android.app.Application
import android.os.Process
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [AppLifecycle] over the process-wide [ActivityCounter], which [MagnusLifecycleProvider] installs
 * at process start. [start] posts one runnable to the main thread that attaches to it: if an Activity is already
 * started, `onForeground(first = true)` follows at once, otherwise the next Activity start gives it. Only the
 * empty to non-empty and non-empty to empty transitions are forwarded, to [coreExecutor] through
 * [CoreExecutor.wrap]. A rotation reports nothing. `first` is true exactly once per process. There is no
 * background task on Android: `done` is a no-op.
 *
 * Fallback, only when the provider was removed (no counter installed): a counter is registered at [start] and one
 * warning says the lifecycle is approximate. An app that is visible then (the narrow bar of [isForegroundUi]) is
 * counted as one placeholder Activity, dropped by the first Activity start or unseen stop, so the count cannot
 * stay above zero for good. Launches without UI never produce a foreground when the provider is present.
 */
internal class AndroidLifecycle(
    private val application: Application?,
    private val mainThread: MainThread,
    private val coreExecutor: Executor,
    private val counterSource: () -> ActivityCounter? = { ActivityCounter.installed },
    private val isAppVisible: () -> Boolean = { defaultIsAppVisible() },
) : AppLifecycle {
    @Volatile
    override var onForeground: ((first: Boolean) -> Unit)? = null

    @Volatile
    override var onBackground: ((done: () -> Unit) -> Unit)? = null

    private val started = AtomicBoolean(false)

    // Main thread only.
    private var seenForeground = false

    override fun start() {
        if (!started.compareAndSet(false, true)) return
        mainThread.post(
            Runnable {
                try {
                    attach()
                } catch (e: Exception) {
                    Log.warn("lifecycle start failed: $e")
                }
            },
        )
    }

    private fun attach() {
        // Read here, on main: a `Magnus.start` from `Application.attachBaseContext` runs before providers install.
        val counter = counterSource()
        val listener = object : ActivityCounter.Listener {
            override fun onForeground() = foreground()
            override fun onBackground() = background()
        }
        if (counter != null) {
            counter.addListener(listener)
            if (counter.isForeground) foreground()
            return
        }
        val app = application
        if (app == null) {
            Log.warn("MagnusLifecycleProvider is missing and the context has no Application: no session can begin")
            return
        }
        Log.warn("MagnusLifecycleProvider is missing: the app lifecycle is approximate")
        val own = ActivityCounter(mainThread)
        app.registerActivityLifecycleCallbacks(own)
        own.addListener(listener)
        val visible = try {
            isAppVisible()
        } catch (e: Exception) {
            false
        }
        if (visible) own.seedPlaceholder()
    }

    private fun foreground() {
        val first = !seenForeground
        seenForeground = true
        deliver { onForeground?.invoke(first) }
    }

    private fun background() {
        deliver { onBackground?.invoke { } }
    }

    private fun deliver(block: () -> Unit) {
        try {
            coreExecutor.execute(CoreExecutor.wrap(block))
        } catch (e: RejectedExecutionException) {
            Log.warn("lifecycle event rejected: $e")
        }
    }

    companion object {
        /**
         * The narrow bar: this process, importance FOREGROUND (not a foreground service, which is 125, nor
         * BOUND_TOP 100 with a reason code), and no reason code. A visible Activity gives exactly this.
         */
        fun isForegroundUi(info: ActivityManager.RunningAppProcessInfo, myPid: Int): Boolean =
            info.pid == myPid &&
                info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND &&
                info.importanceReasonCode == ActivityManager.RunningAppProcessInfo.REASON_UNKNOWN

        fun defaultIsAppVisible(): Boolean {
            return try {
                val info = ActivityManager.RunningAppProcessInfo()
                ActivityManager.getMyMemoryState(info)
                isForegroundUi(info, Process.myPid())
            } catch (e: Exception) {
                false
            }
        }
    }
}
