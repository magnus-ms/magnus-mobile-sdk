package ms.magnus.sdk.core

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import java.io.File

/**
 * Tells when the SDK may use its files. With Direct Boot the credential-protected storage cannot be used
 * until the user first unlocks the device; a `directBootAware` app can start before that. Using the files then would
 * fail (identity would mint a new `idfm`, nothing could be queued), so nothing touches the storage until the gate
 * is open.
 */
internal interface StorageGate {
    /**
     * Called on the main thread. Runs [body] once, on the main thread, when the storage can be used: at once if it
     * already can.
     */
    fun whenAvailable(body: () -> Unit)

    companion object {
        /**
         * Open when [isUserUnlocked], or else when a probe file written into [directory] through `FileStore`'s own
         * write path reads back. A missing file (e.g. no `idfm` yet) is never taken as open. The
         * probe runs only while the user is locked (Direct Boot), so a failing disk cannot keep an unlocked device
         * closed.
         */
        fun forStorage(
            directory: File,
            isUserUnlocked: () -> Boolean,
            subscribe: (recheck: () -> Unit) -> (() -> Unit),
        ): StorageGate = RecheckingGate({ isUserUnlocked() || FileStore(directory).canReadAndWrite() }, subscribe)

        /**
         * The production gate. Subscribes on its own while it waits: an `ActivityLifecycleCallbacks` whose
         * `onActivityStarted` re-checks, and a runtime receiver for `ACTION_USER_UNLOCKED` (API 24+, not exported
         * on API 33+). Both are removed when the gate opens. `isUserUnlocked` is always true below API 24.
         */
        fun android(context: Context, directory: File): StorageGate {
            val appContext = context.applicationContext ?: context
            return forStorage(
                directory = directory,
                isUserUnlocked = { isUserUnlocked(appContext) },
                subscribe = { recheck -> subscribeToSignals(appContext, recheck) },
            )
        }

        private fun isUserUnlocked(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < 24) return true
            return try {
                val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
                um?.isUserUnlocked ?: true
            } catch (e: Exception) {
                Log.warn("gate: cannot read the user state: $e")
                false
            }
        }

        private fun subscribeToSignals(context: Context, recheck: () -> Unit): () -> Unit {
            val app = context as? Application
            val callbacks = object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) = recheck()
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                override fun onActivityResumed(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            }
            var callbacksRegistered = false
            try {
                if (app != null) {
                    app.registerActivityLifecycleCallbacks(callbacks)
                    callbacksRegistered = true
                }
            } catch (e: Exception) {
                Log.warn("gate: cannot watch activities: $e")
            }

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) = recheck()
            }
            var receiverRegistered = false
            if (Build.VERSION.SDK_INT >= 24) {
                try {
                    val filter = IntentFilter(Intent.ACTION_USER_UNLOCKED)
                    if (Build.VERSION.SDK_INT >= 33) {
                        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                    } else {
                        context.registerReceiver(receiver, filter)
                    }
                    receiverRegistered = true
                } catch (e: Exception) {
                    Log.warn("gate: cannot watch the unlock: $e")
                }
            }

            return {
                try {
                    if (callbacksRegistered) app?.unregisterActivityLifecycleCallbacks(callbacks)
                    if (receiverRegistered) context.unregisterReceiver(receiver)
                } catch (e: Exception) {
                    Log.warn("gate: cannot stop watching: $e")
                }
            }
        }
    }
}

/** No gate to wait for (tests, platforms without Direct Boot). */
internal class OpenStorageGate : StorageGate {
    override fun whenAvailable(body: () -> Unit) = body()
}

/**
 * Open when `check()` is true; otherwise `check()` runs again on every re-check signal until it is. Opens exactly
 * once, then removes its signal subscription. Main thread only (`check`, signals and `body`).
 *
 * `subscribe(recheck)` starts delivering signals (on the main thread) and returns the function that stops them. It
 * is called only when the first check fails, and the check runs once more right after it, so a signal between the
 * two is not missed. When the first check passes there is no subscription at all.
 */
internal class RecheckingGate(
    private val check: () -> Boolean,
    private val subscribe: (recheck: () -> Unit) -> (() -> Unit),
) : StorageGate {
    private var body: (() -> Unit)? = null
    private var unsubscribe: (() -> Unit)? = null
    private var opened = false

    override fun whenAvailable(body: () -> Unit) {
        if (this.body != null || opened) return
        this.body = body
        // Fast path: usually the storage is up, and subscribing (registerReceiver and the lifecycle callbacks are
        // binder IPC on the main thread) is then pure cost at every cold start.
        recheck()
        if (opened) return
        val stop = subscribe { recheck() }
        if (opened) {
            stop() // a signal during `subscribe` already opened the gate
        } else {
            unsubscribe = stop
            recheck() // closes the race: the storage may have come up between the first check and the subscription
            if (!opened) Log.debug("the storage cannot be used yet (Direct Boot): Magnus waits")
        }
    }

    private fun recheck() {
        val pending = body
        if (opened || pending == null) return
        val available = try {
            check()
        } catch (e: Exception) {
            Log.warn("gate: check failed: $e")
            false
        }
        if (!available) return
        opened = true
        body = null
        try {
            unsubscribe?.invoke()
        } catch (e: Exception) {
            Log.warn("gate: cannot stop watching: $e")
        }
        unsubscribe = null
        try {
            pending()
        } catch (e: Exception) {
            Log.warn("gate: body failed: $e")
        }
    }
}
