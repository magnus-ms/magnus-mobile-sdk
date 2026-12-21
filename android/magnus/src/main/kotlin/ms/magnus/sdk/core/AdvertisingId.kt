package ms.magnus.sdk.core

import android.content.Context

/** Reads the Google advertising id. Blocking: call it off the main thread. */
internal interface AdvertisingIdSource {
    /** `""` when there is no usable id. Never throws. */
    fun read(context: Context): String
}

/**
 * Reads the id through reflection on `AdvertisingIdClient`, so the SDK has no dependency on Play Services.
 * The result is `""` if the class is missing, limit-ad-tracking is on, the id is null, empty or all zeros, or
 * anything throws (a `LinkageError` included).
 */
internal class ReflectiveAdvertisingIdSource(
    private val className: String = DEFAULT_CLASS,
) : AdvertisingIdSource {
    override fun read(context: Context): String {
        return try {
            val client = Class.forName(className)
            val info = client.getMethod("getAdvertisingIdInfo", Context::class.java).invoke(null, context)
                ?: return ""
            val infoClass = info.javaClass
            val limited = infoClass.getMethod("isLimitAdTrackingEnabled").invoke(info) as? Boolean ?: true
            if (limited) return ""
            val id = infoClass.getMethod("getId").invoke(info) as? String
            if (id.isNullOrEmpty() || id == ZEROS) "" else id
        } catch (e: Throwable) {
            Log.debug("advertising id unavailable: $e")
            ""
        }
    }

    companion object {
        const val DEFAULT_CLASS = "com.google.android.gms.ads.identifier.AdvertisingIdClient"
        private const val ZEROS = "00000000-0000-0000-0000-000000000000"
    }
}
