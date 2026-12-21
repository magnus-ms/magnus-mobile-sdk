package ms.magnus.sdk

import android.app.Activity
import android.app.Application
import android.os.Looper
import java.io.File
import ms.magnus.sdk.core.ActivityCounter
import ms.magnus.sdk.core.Environment
import ms.magnus.sdk.core.Log
import ms.magnus.sdk.core.LogSink
import ms.magnus.sdk.support.CapturingLogSink
import ms.magnus.sdk.support.FakeHTTP
import ms.magnus.sdk.support.drainMain
import ms.magnus.sdk.support.testOptions
import ms.magnus.sdk.support.testRemoteConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The real wiring, not the fakes of `FacadeEnv`: `Environment.system` in the main process with the real
 * `AndroidLifecycle` over the provider's activity counter, the real storage gate, `AndroidDeviceInfo`, scheduler
 * and main thread. Only the network is replaced (a recording `FakeHTTP` that never answers), so a test never
 * sends anything.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RealWiringSmokeTests {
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
        Log.sink = oldSink
    }

    /** Runs the main looper until [done] (the real scheduler and threads answer in their own time). */
    private fun waitUntil(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!done()) {
            assertTrue("timed out waiting for $what; warnings: ${sink.warnings}", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun activityStartGivesReadyAndDefaultsConfigAndFiles() {
        ActivityCounter.install(app) // what MagnusLifecycleProvider does at process start
        val http = FakeHTTP()
        val real = Environment.system(app)
        val environment = Environment(
            real.directory, { http }, real.makeScheduler, real.makeLifecycle, real.makeDevice, real.random,
            real.makeGate, real.mainThread, real.isMainProcess,
        )
        val readies = ArrayList<ReadyInfo>()
        val configs = ArrayList<Pair<MagnusConfig, ConfigMeta>>()
        Magnus.ready { readies.add(it) }
        Magnus.config { c, m -> configs.add(c to m) }

        val options = testOptions(
            remoteConfig = testRemoteConfig(mapOf("color" to "blue"), timeoutMs = 100),
        )
        Magnus._startForTesting(app, "TOKEN", options, environment)
        // The SDK is up (storage gate passed, components built) once an obfuscated account id exists.
        waitUntil("the boot") { Magnus.obfuscatedAccountId != null }
        Magnus.track("smoke")

        Robolectric.buildActivity(Activity::class.java).create().start().resume()
        waitUntil("ready") { readies.isNotEmpty() }
        waitUntil("config") { configs.isNotEmpty() }

        assertEquals(1, readies.size)
        assertEquals(1, readies[0].sessionNumber)
        assertEquals(Magnus.obfuscatedAccountId, readies[0].idfm)
        assertEquals(1, configs.size)
        assertEquals(ConfigMeta.Source.DEFAULTS, configs[0].second.source)
        assertEquals("blue", configs[0].first.getString("color"))

        val dir = File(app.noBackupFilesDir, "magnus")
        assertTrue("$dir exists", dir.isDirectory)
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        assertNotNull(files.firstOrNull { it.name.contains("idfm") })
        assertTrue("queue files: $files", files.any { it.parentFile?.name == "evtruck.queue" })
        assertTrue("the config request went to the (fake) network", http.requests.isNotEmpty())
    }
}
