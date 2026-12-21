package ms.magnus.example

import android.app.Application
import android.content.pm.PackageManager
import ms.magnus.sdk.Magnus
import ms.magnus.sdk.MagnusOptions
import ms.magnus.sdk.RemoteConfigOptions

class ExampleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Start in Application.onCreate, or later, after the user's consent. An empty token is quiet mode.
        Magnus.start(
            this,
            token(),
            MagnusOptions.Builder()
                .remoteConfig(RemoteConfigOptions.Builder(mapOf("title" to "Hello", "limit" to 3)).build())
                .debug(true)
                .build(),
        )
    }

    /** The token from the manifest placeholder (`magnus.token` in local.properties); "" when it is not set. */
    private fun token(): String = try {
        @Suppress("DEPRECATION")
        val info = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
        info.metaData?.getString(TOKEN_KEY).orEmpty()
    } catch (e: PackageManager.NameNotFoundException) {
        ""
    }

    private companion object {
        const val TOKEN_KEY = "ms.magnus.example.TOKEN"
    }
}
