package ms.magnus.sdk.core

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.UserManager
import org.robolectric.RuntimeEnvironment
import ms.magnus.sdk.support.tempDir
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StorageGateAndroidTests {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** A directory whose probe fails (a file stands in its place), so only the unlock can open the gate. */
    private fun blockedDir(): File = File(tempDir(), "magnus").also { it.writeBytes(ByteArray(0)) }

    private fun setUnlocked(unlocked: Boolean) {
        val um = app.getSystemService(Context.USER_SERVICE) as UserManager
        shadowOf(um).setUserUnlocked(unlocked)
    }

    @Test
    fun availableStorageRegistersNoReceiver() {
        setUnlocked(true)
        val gate = StorageGate.android(app, blockedDir())
        var opened = 0
        gate.whenAvailable { opened += 1 }
        assertEquals(1, opened)
        val receivers = shadowOf(app).registeredReceivers.filter {
            it.intentFilter.hasAction(Intent.ACTION_USER_UNLOCKED)
        }
        assertEquals(0, receivers.size)
    }

    @Test
    fun lockedStorageRegistersOneReceiverAndOpensOnUnlock() {
        setUnlocked(false)
        val gate = StorageGate.android(app, blockedDir())
        var opened = 0
        gate.whenAvailable { opened += 1 }
        shadowOf(Looper.getMainLooper()).idle()
        fun registered() = shadowOf(app).registeredReceivers.count { it.intentFilter.hasAction(Intent.ACTION_USER_UNLOCKED) }
        assertEquals(1, registered())
        setUnlocked(true)
        app.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, opened)
        assertEquals(0, registered())
    }

    @Test
    fun gateWaitsForUserUnlock() {
        setUnlocked(false)
        val gate = StorageGate.android(app, blockedDir())
        var opened = 0
        gate.whenAvailable { opened += 1 }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, opened)

        // An Activity starts while still locked: re-checked, still closed.
        Robolectric.buildActivity(Activity::class.java).create().start()
        assertEquals(0, opened)

        setUnlocked(true)
        app.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, opened)

        // Later signals do nothing: unsubscribed.
        app.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED))
        Robolectric.buildActivity(Activity::class.java).create().start()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, opened)
    }

    @Test
    fun activityStartRechecks() {
        setUnlocked(false)
        val gate = StorageGate.android(app, blockedDir())
        var opened = 0
        gate.whenAvailable { opened += 1 }
        setUnlocked(true)
        Robolectric.buildActivity(Activity::class.java).create().start()
        assertEquals(1, opened)
        Robolectric.buildActivity(Activity::class.java).create().start()
        assertEquals(1, opened)
    }

    @Test
    fun opensAtOnceWhenUnlocked() {
        setUnlocked(true)
        val gate = StorageGate.android(app, File(tempDir(), "magnus"))
        var opened = 0
        gate.whenAvailable { opened += 1 }
        assertEquals(1, opened)
    }

    @Test
    @Config(sdk = [23])
    fun belowApi24TheUserCountsAsUnlocked() {
        val gate = StorageGate.android(app, File(tempDir(), "magnus"))
        var opened = 0
        gate.whenAvailable { opened += 1 }
        assertEquals(1, opened)
    }

    @Test
    @Config(sdk = [33])
    fun registersTheReceiverOnApi33() {
        setUnlocked(false)
        val gate = StorageGate.android(app, blockedDir())
        var opened = 0
        gate.whenAvailable { opened += 1 }
        setUnlocked(true)
        app.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, opened)
    }

    @Test
    fun productionDirectoryIsMagnusUnderNoBackupFilesDir() {
        assertEquals(File(app.noBackupFilesDir, "magnus"), FileStore.defaultDirectory(app))
    }

    @Test
    fun unlockedDeviceWithFailingProbeOpens() {
        setUnlocked(true)
        val dir = File(tempDir(), "magnus")
        dir.writeBytes(ByteArray(0))
        var opened = 0
        StorageGate.android(app, dir).whenAvailable { opened += 1 }
        assertEquals(1, opened)
    }

    @Test
    fun lockedDeviceWithFailingProbeWaits() {
        setUnlocked(false)
        val dir = File(tempDir(), "magnus")
        dir.writeBytes(ByteArray(0))
        var opened = 0
        StorageGate.android(app, dir).whenAvailable { opened += 1 }
        assertEquals(0, opened)
    }
}
