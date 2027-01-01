package com.techgv.stash.core.platform

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.techgv.stash.core.model.PickedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The Storage Access Framework's dialogs over [ForegroundActivity], and `ContentResolver` streams for the bytes. */
class SafFilePicker(context: Context) : FilePicker {
    private val resolver: ContentResolver = context.contentResolver

    override suspend fun open(mimeTypes: List<String>): PickedFile? {
        // Providers that do not know a file's type (older Android has none for .json) report it as octet-stream.
        val types = (mimeTypes + "application/octet-stream").toTypedArray()
        val uri = pick(ActivityResultContracts.OpenDocument(), types) ?: return null
        return UriFile(resolver, uri, withContext(Dispatchers.IO) { displayName(uri) })
    }

    override suspend fun save(name: String, mimeType: String, write: suspend (sink: suspend (ByteArray) -> Unit) -> Unit): Boolean {
        val uri = pick(ActivityResultContracts.CreateDocument(mimeType), name) ?: return false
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

    private sealed interface Answer<out O> {
        class Picked<O>(val value: O?) : Answer<O>

        /** A rotation destroyed the activity; the next one gets the dialog's result. */
        data object Recreated : Answer<Nothing>
    }

    /**
     * Shows [contract]'s dialog and returns its result, null when the user cancels. The dialog is another activity on top,
     * so a rotation recreates ours underneath: the registry then keeps the result under [KEY] until it is asked again.
     */
    private suspend fun <I, O> pick(contract: ActivityResultContract<I, O>, input: I): O? = withContext(Dispatchers.Main) {
        var activity = checkNotNull(ForegroundActivity.current) { "no activity on screen" }
        // Drops the result of an earlier dialog that came back after its caller was gone.
        activity.activityResultRegistry.register(KEY, contract) {}.unregister()
        var answer = await(activity, contract) {
            it.launch(input)
            ForegroundActivity.startedOtherApp()
        }
        while (answer is Answer.Recreated) {
            activity = ForegroundActivity.next(activity)
            answer = await(activity, contract) {}
        }
        (answer as Answer.Picked).value
    }

    private suspend fun <I, O> await(
        activity: ComponentActivity,
        contract: ActivityResultContract<I, O>,
        start: (ActivityResultLauncher<I>) -> Unit,
    ): Answer<O> = suspendCancellableCoroutine { continuation ->
        var launcher: ActivityResultLauncher<I>? = null
        lateinit var onDestroy: LifecycleEventObserver
        fun stop() {
            activity.lifecycle.removeObserver(onDestroy)
            launcher?.unregister()
        }
        fun answer(answer: Answer<O>) {
            stop()
            if (continuation.isActive) continuation.resume(answer)
        }
        onDestroy = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) answer(if (activity.isChangingConfigurations) Answer.Recreated else Answer.Picked(null))
        }
        activity.lifecycle.addObserver(onDestroy)
        // Calls back at once when a recreated activity already holds the result.
        launcher = activity.activityResultRegistry.register(KEY, contract) { answer(Answer.Picked(it)) }
        if (continuation.isCompleted) return@suspendCancellableCoroutine launcher.unregister()
        continuation.invokeOnCancellation { activity.runOnUiThread(::stop) }
        try {
            start(launcher)
        } catch (e: RuntimeException) {
            // No app on this device shows the dialog.
            stop()
            continuation.resumeWithException(e)
        }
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
