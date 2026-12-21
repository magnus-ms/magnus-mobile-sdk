package ms.magnus.sdk.core

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.Locale
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidDeviceInfoTests {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val noAds = object : AdvertisingIdSource {
        override fun read(context: Context): String = ""
    }
    private val direct = Executor { it.run() }
    private val savedDefault: Locale = Locale.getDefault()

    @After
    fun restoreLocale() {
        Locale.setDefault(savedDefault)
    }

    private fun info(version: String? = "1.2.3") = AndroidDeviceInfo(context, version, noAds, direct)

    @Test
    fun hasAllKeys() {
        val keys = setOf(
            "app_version", "os_version", "device_type", "device_vendor", "device_model", "device_vid",
            "device_locale", "device_country",
        )
        assertEquals(keys, info().props.keys)
    }

    @Test
    fun buildValues() {
        ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", "Acme")
        ReflectionHelpers.setStaticField(Build::class.java, "MODEL", "Pixel 9")
        ReflectionHelpers.setStaticField(Build::class.java, "BOARD", "tokay")
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "RELEASE", "14")
        val p = info().props
        assertEquals("Acme", p["device_vendor"])
        assertEquals("Pixel 9", p["device_model"])
        assertEquals("tokay", p["device_vid"])
        assertEquals("14", p["os_version"])
        assertEquals("1.2.3", p["app_version"])
    }

    @Test
    fun nullBuildFieldsBecomeEmpty() {
        ReflectionHelpers.setStaticField(Build::class.java, "BOARD", null)
        assertEquals("", info().props["device_vid"])
    }

    @Test
    fun phoneByDefault() {
        assertEquals("phone", info().props["device_type"])
    }

    @Test
    @Config(sdk = [34], qualifiers = "sw600dp")
    fun tabletFromSmallestWidth() {
        assertEquals("tablet", info().props["device_type"])
    }

    @Test
    fun idfvIsAndroidId() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "abcdef0123456789")
        assertEquals("abcdef0123456789", info().idfv())
    }

    @Test
    fun missingAndroidIdIsEmpty() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, null)
        assertEquals("", info().idfv())
    }

    @Test
    fun appVersionFromPackageWhenNotGiven() {
        val pi = PackageInfo()
        pi.packageName = context.packageName
        pi.versionName = "7.8.9"
        shadowOf(context.packageManager).installPackage(pi)
        assertEquals("7.8.9", info(null).props["app_version"])
    }

    @Test
    fun appVersionEmptyWhenPackageUnknown() {
        val ctx = object : android.content.ContextWrapper(context) {
            override fun getPackageName(): String = "no.such.package"
        }
        val p = AndroidDeviceInfo(ctx, null, noAds, direct)
        assertEquals("", p.props["app_version"])
    }

    /**
     * Like Swift's snapshot in init: the package version (an IPC to the package manager) and ANDROID_ID (a settings
     * provider query) are read once, when the info is built, not on every request.
     */
    @Test
    fun appVersionAndIdfvAreReadOnce() {
        val pi = PackageInfo()
        pi.packageName = context.packageName
        pi.versionName = "1.0"
        shadowOf(context.packageManager).installPackage(pi)
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "first")
        val info = info(null)

        val later = PackageInfo()
        later.packageName = context.packageName
        later.versionName = "2.0"
        shadowOf(context.packageManager).installPackage(later)
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "second")

        assertEquals("1.0", info.props["app_version"])
        assertEquals("first", info.idfv())
    }

    @Test
    fun idfaEmptyUntilRead() {
        assertEquals("", info().idfa())
    }

    @Test
    @Config(sdk = [34], qualifiers = "fr-rCA")
    fun localeFromQualifier() {
        val p = info().props
        assertEquals("fr", p["device_locale"])
        assertEquals("CA", p["device_country"])
    }

    @Test
    fun hebrewIsHeNotIw() {
        Locale.setDefault(Locale("iw", "IL"))
        val p = info().props
        assertEquals("he", p["device_locale"])
        assertEquals("IL", p["device_country"])
    }

    @Test
    fun defaultLocaleIsUsed() {
        Locale.setDefault(Locale.forLanguageTag("de-AT"))
        val p = info().props
        assertEquals("de", p["device_locale"])
        assertEquals("AT", p["device_country"])
    }

    @Test
    fun undLocaleIsEmpty() {
        Locale.setDefault(Locale.ROOT)
        val p = info().props
        assertEquals("", p["device_locale"])
    }
}
