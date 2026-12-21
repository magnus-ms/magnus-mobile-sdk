package ms.magnus.sdk.core

import android.os.Handler
import android.os.Looper

/** Posts work to the application's main thread. Tests replace it with a synchronous or queued one. */
internal interface MainThread {
    fun post(runnable: Runnable)
}

internal class SystemMainThread : MainThread {
    private val handler = Handler(Looper.getMainLooper())

    override fun post(runnable: Runnable) {
        handler.post(runnable)
    }
}
