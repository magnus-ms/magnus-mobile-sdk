package ms.magnus.sdk.core

import java.io.File

internal class QueuedItem(val id: Long, val data: ByteArray)

/**
 * Durable FIFO on disk: one file per item, named by a 20-digit zero-padded sequence number. Items stay until
 * [remove] (called after the server confirmed), so a process killed mid-request re-sends them on the next launch
 * (at-least-once). The directory is listed once on open; the sorted id list is then kept in memory. New numbers
 * continue after the highest existing one. Items are written atomically. Not thread-safe: used from the core
 * thread only.
 */
internal class FileQueue(private val directory: File, cap: Int) {
    private val cap = maxOf(1, cap)
    private var ids = ArrayList<Long>()
    private var nextId = 1L

    init {
        try {
            directory.mkdirs()
        } catch (e: Exception) {
            Log.warn("queue: cannot create directory: $e")
        }
        val found = ArrayList<Long>()
        for (name in directory.list().orEmpty()) {
            val id = parse(name)
            if (id != null) found.add(id)
            else if (name.endsWith(AtomicFile.TEMP_SUFFIX)) File(directory, name).delete()
        }
        found.sort()
        ids = found
        nextId = (ids.lastOrNull() ?: 0L) + 1
        trim()
    }

    val count: Int get() = ids.size

    /** `false` when the item could not be written (it is then not in the queue). */
    fun enqueue(data: ByteArray): Boolean {
        val id = nextId
        try {
            AtomicFile.write(fileFor(id), data)
        } catch (e: Exception) {
            Log.warn("queue: cannot write item: $e")
            return false
        }
        nextId += 1
        ids.add(id)
        trim()
        return true
    }

    /**
     * Oldest first. Stops at [maxItems] or when the next item would push the total over [maxBytes]; the first item
     * is always returned.
     *
     * A missing or empty file holds nothing to send and is dropped (the batch goes on); content that
     * cannot be decoded is the caller's to drop. A file that exists but cannot be read is kept only while no later
     * item reads: once a later item reads, the unreadable items before it are dropped, so one bad file does not block
     * the items after it. Unreadable items that are still waiting count toward [maxItems] (dropped files are
     * deleted, so their extra reads happen once). When nothing after them reads (a device-wide failure), nothing is dropped: an empty result with
     * `count > 0` means the oldest item cannot be read now, and the caller should try again later. [maxItems] or
     * more consecutive unreadable items at the head still make the queue wait.
     */
    fun peek(maxItems: Int, maxBytes: Int): List<QueuedItem> {
        val result = ArrayList<QueuedItem>()
        var bytes = 0
        val dropped = ArrayList<Long>()
        val unreadable = ArrayList<Long>()
        var firstError: Exception? = null
        var goneCount = 0
        for (id in ids) {
            if (result.size + unreadable.size >= maxItems) break
            val file = fileFor(id)
            val d: ByteArray
            try {
                d = file.readBytes()
            } catch (e: Exception) {
                if (file.exists()) {
                    Log.debug("queue: item $id cannot be read now ($e)")
                    if (unreadable.isEmpty()) firstError = e
                    unreadable.add(id)
                } else {
                    dropped.add(id)
                    goneCount++
                }
                continue
            }
            if (d.isEmpty()) {
                dropped.add(id)
                goneCount++
                continue
            }
            if (unreadable.isNotEmpty()) {
                Log.warn("queue: dropping ${unreadable.size} unreadable item(s)")
                dropped.addAll(unreadable)
                unreadable.clear()
            }
            if (result.isNotEmpty() && bytes + d.size > maxBytes) break
            bytes += d.size
            result.add(QueuedItem(id, d))
        }
        if (unreadable.isNotEmpty()) {
            Log.warn("queue: ${unreadable.size} item(s) cannot be read now ($firstError), kept")
        }
        if (goneCount > 0) Log.warn("queue: dropping $goneCount missing or empty item(s)")
        remove(dropped)
        return result
    }

    /**
     * The oldest readable item, looking past up to `lookAhead - 1` unreadable ones (which are then dropped, see
     * [peek]). With `maxBytes` 0 a batch holds exactly one item: the first readable one is always taken and the next
     * readable one ends the batch. `null` when nothing can be read now.
     */
    fun peekOne(lookAhead: Int): QueuedItem? = peek(lookAhead, 0).firstOrNull()

    fun remove(removeIds: List<Long>) {
        if (removeIds.isEmpty()) return
        val set = removeIds.toHashSet()
        for (id in ids) if (id in set) fileFor(id).delete()
        ids.removeAll { it in set }
    }

    private fun trim() {
        if (ids.size <= cap) return
        remove(ids.take(ids.size - cap))
    }

    fun fileFor(id: Long): File = File(directory, String.format(java.util.Locale.ROOT, "%020d", id))

    private fun parse(name: String): Long? {
        if (name.length != 20 || !name.all { it in '0'..'9' }) return null
        return name.toLongOrNull()
    }
}
