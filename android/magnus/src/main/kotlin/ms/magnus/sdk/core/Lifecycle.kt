package ms.magnus.sdk.core

/**
 * App foreground/background events, delivered on the core thread.
 * `onForeground(first)` is called with `first == true` exactly once per process (the first time the app is
 * visible), `false` on every later return to the foreground. Launches without UI never produce a foreground event.
 */
internal interface AppLifecycle {
    var onForeground: ((first: Boolean) -> Unit)?

    /** Runs on the core thread. Call `done` when the work started for the background has finished. */
    var onBackground: ((done: () -> Unit) -> Unit)?

    /** Begins observing; also reports an app that is already visible. Idempotent. */
    fun start()
}
