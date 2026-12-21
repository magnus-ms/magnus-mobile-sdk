package ms.magnus.sdk.core

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.os.Looper
import ms.magnus.sdk.support.QueuedMainThread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor

class TestService : android.app.Service() {
    override fun onBind(intent: android.content.Intent?): android.os.IBinder? = null
}

class RotatingActivity : Activity() {
    var changing = false
    override fun isChangingConfigurations(): Boolean = changing
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidLifecycleTests {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val events = ArrayList<String>()
    private val main = QueuedMainThread()
    private val sameThread = Executor { it.run() }

    private fun install(): ActivityCounter = requireNotNull(ActivityCounter.install(app))

    private fun lifecycle(counter: ActivityCounter?, visible: Boolean = false, startNow: Boolean = true): AndroidLifecycle {
        val lc = AndroidLifecycle(app, main, sameThread, { counter }) { visible }
        lc.onForeground = { events.add(if (it) "fg-first" else "fg") }
        lc.onBackground = { done -> events.add("bg"); done() }
        if (startNow) {
            lc.start()
            main.drain()
        }
        return lc
    }

    private fun activity() = Robolectric.buildActivity(Activity::class.java).create()

    @Test
    fun firstActivityStartIsFirstForeground() {
        lifecycle(install())
        activity().start()
        assertEquals(listOf("fg-first"), events)
    }

    @Test
    fun backgroundWhenLastActivityStops() {
        lifecycle(install())
        val a = activity().start().resume()
        val b = activity().start().resume()
        a.pause().stop()
        assertEquals("one activity is still started", listOf("fg-first"), events)
        b.pause().stop()
        assertEquals(listOf("fg-first", "bg"), events)
    }

    @Test
    fun secondForegroundIsNotFirst() {
        lifecycle(install())
        activity().start().stop()
        activity().start()
        assertEquals(listOf("fg-first", "bg", "fg"), events)
    }

    @Test
    fun startWhileActivityVisibleBeginsSession() {
        val counter = install()
        val a = activity().start().resume()
        lifecycle(counter)
        assertEquals(listOf("fg-first"), events)
        a.pause().stop()
        assertEquals(listOf("fg-first", "bg"), events)
        activity().start()
        assertEquals(listOf("fg-first", "bg", "fg"), events)
    }

    @Test
    fun activityStartedBeforeStartIsForeground() = startWhileActivityVisibleBeginsSession()

    @Test
    fun pendingLaunchCountsOnce() {
        val counter = install()
        lifecycle(counter, visible = true)
        assertEquals(emptyList<String>(), events)
        val a = activity().start()
        assertEquals(listOf("fg-first"), events)
        a.stop()
        assertEquals(listOf("fg-first", "bg"), events)
    }

    @Test
    fun activityStoppedBeforeAttachGivesNoForeground() {
        val counter = install()
        val a = activity().start()
        val lc = lifecycle(counter, startNow = false)
        lc.start()
        a.stop()
        main.drain()
        assertEquals(emptyList<String>(), events)
        activity().start()
        assertEquals(listOf("fg-first"), events)
    }

    @Test
    fun counterIsLookedUpWhenTheAttachPostRuns() {
        var counter: ActivityCounter? = null
        val lc = AndroidLifecycle(app, main, sameThread, { counter }) { false }
        lc.onForeground = { events.add(if (it) "fg-first" else "fg") }
        lc.start()
        counter = install() // the provider installs after start()
        main.drain()
        activity().start()
        assertEquals(listOf("fg-first"), events)
    }

    @Test
    fun oneRotatingActivityAmongTwoEmitsNothing() {
        lifecycle(install())
        val a = Robolectric.buildActivity(RotatingActivity::class.java).create().start().resume()
        val b = Robolectric.buildActivity(RotatingActivity::class.java).create().start().resume()
        a.get().changing = true
        a.pause().stop()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("fg-first"), events)
        b.pause().stop()
        assertEquals(listOf("fg-first", "bg"), events)
    }

    @Test
    fun rotationWithoutRestartBacksOutAfterTheLooperIdles() {
        lifecycle(install())
        val a = Robolectric.buildActivity(RotatingActivity::class.java).create().start().resume()
        a.get().changing = true
        a.pause().stop()
        assertEquals("not yet: a restart may be coming", listOf("fg-first"), events)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("fg-first", "bg"), events)
        activity().start()
        assertEquals(listOf("fg-first", "bg", "fg"), events)
    }

    @Test
    fun rotationWithRestartStaysSilentAfterTheLooperIdles() {
        lifecycle(install())
        val a = Robolectric.buildActivity(RotatingActivity::class.java).create().start().resume()
        a.get().changing = true
        a.pause().stop()
        Robolectric.buildActivity(RotatingActivity::class.java).create().start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("fg-first"), events)
    }

    @Test
    fun serviceOnlyProcessNeverForegrounds() {
        // The checker would say "visible", but with the counter installed it is not asked.
        lifecycle(install(), visible = true)
        Robolectric.buildService(TestService::class.java).create()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun noActivityNoForeground() = serviceOnlyProcessNeverForegrounds()

    @Test
    fun configurationChangeIsNotNewSession() {
        lifecycle(install())
        val a = Robolectric.buildActivity(RotatingActivity::class.java).create().start().resume()
        a.get().changing = true
        a.pause().stop()
        val b = Robolectric.buildActivity(RotatingActivity::class.java).create().start().resume()
        assertEquals(listOf("fg-first"), events)
        b.pause().stop()
        assertEquals(listOf("fg-first", "bg"), events)
    }

    @Test
    fun rotationEmitsNothing() = configurationChangeIsNotNewSession()

    @Test
    fun counterNeverNegative() {
        val counter = install()
        val stray = activity().start()
        lifecycle(counter)
        events.clear()
        // A stop the counter never saw a start for (e.g. repeated stop) is ignored.
        counter.onActivityStopped(stray.get())
        counter.onActivityStopped(stray.get())
        assertEquals(listOf("bg"), events)
        activity().start()
        assertEquals(listOf("bg", "fg"), events)
        assertTrue(counter.isForeground)
    }

    @Test
    fun startIsIdempotentAndPostsOnce() {
        val lc = lifecycle(install(), startNow = false)
        lc.start(); lc.start()
        assertEquals(1, main.pendingCount)
        main.drain()
        activity().start()
        assertEquals(listOf("fg-first"), events)
    }

    @Test
    fun throwingHandlerDoesNotReachTheApp() {
        val lc = AndroidLifecycle(app, main, sameThread, install().let { c -> { c } }) { false }
        lc.onForeground = { throw IllegalStateException("app bug") }
        lc.start()
        main.drain()
        activity().start()
        assertEquals(0, events.size)
    }

    // Fallback: the provider is missing

    @Test
    fun fallbackPlaceholderClearsOnFirstStart() {
        lifecycle(null, visible = true)
        assertEquals(listOf("fg-first"), events)
        val a = activity().start()
        assertEquals("the new Activity takes the placeholder's place", listOf("fg-first"), events)
        a.stop()
        assertEquals(listOf("fg-first", "bg"), events)
    }

    @Test
    fun fallbackPlaceholderClearsOnUnseenStop() {
        val unseen = activity().start()
        lifecycle(null, visible = true)
        assertEquals(listOf("fg-first"), events)
        unseen.stop()
        assertEquals(listOf("fg-first", "bg"), events)
        activity().start()
        assertEquals(listOf("fg-first", "bg", "fg"), events)
    }

    @Test
    fun fallbackCounterUsesTheInjectedMainThread() {
        lifecycle(null, visible = false)
        val a = Robolectric.buildActivity(RotatingActivity::class.java).create().start().resume()
        a.get().changing = true
        a.pause().stop()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("the rotation check waits on the injected main thread", listOf("fg-first"), events)
        main.drain()
        assertEquals(listOf("fg-first", "bg"), events)
    }

    @Test
    fun fallbackNotVisibleWaitsForActivity() {
        lifecycle(null, visible = false)
        assertEquals(emptyList<String>(), events)
        activity().start()
        assertEquals(listOf("fg-first"), events)
    }

    @Test
    fun fallbackThrowingCheckIsNotVisible() {
        val lc = AndroidLifecycle(app, main, sameThread, { null }) { throw SecurityException("no") }
        lc.onForeground = { events.add("fg") }
        lc.start()
        main.drain()
        assertEquals(emptyList<String>(), events)
    }

    private fun info(pid: Int, importance: Int, reason: Int) = ActivityManager.RunningAppProcessInfo().also {
        it.pid = pid
        it.importance = importance
        it.importanceReasonCode = reason
    }

    @Test
    fun fallbackNarrowBarRejectsForegroundService() {
        val fg = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        val unknown = ActivityManager.RunningAppProcessInfo.REASON_UNKNOWN
        assertTrue(AndroidLifecycle.isForegroundUi(info(7, fg, unknown), 7))
        assertFalse("foreground service", AndroidLifecycle.isForegroundUi(info(7, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE, unknown), 7))
        assertFalse("bound top with a reason", AndroidLifecycle.isForegroundUi(info(7, 100, ActivityManager.RunningAppProcessInfo.REASON_SERVICE_IN_USE), 7))
        assertFalse("another process", AndroidLifecycle.isForegroundUi(info(8, fg, unknown), 7))
        assertFalse("visible only", AndroidLifecycle.isForegroundUi(info(7, ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE, unknown), 7))
    }

    @Test
    fun defaultVisibilityCheckDoesNotThrow() {
        AndroidLifecycle.defaultIsAppVisible()
        val lc = AndroidLifecycle(app, main, sameThread, { null })
        lc.start()
        main.drain()
    }

    @Test
    fun libraryManifestDeclaresTheProviderUnexported() {
        val file = listOf("src/main/AndroidManifest.xml", "android/magnus/src/main/AndroidManifest.xml").map { File(it) }.first { it.exists() }
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(file)
        val ns = "http://schemas.android.com/apk/res/android"
        val providers = doc.getElementsByTagName("provider")
        assertEquals(1, providers.length)
        val p = providers.item(0) as org.w3c.dom.Element
        assertEquals("ms.magnus.sdk.MagnusLifecycleProvider", p.getAttributeNS(ns, "name"))
        assertEquals("true", p.getAttributeNS(ns, "directBootAware"))
        assertEquals("\${applicationId}.magnus-lifecycle", p.getAttributeNS(ns, "authorities"))
        assertEquals("false", p.getAttributeNS(ns, "exported"))
        assertNotNull(Class.forName("ms.magnus.sdk.MagnusLifecycleProvider"))
    }
}
