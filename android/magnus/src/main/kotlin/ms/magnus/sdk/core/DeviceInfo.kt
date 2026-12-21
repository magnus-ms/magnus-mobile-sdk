package ms.magnus.sdk.core

import java.util.Locale

internal interface DeviceInfoProvider {
    /** Advertising id, `""` when not available (or not read yet). */
    fun idfa(): String

    fun idfv(): String

    /** Keys: app_version, os_version, device_type, device_vendor, device_model, device_vid, device_locale, device_country. */
    val props: Map<String, String>

    /** Starts an asynchronous read of the advertising id; [idfa] returns the result once it completes. */
    fun refreshAdvertisingId()
}

/** Splits a BCP 47 tag such as `en-US`, `zh-Hans-CN`, `es-419` into language and region. */
internal object DeviceLocale {
    class Parts(val language: String, val country: String)

    fun split(tag: String?, fallbackRegion: String): Parts {
        if (tag.isNullOrEmpty()) return Parts("", fallbackRegion)
        val parts = tag.split('-', '_').filter { it.isNotEmpty() }
        val language = parts.firstOrNull() ?: ""
        for (p in parts.drop(1)) {
            val alpha2 = p.length == 2 && p.all { it.isLetter() }
            val num3 = p.length == 3 && p.all { it.isDigit() }
            if (alpha2 || num3) return Parts(language, p.uppercase(Locale.ROOT))
        }
        return Parts(language, fallbackRegion)
    }
}
