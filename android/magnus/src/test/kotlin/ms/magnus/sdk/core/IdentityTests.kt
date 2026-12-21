package ms.magnus.sdk.core

import ms.magnus.sdk.mutator.Attribution
import ms.magnus.sdk.support.CapturingLogSink
import ms.magnus.sdk.support.InMemoryStore
import ms.magnus.sdk.support.tempDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.UUID

class IdentityTests {
    private fun stored(store: KeyValueStore, key: String): String? =
        (store.getJson(key) as? JsonValue.Str)?.value

    @Test
    fun idfmIsStableLowercaseUUID() {
        val store = InMemoryStore()
        val a = Identity(store).idfm
        assertEquals(a, UUID.fromString(a).toString())
        assertEquals(a, a.lowercase(java.util.Locale.ROOT))
        assertEquals(a, Identity(store).idfm)
        assertEquals(a, stored(store, "identity/idfm"))
    }

    @Test
    fun existingIdfmIsNeverReplaced() {
        val store = InMemoryStore()
        store.putJson(JsonValue.Str("not-a-uuid"), "identity/idfm")
        assertEquals("not-a-uuid", Identity(store).idfm)
        assertEquals("not-a-uuid", stored(store, "identity/idfm"))
    }

    @Test
    fun emptyStoredIdfmIsReplacedAndPersisted() {
        val store = InMemoryStore()
        store.putJson(JsonValue.Str(""), "identity/idfm")
        val id = Identity(store).idfm
        assertNotNull(UUID.fromString(id))
        assertEquals(id, Identity(store).idfm)
    }

    /** An `idfm` that exists but cannot be read is never replaced: the constructor throws, the path is left alone. */
    @Test
    fun unreadableIdfmThrowsAndIsKept() {
        val store = FileStore(tempDir())
        val path = store.fileFor("identity/idfm")!!
        assertTrue(path.mkdirs())
        try {
            Identity(store)
            fail("expected an exception")
        } catch (e: java.io.IOException) {
            // expected
        }
        assertTrue("nothing was written over the unreadable path", path.isDirectory)
    }

    /** Content that reads but is not a non-empty JSON string cannot be recovered: a new `idfm`, with a warning. */
    @Test
    fun corruptIdfmIsReminted() {
        val saved = Log.sink
        val sink = CapturingLogSink()
        Log.sink = sink
        try {
            val store = FileStore(tempDir())
            store.set("not json".toByteArray(Charsets.UTF_8), "identity/idfm")
            val id = Identity(store).idfm
            assertEquals(36, id.length)
            assertEquals(id, id.lowercase(java.util.Locale.ROOT))
            assertEquals(id, stored(store, "identity/idfm"))
            assertEquals(1, sink.warnings.toList().count { it.contains("corrupt") })
        } finally {
            Log.sink = saved
        }
    }

    @Test
    fun settersPersistAndEmptyBecomesNull() {
        val store = InMemoryStore()
        val id = Identity(store)
        id.uid = "u1"; id.adjustId = "a1"; id.appsFlyerId = "f1"
        val again = Identity(store)
        assertEquals("u1", again.uid); assertEquals("a1", again.adjustId); assertEquals("f1", again.appsFlyerId)
        again.uid = ""; again.adjustId = null; again.appsFlyerId = ""
        val third = Identity(store)
        assertNull(third.uid); assertNull(third.adjustId); assertNull(third.appsFlyerId)
    }

    @Test
    fun attributionNullUntilSetAndEmptyIsOrganic() {
        val store = InMemoryStore()
        val id = Identity(store)
        assertNull(id.attribution)
        id.attribution = Attribution("", "")
        assertEquals(Attribution(null, null), id.attribution)
        assertEquals(Attribution(null, null), Identity(store).attribution)
        id.attribution = Attribution("fb", "c1")
        assertEquals(Attribution("fb", "c1"), Identity(store).attribution)
    }

    /** Values are read once, at init; getters never touch the disk. */
    private class LockableStore : KeyValueStore {
        val storage = HashMap<String, ByteArray>()
        var locked = false
        var reads = 0
        override fun data(key: String): ByteArray? {
            reads += 1
            return if (locked) null else storage[key]
        }

        override fun set(data: ByteArray?, key: String) {
            if (locked) return
            if (data == null) storage.remove(key) else storage[key] = data
        }
    }

    @Test
    fun valuesAreReadOnceAndKeptInMemory() {
        val store = LockableStore()
        val first = Identity(store)
        first.uid = "u1"; first.adjustId = "a1"; first.appsFlyerId = "f1"
        first.attribution = Attribution("fb", "c1")

        val id = Identity(store)
        val readsAtInit = store.reads
        store.locked = true
        assertEquals(first.idfm, id.idfm)
        assertEquals("u1", id.uid)
        assertEquals("a1", id.adjustId)
        assertEquals("f1", id.appsFlyerId)
        assertEquals(Attribution("fb", "c1"), id.attribution)
        assertEquals("getters never read the store", readsAtInit, store.reads)

        id.uid = ""; id.adjustId = "a2"; id.appsFlyerId = null
        id.attribution = Attribution("", "c2")
        assertNull(id.uid)
        assertEquals("a2", id.adjustId)
        assertNull(id.appsFlyerId)
        assertEquals(Attribution(null, "c2"), id.attribution)
        assertEquals(readsAtInit, store.reads)

        store.locked = false
        id.uid = "u3"; id.attribution = null
        val reread = Identity(store)
        assertEquals("setters write through", "u3", reread.uid)
        assertNull(reread.attribution)
    }

    /** Same with real files: an id file that becomes unreadable (a directory stands where it was) after init. */
    @Test
    fun idsSurviveUnreadableFiles() {
        val dir = tempDir()
        val store = FileStore(dir)
        val first = Identity(store)
        first.uid = "u1"
        first.attribution = Attribution("fb", null)
        val id = Identity(store)
        for (name in listOf("identity%2Fuid", "identity%2Fattribution")) {
            val file = File(dir, name)
            assertTrue(file.delete())
            assertTrue(file.mkdir())
        }
        assertEquals("u1", id.uid)
        assertEquals(Attribution("fb", null), id.attribution)
    }
}
