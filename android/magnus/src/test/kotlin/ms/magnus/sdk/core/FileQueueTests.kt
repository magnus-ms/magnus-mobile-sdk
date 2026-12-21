package ms.magnus.sdk.core

import ms.magnus.sdk.support.CapturingLogSink
import ms.magnus.sdk.support.tempDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FileQueueTests {
    private fun b(s: String) = s.toByteArray(Charsets.UTF_8)
    private fun texts(items: List<QueuedItem>) = items.map { String(it.data, Charsets.UTF_8) }
    private fun itemFile(dir: File, id: Long) = File(dir, String.format(java.util.Locale.ROOT, "%020d", id))

    @Test
    fun itemsSurviveReopenUntilRemoved() {
        val dir = tempDir()
        val q = FileQueue(dir, 10_000)
        q.enqueue(b("a")); q.enqueue(b("b"))
        val taken = q.peek(100, 32_768)
        assertEquals(2, taken.size)
        val reopened = FileQueue(dir, 10_000)
        assertEquals(texts(taken), texts(reopened.peek(100, 32_768)))
        reopened.remove(taken.map { it.id })
        assertEquals(0, FileQueue(dir, 10_000).count)
    }

    @Test
    fun enqueueReportsSuccess() {
        assertTrue(FileQueue(tempDir(), 10).enqueue(b("a")))
    }

    @Test
    fun enqueueFalseWhenItemCannotBeWritten() {
        val dir = tempDir()
        val q = FileQueue(dir, 10)
        // A non-empty directory stands where the temp file goes.
        File(File(dir, String.format(java.util.Locale.ROOT, "%020d", 1L) + AtomicFile.TEMP_SUFFIX), "x").also {
            it.parentFile?.mkdirs(); it.writeBytes(ByteArray(1))
        }
        assertFalse(q.enqueue(b("a")))
        assertEquals(0, q.count)
    }

    @Test
    fun peekDoesNotRemove() {
        val q = FileQueue(tempDir(), 10)
        q.enqueue(b("a"))
        q.peek(10, 100)
        assertEquals(1, q.count)
        assertEquals(1, q.peek(10, 100).size)
    }

    @Test
    fun capDropsOldest() {
        val dir = tempDir()
        val q = FileQueue(dir, 3)
        for (i in 1..5) q.enqueue(b("$i"))
        assertEquals(3, q.count)
        assertEquals(listOf("3", "4", "5"), texts(q.peek(10, 1000)))
        assertEquals(3, FileQueue(dir, 3).count)
    }

    @Test
    fun reopenWithSmallerCapTrims() {
        val dir = tempDir()
        val q = FileQueue(dir, 10)
        for (i in 1..5) q.enqueue(b("$i"))
        assertEquals(listOf("4", "5"), texts(FileQueue(dir, 2).peek(10, 1000)))
    }

    @Test
    fun peekRespectsItemsAndBytes() {
        val q = FileQueue(tempDir(), 100)
        repeat(3) { q.enqueue(ByteArray(20_000) { 0x61 }) }
        assertEquals(1, q.peek(100, 32_768).size)
        assertEquals(2, q.peek(100, 40_000).size)
        assertEquals(1, q.peek(100, 10).size)
        assertEquals(2, q.peek(2, 1_000_000).size)
        assertEquals(0, q.peek(0, 1_000_000).size)
    }

    @Test
    fun orderAcrossReopen() {
        val dir = tempDir()
        val q = FileQueue(dir, 100)
        q.enqueue(b("1")); q.enqueue(b("2"))
        val r = FileQueue(dir, 100)
        r.enqueue(b("3"))
        val items = r.peek(10, 1000)
        assertEquals(listOf("1", "2", "3"), texts(items))
        assertEquals(items.map { it.id }.sorted(), items.map { it.id })
    }

    @Test
    fun numbersContinueAfterHighest() {
        val q = FileQueue(tempDir(), 100)
        q.enqueue(b("1")); q.enqueue(b("2"))
        val last = q.peek(10, 100).maxOf { it.id }
        q.enqueue(b("3"))
        assertTrue(q.peek(10, 100).maxOf { it.id } > last)
    }

    @Test
    fun fileNamesAreTwentyDigits() {
        val dir = tempDir()
        FileQueue(dir, 100).enqueue(b("1"))
        val names = dir.list().orEmpty()
        assertEquals(1, names.size)
        assertEquals(20, names[0].length)
        assertTrue(names[0].all { it in '0'..'9' })
    }

    @Test
    fun missingOrEmptyItemIsDropped() {
        val dir = tempDir()
        val q = FileQueue(dir, 100)
        for (i in 1..3) q.enqueue(b("$i"))
        val ids = q.peek(10, 100).map { it.id }
        assertTrue(itemFile(dir, ids[0]).delete())
        itemFile(dir, ids[1]).writeBytes(ByteArray(0))
        assertEquals(listOf("3"), texts(q.peek(10, 100)))
        assertEquals(1, q.count)
        assertFalse(itemFile(dir, ids[1]).exists())
    }

    /** Makes the item's file unreadable: a directory stands where the file is expected. */
    private fun breakItem(q: FileQueue, id: Long) {
        val f = q.fileFor(id)
        assertTrue(f.delete())
        assertTrue(f.mkdir())
    }

    private fun queueOf(dir: File, items: List<String>): Pair<FileQueue, List<Long>> {
        val q = FileQueue(dir, 100)
        for (t in items) q.enqueue(b(t))
        return q to q.peek(100, 1 shl 20).map { it.id }
    }

    /** An item that exists but cannot be read is dropped once a later item reads. */
    @Test
    fun peekDropsUnreadableHeadWhenALaterItemReads() {
        val sink = CapturingLogSink()
        val oldSink = Log.sink
        Log.sink = sink
        try {
            val (q, ids) = queueOf(tempDir(), listOf("a", "b", "c"))
            breakItem(q, ids[0])
            assertEquals(listOf("b", "c"), texts(q.peek(10, 1 shl 20)))
            assertEquals(2, q.count)
            assertFalse(q.fileFor(ids[0]).exists())
            assertEquals(1, sink.warnings.count { it.contains("unreadable") })
        } finally {
            Log.sink = oldSink
        }
    }

    @Test
    fun peekDropsAnUnreadableItemBetweenReadableOnes() {
        val (q, ids) = queueOf(tempDir(), listOf("a", "b", "c"))
        breakItem(q, ids[1])
        assertEquals(listOf("a", "c"), texts(q.peek(10, 1 shl 20)))
        assertEquals(2, q.count)
    }

    /** While nothing after them reads (a device-wide failure, e.g. locked storage) nothing is dropped. */
    @Test
    fun peekKeepsUnreadableItemsWhenNothingAfterReads() {
        val dir = tempDir()
        val (q, ids) = queueOf(dir, listOf("a", "b"))
        for (id in ids) breakItem(q, id)
        val sink = CapturingLogSink()
        val oldSink = Log.sink
        Log.sink = sink
        try {
            assertTrue(q.peek(10, 1 shl 20).isEmpty())
        } finally {
            Log.sink = oldSink
        }
        assertEquals("one warning per peek, not one per item", 1, sink.warnings.size)
        assertEquals(1, sink.warnings.count { it.contains("2 item(s) cannot be read now") && it.contains("kept") })
        assertEquals(2, q.count)
        for (id in ids) assertTrue(q.fileFor(id).exists())
        assertEquals(2, FileQueue(dir, 100).count)

        // Readable again (the device was unlocked).
        for (id in ids) {
            assertTrue(q.fileFor(id).delete())
            q.fileFor(id).writeBytes(b("x"))
        }
        assertEquals(listOf("x", "x"), texts(q.peek(10, 1 shl 20)))
    }

    /** The readable item that triggers the drop may itself end the batch on `maxBytes`; the drop still happens. */
    @Test
    fun unreadableItemIsDroppedEvenWhenTheReadableOneEndsTheBatchOnBytes() {
        val (q, ids) = queueOf(tempDir(), listOf("a", "bb", "cc"))
        breakItem(q, ids[0])
        assertEquals(listOf("bb"), texts(q.peek(10, 3)))
        assertEquals(2, q.count)
        assertFalse(q.fileFor(ids[0]).exists())
    }

    /** A readable head with an unreadable tail: nothing reads after the tail, so it is kept. */
    @Test
    fun unreadableTailIsKept() {
        val (q, ids) = queueOf(tempDir(), listOf("a", "b"))
        breakItem(q, ids[1])
        assertEquals(listOf("a"), texts(q.peek(10, 1 shl 20)))
        assertEquals(2, q.count)
        assertTrue(q.fileFor(ids[1]).exists())
    }

    @Test
    fun peekOneSkipsAnUnreadableHead() {
        val (q, ids) = queueOf(tempDir(), listOf("a", "b"))
        breakItem(q, ids[0])
        assertEquals("b", String(q.peekOne(8)!!.data, Charsets.UTF_8))
        assertEquals(1, q.count)
        assertFalse(q.fileFor(ids[0]).exists())
    }

    /** Unreadable items that are still waiting count toward `maxItems` (dropped files are deleted: counted once). */
    @Test
    fun unreadableItemsCountTowardMaxItems() {
        val (q, ids) = queueOf(tempDir(), listOf("a", "b", "c"))
        breakItem(q, ids[0])
        breakItem(q, ids[1])
        assertTrue(q.peek(2, 1 shl 20).isEmpty())
        assertEquals(3, q.count)
        assertEquals(listOf("c"), texts(q.peek(3, 1 shl 20)))
        assertEquals(1, q.count)
    }

    @Test
    fun strayFilesIgnoredAndTmpCleaned() {
        val dir = tempDir()
        File(dir, "notes.txt").writeBytes(b("x"))
        val tmp = File(dir, "00000000000000000007.tmp")
        tmp.writeBytes(b("x"))
        val q = FileQueue(dir, 100)
        assertEquals(0, q.count)
        q.enqueue(b("a"))
        assertEquals(1L, q.peek(1, 10).first().id)
        assertFalse(tmp.exists())
    }

    @Test
    fun removeUnknownIdsIsHarmless() {
        val q = FileQueue(tempDir(), 10)
        q.enqueue(b("a"))
        q.remove(listOf(999L, 1000L))
        assertEquals(1, q.count)
        q.remove(emptyList())
        assertEquals(1, q.count)
    }

    @Test
    fun itemsSurviveNonAsciiDigitLocales() {
        val saved = java.util.Locale.getDefault()
        try {
            for (tag in listOf("fa", "ar", "bn", "my")) {
                java.util.Locale.setDefault(java.util.Locale(tag))
                val dir = tempDir()
                val q = FileQueue(dir, 100)
                for (i in 1..3) q.enqueue(b("$i"))
                assertTrue(dir.list().orEmpty().all { name -> name.all { it in '0'..'9' } })
                val r = FileQueue(dir, 100)
                assertEquals(listOf("1", "2", "3"), texts(r.peek(10, 100)))
                java.util.Locale.setDefault(java.util.Locale.ENGLISH)
                assertEquals(listOf("1", "2", "3"), texts(r.peek(10, 100)))
                assertEquals(3, r.count)
            }
        } finally {
            java.util.Locale.setDefault(saved)
        }
    }

    /** As on a device: a file the process may not read is kept. Skipped where permissions do not block reads. */
    @Test
    fun itemWithoutReadPermissionIsKept() {
        val dir = tempDir()
        val q = FileQueue(dir, 100)
        q.enqueue(b("1"))
        val id = q.peek(1, 100).first().id
        val file = itemFile(dir, id)
        file.setReadable(false, false)
        try {
            org.junit.Assume.assumeFalse("permissions do not block reads here", file.canRead())
            assertTrue(q.peek(10, 100).isEmpty())
            assertEquals(1, q.count)
            assertTrue(file.exists())
        } finally {
            file.setReadable(true, false)
        }
    }
}
