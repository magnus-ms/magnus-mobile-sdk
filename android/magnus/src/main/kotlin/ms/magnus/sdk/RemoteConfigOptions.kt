package ms.magnus.sdk

import ms.magnus.sdk.core.JavaNull
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.Log

/**
 * The `remoteConfig` option of `Magnus.start`. Without it Mutator does not run and the config is empty.
 *
 * [defaults] are the app's default values. Only these keys can be read from the config, coerced to the defaults'
 * types. Values must be JSON-compatible (strings, numbers, booleans, `null`, lists, maps with string keys); anything
 * else, or `null` defaults from Java, disables Mutator as if the option were missing.
 *
 * [timeoutMs] is how long the first session waits for the network when there is no fresh cache. It is counted from
 * the later of the session start (the first foreground) and the sending of the request: a request sent at `start`
 * during a background launch still gets the full wait once the user opens the app. [ttlMs] is how long a fetched
 * config stays fresh.
 */
public class RemoteConfigOptions private constructor(
    public val defaults: Map<String, Any?>,
    public val timeoutMs: Long,
    public val ttlMs: Long,
) {
    /** The only way to build [RemoteConfigOptions]: `RemoteConfigOptions.Builder(defaults).timeoutMs(2000).build()`. */
    public class Builder(private val defaults: Map<String, Any?>) {
        private var timeoutMs: Long = 3_000
        private var ttlMs: Long = 3_600_000

        public fun timeoutMs(value: Long): Builder {
            timeoutMs = value
            return this
        }

        public fun ttlMs(value: Long): Builder {
            ttlMs = value
            return this
        }

        public fun build(): RemoteConfigOptions = RemoteConfigOptions(defaults, timeoutMs, ttlMs)
    }

    /**
     * A copy whose defaults are converted to JSON values now, on the calling thread: `Magnus.start` takes it before
     * leaving the app's thread. After that the SDK never reads the app's map (nor the lists and maps inside it)
     * again, so an app that keeps changing it cannot make the conversion on the core thread fail with a
     * `ConcurrentModificationException`, which would count as defaults that are not JSON: a silently disabled Mutator.
     * A shallow copy would still share the nested collections. Defaults that are not JSON (or that changed under the
     * conversion) keep a marker that is not JSON either, so the copy still disables Mutator with the same warning.
     */
    internal fun snapshot(): RemoteConfigOptions {
        // Null defaults (from Java) hold nothing to copy; RemoteConfig turns Mutator off for them.
        if (JavaNull.isNull(defaults)) return this
        val converted = try {
            JsonValue.fromAny(defaults)
        } catch (e: Exception) {
            Log.warn("Mutator: remoteConfig defaults changed while being read: $e")
            null
        }
        val frozen: Map<String, Any?> = (converted as? JsonValue.Obj)?.value ?: notJsonDefaults()
        return RemoteConfigOptions(frozen, timeoutMs, ttlMs)
    }

    /** Why the defaults cannot be used (Mutator is then disabled), for the warning. */
    internal fun unusableDefaults(): String =
        if (JavaNull.isNull(defaults)) "are null" else "contain values that are not JSON"

    /** A value `JsonValue.fromAny` rejects: defaults that are not JSON still disable Mutator after the copy. */
    private fun notJsonDefaults(): Map<String, Any?> = mapOf("" to Any())
}
