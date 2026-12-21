package ms.magnus.sdk.core

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File

/**
 * The SDK runs only in the app's main process. A second process (`android:process=":remote"`) runs
 * `Application.onCreate`, and so `Magnus.start`, too; it must not create a second `idfm` nor write to the same files.
 */
internal object ProcessInfo {
    /**
     * Whether [processName] is the app's main process: the one named by `applicationInfo.processName` (the package
     * name unless `<application android:process>` renames it). A name that cannot be read (null or empty) counts as
     * the main process. Reads `/proc/self/cmdline` below API 28: call it off the main thread.
     */
    fun isMainProcess(context: Context, processName: String? = currentProcessName()): Boolean {
        if (processName.isNullOrEmpty()) return true
        val main = try {
            context.applicationInfo?.processName ?: context.packageName
        } catch (e: Exception) {
            Log.warn("process: cannot read the main process name: $e")
            null
        }
        if (main.isNullOrEmpty()) return true
        return processName == main
    }

    /** `Application.getProcessName()` on API 28+, else `/proc/self/cmdline`; null when it cannot be read. */
    fun currentProcessName(): String? {
        return try {
            if (Build.VERSION.SDK_INT >= 28) {
                Application.getProcessName()
            } else {
                parseCmdline(File("/proc/self/cmdline").readBytes())
            }
        } catch (e: Exception) {
            Log.debug("process: cannot read the process name: $e")
            null
        }
    }

    /** The process name in `/proc/self/cmdline`: the bytes up to the first NUL, trimmed; null when empty. */
    fun parseCmdline(bytes: ByteArray): String? {
        var end = 0
        while (end < bytes.size && bytes[end] != 0.toByte()) end++
        val name = String(bytes, 0, end, Charsets.UTF_8).trim()
        return if (name.isEmpty()) null else name
    }
}
