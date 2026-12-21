package ms.magnus.sdk

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import ms.magnus.sdk.core.ActivityCounter
import ms.magnus.sdk.core.AndroidLifecycle
import ms.magnus.sdk.core.Log

/**
 * Not for app code. A `ContentProvider` must be a public class for the framework to instantiate it. Its fully
 * qualified name, `ms.magnus.sdk.MagnusLifecycleProvider`, is public API only in that apps name it in
 * `tools:node="remove"`; do not call it.
 *
 * Its only job: `onCreate` runs when the process starts, before any Activity, and installs the process-wide
 * [ActivityCounter]. It touches no disk or network and collects nothing. An app that removes it with
 * `tools:node="remove"` gets the approximate fallback in [AndroidLifecycle].
 */
public class MagnusLifecycleProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        try {
            ActivityCounter.install(context?.applicationContext as? Application)
        } catch (e: Exception) {
            Log.warn("lifecycle provider failed: $e")
        }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
