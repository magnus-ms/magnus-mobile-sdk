package ms.magnus.sdk.core

/** Where SDK log lines go. Tests swap it; the system one writes to `android.util.Log` with tag `Magnus`. */
internal interface LogSink {
    fun warn(message: String)
    fun debug(message: String)
}

internal object SystemLogSink : LogSink {
    private const val TAG = "Magnus"

    override fun warn(message: String) {
        android.util.Log.w(TAG, message)
    }

    override fun debug(message: String) {
        android.util.Log.d(TAG, message)
    }
}

/** SDK logging. `warn` always logs; `debug` only when [debugEnabled]. Never throws, whatever the sink does. */
internal object Log {
    /** Set by `start` on the caller's thread and read by every thread that logs. */
    @Volatile
    var debugEnabled: Boolean = false

    @Volatile
    var sink: LogSink = SystemLogSink

    fun warn(message: String) {
        try {
            sink.warn(message)
        } catch (e: Exception) {
            // Logging must never take the SDK down.
        }
    }

    fun debug(message: String) {
        if (!debugEnabled) return
        try {
            sink.debug(message)
        } catch (e: Exception) {
            // See warn.
        }
    }
}
