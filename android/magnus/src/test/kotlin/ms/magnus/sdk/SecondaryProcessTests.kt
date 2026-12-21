package ms.magnus.sdk

import android.app.Application
import java.io.File
import ms.magnus.sdk.core.Log
import ms.magnus.sdk.core.LogSink
import ms.magnus.sdk.core.ProcessInfo
import ms.magnus.sdk.support.CapturingLogSink
import ms.magnus.sdk.support.FacadeEnv
import ms.magnus.sdk.support.drainMain
import ms.magnus.sdk.support.onCore
import ms.magnus.sdk.support.startFacade
import ms.magnus.sdk.support.testOptions
import ms.magnus.sdk.support.testPurchase
import ms.magnus.sdk.support.testRemoteConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication

/**
 * Only the app's main process runs the SDK. In another process (`android:process=":remote"`, whose
 * `Application.onCreate` calls `Magnus.start` too) nothing touches the disk or the network: no storage gate, no
 * directory, no HTTP client, no lifecycle, no device info (no advertising id read). `config` gives the defaults with
 * source DEFAULTS, `ready` is never called, `obfuscatedAccountId` stays null, and the other calls log one warning in
 * total. The process name is faked through Robolectric's `Application.getProcessName()` shadow (API 28+).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecondaryProcessTests {
    private val sink = CapturingLogSink()
    private var oldSink: LogSink = Log.sink
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        oldSink = Log.sink
        Log.sink = sink
    }

    @After
    fun tearDown() {
        Magnus._resetForTesting()
        drainMain()
        ShadowApplication.setProcessName(null)
        Log.sink = oldSink
    }

    private fun warnings(containing: String): Int = sink.warnings.toList().count { it.contains(containing) }

    private val options = testOptions(
        remoteConfig = testRemoteConfig(mapOf("color" to "blue")),
        mmpIdTimeoutMs = 0,
    )

    @Test
    fun secondaryProcessTouchesNothing() {
        ShadowApplication.setProcessName("${app.packageName}:remote")
        val env = FacadeEnv()
        env.mainProcess = { ProcessInfo.isMainProcess(app) }
        val configs = ArrayList<Pair<MagnusConfig, ConfigMeta>>()
        var readies = 0
        Magnus.config { c, m -> configs.add(c to m) }
        Magnus.ready { readies += 1 }
        Magnus.track("before")
        startFacade(app, env, "TOKEN", options)
        Magnus.track("e", mapOf("k" to 1))
        Magnus.set("p", "v")
        Magnus.setUID("u")
        Magnus.setAdjustId("adj")
        Magnus.setAppsFlyerId("af")
        Magnus.setAttribution("fb", "7")
        Magnus.trackPurchase(testPurchase("GPA.1", "pro", "tok", 1.0, "USD", true))
        Magnus.flush()
        Magnus.config { c, m -> configs.add(c to m) }
        onCore {
            env.lifecycle.foreground()
            env.sched.advance(60.0)
        }
        drainMain()

        assertFalse("the SDK directory is never created", env.dir.exists())
        onCore { assertTrue("no HTTP request", env.http.requests.isEmpty()) }
        assertEquals(
            "no directory, storage gate, HTTP, scheduler, lifecycle or device info (advertising id)",
            emptyList<String>(),
            env.factoryCalls,
        )
        assertEquals(0, env.lifecycle.started)
        assertEquals(0, env.device.refreshes)

        assertEquals("before and after start", 2, configs.size)
        for ((config, meta) in configs) {
            assertEquals(ConfigMeta.Source.DEFAULTS, meta.source)
            assertTrue(meta.experiments.isEmpty())
            assertEquals("blue", config.getString("color"))
        }
        assertEquals("ready is never called", 0, readies)
        assertNull(Magnus.obfuscatedAccountId)
        assertEquals("one warning for all the other calls", 1, warnings("main process"))
    }

    /** The production environment (`Magnus.start`) in a secondary process: no file under `noBackupFilesDir`. */
    @Test
    fun systemEnvironmentInASecondaryProcessDoesNothing() {
        ShadowApplication.setProcessName("${app.packageName}:remote")
        val sdkDir = File(app.noBackupFilesDir, "magnus")
        sdkDir.deleteRecursively()
        val configs = ArrayList<ConfigMeta>()
        var readies = 0
        Magnus.config { _, m -> configs.add(m) }
        Magnus.ready { readies += 1 }
        Magnus.start(app, "TOKEN", options)
        Magnus.track("e")
        onCore {}
        drainMain()
        onCore {}
        drainMain()
        assertFalse(sdkDir.exists())
        assertEquals(listOf(ConfigMeta.Source.DEFAULTS), configs.map { it.source })
        assertEquals(0, readies)
        assertNull(Magnus.obfuscatedAccountId)
    }

    /** In the main process the same start goes on to the storage gate and the boot. */
    @Test
    fun mainProcessNameStarts() {
        ShadowApplication.setProcessName(app.packageName)
        val env = FacadeEnv()
        env.mainProcess = { ProcessInfo.isMainProcess(app) }
        startFacade(app, env)
        onCore { assertEquals(1, env.lifecycle.started) }
        assertNotNull(Magnus.obfuscatedAccountId)
    }

    // region ProcessInfo

    @Test
    fun processNameComparedWithTheApplicationProcess() {
        val main = app.applicationInfo.processName ?: app.packageName
        assertTrue(ProcessInfo.isMainProcess(app, main))
        assertFalse(ProcessInfo.isMainProcess(app, "$main:remote"))
        assertFalse(ProcessInfo.isMainProcess(app, "com.other"))
    }

    @Test
    fun unknownProcessNameCountsAsMain() {
        assertTrue(ProcessInfo.isMainProcess(app, null))
        assertTrue(ProcessInfo.isMainProcess(app, ""))
    }

    /** `<application android:process="...">` renames the main process: that name is the main one. */
    @Test
    fun renamedMainProcess() {
        val ctx = object : android.content.ContextWrapper(app) {
            override fun getApplicationInfo(): android.content.pm.ApplicationInfo {
                val info = android.content.pm.ApplicationInfo(app.applicationInfo)
                info.processName = "com.example.ui"
                return info
            }
        }
        assertTrue(ProcessInfo.isMainProcess(ctx, "com.example.ui"))
        assertFalse(ProcessInfo.isMainProcess(ctx, app.packageName))
    }

    @Test
    fun currentProcessNameFromApplicationOnApi28Plus() {
        ShadowApplication.setProcessName("com.example:svc")
        assertEquals("com.example:svc", ProcessInfo.currentProcessName())
        assertFalse(ProcessInfo.isMainProcess(app))
        ShadowApplication.setProcessName(app.packageName)
        assertTrue(ProcessInfo.isMainProcess(app))
    }

    @Test
    fun cmdlineIsTheNameUpToTheFirstNul() {
        assertEquals("com.app:remote", ProcessInfo.parseCmdline("com.app:remote\u0000\u0000".toByteArray()))
        assertEquals("com.app", ProcessInfo.parseCmdline("com.app".toByteArray()))
        assertNull(ProcessInfo.parseCmdline(ByteArray(0)))
        assertNull(ProcessInfo.parseCmdline("\u0000".toByteArray()))
    }

    /** Below API 28 the name comes from `/proc/self/cmdline` (here: the test JVM's). */
    @Test
    @Config(sdk = [27])
    fun cmdlineBelowApi28() {
        assumeTrue(File("/proc/self/cmdline").canRead())
        val name = ProcessInfo.currentProcessName()
        assertNotNull(name)
        assertTrue(name.orEmpty().isNotEmpty())
    }

    // endregion
}
