package com.techgv.stash.core.platform

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import com.techgv.stash.core.model.PickedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException

/** The Storage Access Framework's dialogs over [ForegroundActivity], and `ContentResolver` streams for the bytes. */
class SafFilePicker(context: Context) : FilePicker {
    private val resolver: ContentResolver = context.contentResolver

    override suspend fun open(mimeTypes: List<String>): PickedFile? {
        // Providers that do not know a file's type (older Android has none for .json) report it as octet-stream.
        val types = (mimeTypes + "application/octet-stream").toTypedArray()
        val uri = showActivityDialog(KEY, ActivityResultContracts.OpenDocument(), types) ?: return null
        return UriFile(resolver, uri, withContext(Dispatchers.IO) { displayName(uri) })
    }

    override suspend fun save(name: String, mimeType: String, write: suspend (sink: suspend (ByteArray) -> Unit) -> Unit): Boolean {
        val uri = showActivityDialog(KEY, ActivityResultContracts.CreateDocument(mimeType), name) ?: return false
        withContext(NonCancellable + Dispatchers.IO) {
            // "wt": the user may have picked an existing, longer file. If this fails, that file is still whole: keep it.
            val stream = resolver.openOutputStream(uri, "wt") ?: throw FileNotFoundException("the provider gave no stream")
            try {
                stream.use { write { bytes -> withContext(Dispatchers.IO) { it.write(bytes) } } }
            } catch (e: Exception) {
                try {
                    DocumentsContract.deleteDocument(resolver, uri)
                } catch (cannotDelete: Exception) {
                    e.addSuppressed(cannotDelete)
                }
                throw e
            }
        }
        return true
    }

    private fun displayName(uri: Uri): String? = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: RuntimeException) {
        null
    }

    /** Valid while the app's task lives: the grant the dialog gave is not persisted. */
    private class UriFile(private val resolver: ContentResolver, private val uri: Uri, override val name: String?) : PickedFile {
        override suspend fun read(onBytes: suspend (ByteArray) -> Unit) {
            val stream = withContext(Dispatchers.IO) { resolver.openInputStream(uri) } ?: throw FileNotFoundException("the provider gave no stream")
            stream.use {
                val buffer = ByteArray(READ_BYTES)
                while (true) {
                    val count = withContext(Dispatchers.IO) { it.read(buffer) }
                    if (count < 0) return
                    onBytes(buffer.copyOf(count))
                }
            }
        }
    }

    private companion object {
        const val KEY = "stash.filePicker"
        const val READ_BYTES = 64 * 1024
    }
}
