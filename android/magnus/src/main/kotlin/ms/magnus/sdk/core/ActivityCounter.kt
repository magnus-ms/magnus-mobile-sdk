package ms.magnus.sdk.core

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Process-wide count of started Activities. Installed by [MagnusLifecycleProvider] when the
 * process starts, so it sees every Activity, including one whose start is still pending when `Magnus.start`
 * runs. Main thread only.
 *
 * Activities are tracked by identity, and a reference is held only between their start and stop. Foreground is reported when the first Activity starts, background when
 * the last one stops. A stop with `isChangingConfigurations` (a rotation) reports nothing, and neither does the
 * restart that follows it. If no start follows by the time the main thread has handled that message (the relaunched
 * instance finished in `onCreate`), the background is reported then.
 */
internal class ActivityCounter(
    private val mainThread: MainThread = SystemMainThread(),
) : Application.ActivityLifecycleCallbacks {
    interface Listener {
        fun onForeground()
        fun onBackground()
    }

    private val started: MutableSet<Activity> = Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>())
    private val listeners = ArrayList<Listener>()
    private var restartExpected = false

    /** Stands in for one started Activity in the fallback; see [seedPlaceholder]. */
    private var placeholder = false

    /** True while at least one Activity is started (or about to be again after a rotation). */
    val isForeground: Boolean get() = started.isNotEmpty() || restartExpected || placeholder

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    /**
     * Fallback only (the provider was removed): counts an Activity that started before we looked. It is replaced by
     * the first Activity start we see, or dropped by the first stop of an Activity whose start we never saw, so
     * the count cannot stay above zero for good.
     */
    fun seedPlaceholder() {
        if (isForeground) return
        placeholder = true
        notify { it.onForeground() }
    }

    override fun onActivityStarted(activity: Activity) {
        try {
            val wasForeground = isForeground
            started.add(activity)
            placeholder = false
            val restart = restartExpected
            restartExpected = false
            if (!wasForeground && !restart) notify { it.onForeground() }
        } catch (e: Exception) {
            Log.warn("activity counter failed: $e")
        }
    }

    override fun onActivityStopped(activity: Activity) {
        try {
            val tracked = started.remove(activity)
            if (!tracked) {
                if (placeholder) {
                    placeholder = false
                    if (started.isEmpty()) notify { it.onBackground() }
                }
                return
            }
            if (started.isEmpty() && !placeholder) {
                if (activity.isChangingConfigurations) {
                    restartExpected = true
                    postOrphanCheck()
                } else {
                    restartExpected = false
                    notify { it.onBackground() }
                }
            }
        } catch (e: Exception) {
            Log.warn("activity counter failed: $e")
        }
    }

    /**
     * After a rotation stop: a relaunch starts its new instance within the same main-thread message, so by the time
     * this runs a start has cleared [restartExpected]. If it did not (the relaunched instance called `finish()`),
     * the app is in the background.
     */
    private fun postOrphanCheck() {
        mainThread.post(
            Runnable {
                try {
                    if (restartExpected && started.isEmpty() && !placeholder) {
                        restartExpected = false
                        notify { it.onBackground() }
                    }
                } catch (e: Exception) {
                    Log.warn("activity counter failed: $e")
                }
            },
        )
    }

    private fun notify(call: (Listener) -> Unit) {
        for (l in ArrayList(listeners)) {
            try {
                call(l)
            } catch (e: Exception) {
                Log.warn("activity counter listener failed: $e")
            }
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}

    companion object {
        /** The counter of this process; `null` until [MagnusLifecycleProvider] (or a test) installs one. */
        @Volatile
        var installed: ActivityCounter? = null
            private set

        /** Creates the process counter and registers it on [application]. Returns it, or `null` on failure. */
        fun install(application: Application?): ActivityCounter? {
            if (application == null) return null
            return try {
                val counter = ActivityCounter()
                application.registerActivityLifecycleCallbacks(counter)
                installed = counter
                counter
            } catch (e: Exception) {
                Log.warn("activity counter not installed: $e")
                null
            }
        }
    }
}
