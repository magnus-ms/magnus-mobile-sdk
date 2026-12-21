package ms.magnus.sdk.core

import ms.magnus.sdk.support.CapturingLogSink
import ms.magnus.sdk.support.tempDir
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class StorageTests {
    private val savedSink = Log.sink

    @After
    fun restoreSink() {
        Log.sink = savedSink
    }

    private fun b(s: String) = s.toByteArray(Charsets.UTF_8)

    @Test
    fun roundTripAndDelete() {
        val s = FileStore(tempDir())
        assertNull(s.data("a"))
        s.set(b("hi"), "a")
        assertArrayEquals(b("hi"), s.data("a"))
        s.set(null, "a")
        assertNull(s.data("a"))
    }

    /** A directory where the value should be is not a readable value. */
    @Test
    fun existingDataThrowsWhenKeyPathIsADirectory() {
        val s = FileStore(tempDir())
        assertNull(s.existingData("missing"))
        s.set(b("v"), "written")
        assertArrayEquals(b("v"), s.existingData("written"))
        val path = s.fileFor("identity/idfm")!!
        assertTrue(path.mkdirs())
        try {
            s.existingData("identity/idfm")
            fail("expected an IOException")
        } catch (e: java.io.IOException) {
            // expected
        }
        assertNull("the plain read still reads it as missing", s.data("identity/idfm"))
    }

    @Test
    fun persistsAcrossInstances() {
        val dir = tempDir()
        val v = JsonValue.Obj(mapOf("n" to JsonValue.Number(5.0)))
        FileStore(dir).putJson(v, "k")
        assertEquals(v, FileStore(dir).getJson("k"))
    }

    @Test
    fun createsMissingDirectory() {
        val dir = File(tempDir(), "a/b")
        val s = FileStore(dir)
        s.set(b("x"), "k")
        assertArrayEquals(b("x"), s.data("k"))
    }

    @Test
    fun slashKeysAreDistinctAndSafe() {
        val dir = File(tempDir(), "inner")
        val s = FileStore(dir)
        s.set(b("1"), "mutator/cache")
        s.set(b("2"), "evtruck/user_properties")
        s.set(b("3"), "session/number")
        s.set(b("4"), "mutator_cache")
        s.set(b("5"), "../escape")
        s.set(b("6"), "a.b")
        s.set(b("7"), "a")
        assertArrayEquals(b("1"), s.data("mutator/cache"))
        assertArrayEquals(b("2"), s.data("evtruck/user_properties"))
        assertArrayEquals(b("3"), s.data("session/number"))
        assertArrayEquals(b("4"), s.data("mutator_cache"))
        assertArrayEquals(b("5"), s.data("../escape"))
        assertArrayEquals(b("6"), s.data("a.b"))
        assertArrayEquals(b("7"), s.data("a"))
        assertFalse(File(dir.parentFile, "escape").exists())
        assertTrue(File(dir, "mutator%2Fcache").exists())
    }

    @Test
    fun emptyKeyIsIgnored() {
        val s = FileStore(tempDir())
        s.set(b("x"), "")
        assertNull(s.data(""))
    }

    /** The probe writes a file through the write path and reads it back. */
    @Test
    fun probeReadsBackWhatItWrote() {
        val dir = File(tempDir(), "magnus")
        val s = FileStore(dir)
        s.set(b("keep"), "identity/idfm")
        assertTrue(s.canReadAndWrite())
        assertTrue(File(dir, "store%2Fprobe").exists())
        assertArrayEquals(b("keep"), s.data("identity/idfm"))
        assertTrue(FileStore(File(tempDir(), "new")).canReadAndWrite())
    }

    @Test
    fun probeFailsWhenTheStorageCannotBeWritten() {
        // The directory cannot be created: a file stands there.
        val blocked = File(tempDir(), "magnus")
        blocked.writeBytes(ByteArray(0))
        assertFalse(FileStore(blocked).canReadAndWrite())

        // The directory exists but the file cannot be written: a non-empty directory stands where the probe goes.
        val dir = File(tempDir(), "magnus")
        val probe = File(dir, "store%2Fprobe")
        probe.mkdirs()
        File(probe, "x").writeBytes(ByteArray(0))
        assertFalse(FileStore(dir).canReadAndWrite())
    }

    @Test
    fun corruptFileReadsAsMissing() {
        val dir = tempDir()
        val s = FileStore(dir)
        s.putJson(JsonValue.Obj(mapOf("a" to JsonValue.Number(1.0))), "cfg")
        val files = dir.listFiles().orEmpty()
        assertEquals(1, files.size)
        files[0].writeBytes(b("{"))
        assertNull(s.getJson("cfg"))
        val v = JsonValue.Obj(mapOf("a" to JsonValue.Number(2.0)))
        s.putJson(v, "cfg")
        assertEquals(v, s.getJson("cfg"))
    }

    /** The failure is injected without permissions (Docker runs as root): a directory stands at the temp path. */
    @Test
    fun atomicWriteLeavesOldValueOnFailure() {
        val dir = tempDir()
        val sink = CapturingLogSink()
        Log.sink = sink
        val s = FileStore(dir)
        s.set(b("old"), "k")
        val tmp = File(dir, "k" + AtomicFile.TEMP_SUFFIX)
        File(tmp, "blocker").also { it.parentFile?.mkdirs(); it.writeBytes(ByteArray(1)) }
        s.set(b("new"), "k")
        assertArrayEquals(b("old"), s.data("k"))
        assertTrue(sink.warnings.any { it.contains("cannot write") })
        // The writer itself reports the failure to the caller and leaves the target alone.
        var failed = false
        try {
            AtomicFile.write(File(dir, "k"), b("newer"))
        } catch (e: java.io.IOException) {
            failed = true
        }
        assertTrue(failed)
        assertArrayEquals(b("old"), File(dir, "k").readBytes())
    }

    @Test
    fun atomicWriteLeavesNoTempFileOnSuccess() {
        val dir = tempDir()
        FileStore(dir).set(b("v"), "k")
        assertEquals(listOf("k"), dir.list().orEmpty().toList())
    }

    @Test
    fun wrongTypeReadsAsNull() {
        val s = FileStore(tempDir())
        s.putJson(JsonValue.Str("text"), "k")
        assertEquals(JsonValue.Str("text"), s.getJson("k"))
        assertNull(s.getJson("missing"))
    }

    @Test
    fun productionDirectoryEndsWithMagnus() {
        assertEquals("magnus", FileStore.directoryIn(File("/data/no_backup")).name)
    }

    @Test
    fun keyFileNamesAreLocaleIndependent() {
        val saved = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale("fa"))
            val dir = tempDir()
            FileStore(dir).set(b("v"), "identity/idfm")
            assertEquals(listOf("identity%2Fidfm"), dir.list().orEmpty().toList())
            FileStore(dir).set(b("w"), "é")
            assertTrue(File(dir, "%C3%A9").exists())
            java.util.Locale.setDefault(java.util.Locale.ENGLISH)
            assertArrayEquals(b("v"), FileStore(dir).data("identity/idfm"))
        } finally {
            java.util.Locale.setDefault(saved)
        }
    }
}
