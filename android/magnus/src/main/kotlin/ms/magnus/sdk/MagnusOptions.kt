package ms.magnus.sdk


/**
 * Options of `Magnus.start`, built with [Builder]: `new MagnusOptions.Builder().remoteConfig(...).debug(true).build()`.
 *
 * - [remoteConfig]: remote config and A/B experiments (Mutator). `null`: Mutator does not run and `config` gives an
 *   empty config with source `DEFAULTS`.
 * - [attributionTimeoutMs]: how long the first config request waits for `setAttribution` while no attribution was
 *   ever stored (once per install). `0`: no wait.
 * - [mmpIdTimeoutMs]: how long the first EvTruck send waits for `setAdjustId` / `setAppsFlyerId` while neither id is
 *   stored. `0`: no wait. Apps with an MMP SDK are advised to use `8000`, as the React Native SDK does.
 * - [appVersion]: the app version sent with every request. `null`: the package's `versionName`.
 * - [debug]: debug messages in Logcat (tag `Magnus`). Warnings are always logged.
 */
public class MagnusOptions private constructor(
    public val remoteConfig: RemoteConfigOptions?,
    public val attributionTimeoutMs: Long,
    public val mmpIdTimeoutMs: Long,
    public val appVersion: String?,
    public val debug: Boolean,
) {
    /** The only way to build [MagnusOptions]: every value starts at its default (`null`, `0`, `false`). */
    public class Builder {
        private var remoteConfig: RemoteConfigOptions? = null
        private var attributionTimeoutMs: Long = 0
        private var mmpIdTimeoutMs: Long = 0
        private var appVersion: String? = null
        private var debug: Boolean = false

        public fun remoteConfig(value: RemoteConfigOptions?): Builder {
            remoteConfig = value
            return this
        }

        public fun attributionTimeoutMs(value: Long): Builder {
            attributionTimeoutMs = value
            return this
        }

        public fun mmpIdTimeoutMs(value: Long): Builder {
            mmpIdTimeoutMs = value
            return this
        }

        public fun appVersion(value: String?): Builder {
            appVersion = value
            return this
        }

        public fun debug(value: Boolean): Builder {
            debug = value
            return this
        }

        public fun build(): MagnusOptions =
            MagnusOptions(remoteConfig, attributionTimeoutMs, mmpIdTimeoutMs, appVersion, debug)
    }
}

/**
 * What `Magnus.ready` hands to the app once the identifier and the session are known.
 *
 * - [idfm]: the Magnus device id, a lowercase UUID, created on the first `start` and never changed.
 * - [sessionNumber]: the number of this session (from 1); `0` in quiet mode (empty token), where no session is counted.
 */
public class ReadyInfo internal constructor(public val idfm: String, public val sessionNumber: Int) {
    override fun toString(): String = "ReadyInfo(idfm=$idfm, sessionNumber=$sessionNumber)"
}
