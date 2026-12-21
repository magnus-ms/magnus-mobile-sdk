package ms.magnus.sdk.core

import ms.magnus.sdk.support.tempDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The gate's decision without Android. The Android factory only supplies the checks and the signals. */
class StorageGateTests {
    /** A re-check signal source: `fire()` plays a signal; counts subscriptions and removals. */
    private class Signals {
        var recheck: (() -> Unit)? = null
        var subscribed = 0
        var unsubscribed = 0
        var fireDuringSubscribe = false

        fun subscribe(recheck: () -> Unit): () -> Unit {
            subscribed += 1
            this.recheck = recheck
            if (fireDuringSubscribe) recheck()
            return { unsubscribed += 1 }
        }

        fun fire() {
            recheck?.invoke()
        }
    }

    @Test
    fun availableStorageNeverSubscribes() {
        val signals = Signals()
        var opened = 0
        RecheckingGate({ true }, signals::subscribe).whenAvailable { opened += 1 }
        assertEquals(1, opened)
        assertEquals(0, signals.subscribed)
    }

    @Test
    fun storageComingUpBetweenCheckAndSubscribeIsNotMissed() {
        val signals = Signals()
        var checks = 0
        var opened = 0
        // First check closed; the storage is up by the check that follows the subscription.
        val gate = RecheckingGate({ checks += 1; checks >= 2 }, signals::subscribe)
        gate.whenAvailable { opened += 1 }
        assertEquals(1, signals.subscribed)
        assertEquals(1, opened)
        assertEquals(1, signals.unsubscribed)
    }

    @Test
    fun openAtOnce() {
        val signals = Signals()
        val gate = RecheckingGate({ true }, signals::subscribe)
        var opened = 0
        gate.whenAvailable { opened += 1 }
        assertEquals(1, opened)
        assertEquals(signals.subscribed, signals.unsubscribed)
        signals.fire()
        assertEquals(1, opened)
    }

    @Test
    fun closedUntilARecheckFindsItOpenExactlyOnce() {
        val signals = Signals()
        var available = false
        var checks = 0
        val gate = RecheckingGate({ checks += 1; available }, signals::subscribe)
        var opened = 0
        gate.whenAvailable { opened += 1 }
        assertEquals(0, opened)
        assertEquals(1, signals.subscribed)
        signals.fire()
        assertEquals(0, opened)
        assertEquals(0, signals.unsubscribed)
        available = true
        signals.fire()
        assertEquals(1, opened)
        assertEquals(1, signals.unsubscribed)
        val checksAfterOpen = checks
        signals.fire()
        assertEquals(1, opened)
        assertEquals(checksAfterOpen, checks)
    }

    @Test
    fun signalDuringSubscribeOpensOnceAndUnsubscribes() {
        val signals = Signals()
        signals.fireDuringSubscribe = true
        val gate = RecheckingGate({ signals.subscribed > 0 }, signals::subscribe) // closed until the subscription
        var opened = 0
        gate.whenAvailable { opened += 1 }
        assertEquals(1, opened)
        assertEquals(1, signals.subscribed)
        assertEquals(1, signals.unsubscribed)
    }

    @Test
    fun aSecondWhenAvailableIsIgnored() {
        val signals = Signals()
        val gate = RecheckingGate({ true }, signals::subscribe)
        var opened = 0
        gate.whenAvailable { opened += 1 }
        gate.whenAvailable { opened += 1 }
        assertEquals(1, opened)
    }

    /** Unlocked: open without touching the storage. */
    @Test
    fun storageGateDoesNotProbeWhenUnlocked() {
        val dir = File(tempDir(), "magnus")
        val gate = StorageGate.forStorage(dir, { true }, { { } })
        var opened = 0
        gate.whenAvailable { opened += 1 }
        assertEquals(1, opened)
        assertFalse(dir.exists())
    }

    /** Locked but the probe reads back (Direct Boot, storage usable): open. */
    @Test
    fun storageGateOpensWhenTheProbeReadsBack() {
        val dir = File(tempDir(), "magnus")
        val gate = StorageGate.forStorage(dir, { false }, { { } })
        var opened = 0
        gate.whenAvailable { opened += 1 }
        assertEquals(1, opened)
        assertTrue(File(dir, "store%2Fprobe").exists())
    }

    @Test
    fun unlockedWithFailingProbeOpens() {
        val dir = File(tempDir(), "magnus")
        dir.writeBytes(ByteArray(0))
        var opened = 0
        StorageGate.forStorage(dir, { true }, { { } }).whenAvailable { opened += 1 }
        assertEquals(1, opened)
    }

    @Test
    fun throwingBodyDoesNotPropagateFromASignalAndOpensOnce() {
        val signals = Signals()
        var available = false
        var calls = 0
        val gate = RecheckingGate({ available }, signals::subscribe)
        gate.whenAvailable { calls += 1; throw IllegalStateException("body") }
        available = true
        signals.fire()
        signals.fire()
        assertEquals(1, calls)
        assertEquals(1, signals.unsubscribed)
    }

    @Test
    fun throwingCheckCountsAsNotAvailable() {
        val signals = Signals()
        var throwing = true
        var opened = 0
        val gate = RecheckingGate({ if (throwing) throw SecurityException("x") else true }, signals::subscribe)
        gate.whenAvailable { opened += 1 }
        signals.fire()
        assertEquals(0, opened)
        throwing = false
        signals.fire()
        assertEquals(1, opened)
    }

    @Test
    fun lockedWithFailingProbeWaits() {
        val dir = File(tempDir(), "magnus")
        dir.writeBytes(ByteArray(0))
        val signals = Signals()
        val gate = StorageGate.forStorage(dir, { false }, signals::subscribe)
        var opened = 0
        gate.whenAvailable { opened += 1 }
        assertEquals(0, opened)
        signals.fire()
        assertEquals(0, opened)
        assertTrue(dir.delete())
        signals.fire()
        assertEquals(1, opened)
        assertEquals(1, signals.unsubscribed)
    }
}
