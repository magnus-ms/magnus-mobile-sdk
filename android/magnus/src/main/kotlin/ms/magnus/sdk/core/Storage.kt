package ms.magnus.sdk.core

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

internal interface KeyValueStore {
    fun data(key: String): ByteArray?

    /** `null` deletes the key. */
    fun set(data: ByteArray?, key: String)

    /**
     * `null` when there is no value; throws when the value exists but cannot be read. Stores that cannot tell
     * "missing" from "unreadable" read both as missing.
     */
    fun existingData(key: String): ByteArray? = data(key)
}

/** A JSON value that cannot be read (missing, corrupt) reads as `null`. */
internal fun KeyValueStore.getJson(key: String): JsonValue? {
    val bytes = data(key) ?: return null
    return JsonValue.parse(String(bytes, Charsets.UTF_8))
}

internal fun KeyValueStore.putJson(value: JsonValue?, key: String) {
    if (value == null) set(null, key) else set(value.toJson().toByteArray(Charsets.UTF_8), key)
}

/** Atomic file write: a temp file in the same directory, then `renameTo`. The old content survives a failure. */
internal object AtomicFile {
    /** Suffix of the temp file. A key's file name never contains a dot (it is `%2E`), so it cannot collide. */
    const val TEMP_SUFFIX = ".tmp"

    @Throws(IOException::class)
    fun write(file: File, data: ByteArray) {
        val tmp = File(file.parentFile, file.name + TEMP_SUFFIX)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(data)
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("cannot rename ${tmp.name}")
        } catch (e: IOException) {
            if (tmp.isFile) tmp.delete()
            throw e
        }
    }
}

/**
 * One file per key in a single flat directory. Keys such as `mutator/cache` are mapped to a safe file name: every
 * byte outside `[A-Za-z0-9_-]` becomes `%XX` (so `/` -> `%2F`, `.` -> `%2E`). The mapping is injective, so distinct
 * keys never collide and no key can leave the directory. Writes are atomic; an unreadable file reads as missing.
 * Not thread-safe: an instance stays on one thread. The SDK's store lives on the core thread; the storage gate's
 * probe makes its own short-lived instances on the main thread before the core is built.
 */
internal class FileStore(private val directory: File) : KeyValueStore {
    private var prepared = false

    override fun data(key: String): ByteArray? {
        val file = fileFor(key) ?: return null
        return try {
            file.readBytes()
        } catch (e: Exception) {
            null
        }
    }

    /** A file that exists but cannot be read (permissions, I/O error, a directory in its place) throws. */
    @Throws(IOException::class)
    override fun existingData(key: String): ByteArray? {
        val file = fileFor(key) ?: return null
        return try {
            file.readBytes()
        } catch (e: Exception) {
            if (file.exists()) throw IOException("cannot read $key: $e", e)
            null
        }
    }

    override fun set(data: ByteArray?, key: String) {
        val file = fileFor(key)
        if (file == null) {
            Log.warn("store: empty key ignored")
            return
        }
        if (!prepareDirectory()) return
        try {
            if (data != null) {
                AtomicFile.write(file, data)
            } else if (file.exists() && !file.delete()) {
                Log.warn("store: cannot delete $key")
            }
        } catch (e: Exception) {
            Log.warn("store: cannot write $key: $e")
        }
    }

    /**
     * Whether a file written now can be read back. The probe goes through the same write path as every file
     * of the SDK. A failure is only a debug message: it is expected before the user's first unlock.
     */
    fun canReadAndWrite(): Boolean {
        val file = fileFor(PROBE_KEY)
        if (file == null || !prepareDirectory()) return false
        val token = UUID.randomUUID().toString().toByteArray(Charsets.UTF_8)
        try {
            AtomicFile.write(file, token)
        } catch (e: Exception) {
            Log.debug("store: probe write failed: $e")
            return false
        }
        return data(PROBE_KEY)?.contentEquals(token) == true
    }

    internal fun fileFor(key: String): File? {
        if (key.isEmpty()) return null
        val name = StringBuilder()
        for (b in key.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val safe = c in 0x30..0x39 || c in 0x41..0x5A || c in 0x61..0x7A || c == 0x5F || c == 0x2D
            if (safe) name.append(c.toChar()) else name.append('%').append(HEX[c shr 4]).append(HEX[c and 0xF])
        }
        return File(directory, name.toString())
    }

    /** Creates the directory. Runs before the first write; call it before putting other files under it. */
    fun prepareDirectory(): Boolean {
        if (prepared && directory.isDirectory) return true
        return try {
            if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
                Log.warn("store: cannot create directory")
                false
            } else {
                prepared = true
                true
            }
        } catch (e: Exception) {
            Log.warn("store: cannot create directory: $e")
            false
        }
    }

    companion object {
        /** Key of the file [canReadAndWrite] writes. */
        const val PROBE_KEY = "store/probe"

        private const val HEX = "0123456789ABCDEF"

        /** `<base>/magnus`. In production `base` is `Context.getNoBackupFilesDir()`: excluded from backups. */
        fun directoryIn(base: File): File = File(base, "magnus")

        fun defaultDirectory(context: Context): File = directoryIn(context.noBackupFilesDir)
    }
}
