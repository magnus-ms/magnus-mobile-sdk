package ms.magnus.sdk.core

import android.content.Context
import android.os.Build
import android.os.LocaleList
import android.provider.Settings
import java.util.Locale
import java.util.concurrent.Executor

/**
 * Device values from the Android system; a `null` or an exception from the system gives `""`. The app version (a
 * package manager IPC when [appVersion] is not given) and `ANDROID_ID` (a settings provider query) are read once, at
 * construction, like Swift's snapshot in init; the other values are cheap and read when asked. Build it and
 * read it on the core thread, never on main. [idfa] is the last advertising id [refreshAdvertisingId] read on
 * [netExecutor] (the read is a blocking IPC); it is `""` until the first read completes.
 */
internal class AndroidDeviceInfo(
    context: Context,
    appVersion: String?,
    private val advertisingId: AdvertisingIdSource,
    private val netExecutor: Executor,
) : DeviceInfoProvider {
    private val context: Context = context.applicationContext ?: context
    private val appVersionValue: String = appVersion ?: packageVersion()
    private val idfvValue: String = safe {
        Settings.Secure.getString(this.context.contentResolver, Settings.Secure.ANDROID_ID)
    }

    @Volatile
    private var advertisingIdValue: String = ""

    override fun idfa(): String = advertisingIdValue

    override fun idfv(): String = idfvValue

    override fun refreshAdvertisingId() {
        try {
            netExecutor.execute {
                advertisingIdValue = try {
                    advertisingId.read(context)
                } catch (e: Throwable) {
                    ""
                }
            }
        } catch (e: Exception) {
            Log.warn("advertising id read rejected: $e")
        }
    }

    override val props: Map<String, String>
        get() {
            val loc = DeviceLocale.split(localeTag(), safe { Locale.getDefault().country })
            return mapOf(
                "app_version" to appVersionValue,
                "os_version" to safe { Build.VERSION.RELEASE },
                "device_type" to deviceType(),
                "device_vendor" to safe { Build.MANUFACTURER },
                "device_model" to safe { Build.MODEL },
                "device_vid" to safe { Build.BOARD },
                "device_locale" to loc.language,
                "device_country" to loc.country,
            )
        }

    private fun packageVersion(): String = safe {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }

    private fun deviceType(): String = try {
        if (context.resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "phone"
    } catch (e: Exception) {
        "phone"
    }

    /** The first locale as a BCP 47 tag (`he`, not the legacy `iw`). */
    private fun localeTag(): String? = try {
        val locale = if (Build.VERSION.SDK_INT >= 24) {
            val list = LocaleList.getDefault()
            if (list.isEmpty) Locale.getDefault() else list[0]
        } else {
            Locale.getDefault()
        }
        // "und" is what an empty locale prints; Swift reports "" there.
        locale.toLanguageTag().takeUnless { it == "und" }
    } catch (e: Exception) {
        null
    }

    private fun safe(block: () -> String?): String = try {
        block() ?: ""
    } catch (e: Exception) {
        ""
    }
}
