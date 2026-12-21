package ms.magnus.sdk.core

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import ms.magnus.sdk.mutator.RandomSource
import ms.magnus.sdk.mutator.SystemRandom
import java.io.File
import java.util.concurrent.ScheduledExecutorService

/**
 * What the SDK runs on (port of Swift's `MagnusEnvironment`). [system] in apps; tests substitute fakes
 * (`Magnus._startForTesting`). Every factory that takes `core` gets the one core executor of `Core`, so HTTP
 * completions, timers and lifecycle events all run on the same `ms.magnus.core` thread.
 *
 * Threads: [isMainProcess], [directory], [makeDevice], [makeHttp], [makeScheduler] and [makeLifecycle] are called on
 * the core thread; [makeGate] on the main thread. Constructing an environment does no I/O.
 */
internal class Environment(
    /** The storage directory: the key-value files and, in subdirectories, the durable queues. */
    val directory: () -> File,
    val makeHttp: (core: ScheduledExecutorService) -> HttpClient,
    val makeScheduler: (core: ScheduledExecutorService) -> Scheduler,
    /** Its callbacks must arrive on `core`. */
    val makeLifecycle: (core: ScheduledExecutorService) -> AppLifecycle,
    val makeDevice: (appVersion: String?) -> DeviceInfoProvider,
    val random: RandomSource,
    /** The gate over the storage directory; its `whenAvailable` body runs on the main thread. */
    val makeGate: (directory: File) -> StorageGate,
    /** Where `config` / `ready` callbacks and the storage gate run. */
    val mainThread: MainThread,
    /** Whether this is the app's main process, the only one the SDK runs in. A failure counts as the main process. */
    val isMainProcess: () -> Boolean,
    /**
     * Whether the platform trusts the certificates of the Magnus endpoints. They chain to ISRG Root X1, which Android
     * trusts from 7.1.1 (API 25); below that every request would fail, so the SDK runs in quiet mode instead.
     */
    val platformTrustsEndpoints: () -> Boolean = { true },
) {
    companion object {
        /** Android 7.1 (API 25): the first version that trusts ISRG Root X1 (Let's Encrypt). */
        const val MIN_SDK_TRUSTING_ENDPOINTS: Int = 25

        /**
         * The production environment over the application context. The network pool (`ms.magnus.net`, shared by
         * HTTP and the advertising id read) is created on first use, so a secondary process never creates it.
         */
        fun system(context: Context): Environment {
            val app = context.applicationContext ?: context
            val mainThread = SystemMainThread()
            val net = lazy { NetExecutor.create() }
            return Environment(
                directory = { storageDirectory(app) },
                makeHttp = { core -> HttpUrlConnectionClient(net.value, core) },
                makeScheduler = { core -> ExecutorScheduler(core) },
                makeLifecycle = { core ->
                    AndroidLifecycle(findApplication(app), mainThread, core, { ActivityCounter.installed })
                },
                makeDevice = { appVersion ->
                    AndroidDeviceInfo(app, appVersion, ReflectiveAdvertisingIdSource(), net.value)
                },
                random = SystemRandom(),
                makeGate = { directory -> StorageGate.android(app, directory) },
                mainThread = mainThread,
                isMainProcess = { ProcessInfo.isMainProcess(app) },
                platformTrustsEndpoints = { Build.VERSION.SDK_INT >= MIN_SDK_TRUSTING_ENDPOINTS },
            )
        }

        /**
         * `<noBackupFilesDir>/magnus` (excluded from backups by the system directory). `getNoBackupFilesDir` creates
         * its directory: call it on the core thread. Should it throw, the same path is built from `dataDir`.
         */
        private fun storageDirectory(context: Context): File {
            return try {
                FileStore.defaultDirectory(context)
            } catch (e: Exception) {
                Log.warn("storage: noBackupFilesDir unavailable ($e), using the data directory's no_backup")
                FileStore.directoryIn(File(context.applicationInfo.dataDir, "no_backup"))
            }
        }

        /** The Application behind [context], unwrapping `ContextWrapper`s; null if there is none. */
        private fun findApplication(context: Context): Application? {
            var c: Context? = context
            var depth = 0
            while (c != null && depth < 16) {
                if (c is Application) return c
                c = (c as? ContextWrapper)?.baseContext
                depth += 1
            }
            return null
        }
    }
}
