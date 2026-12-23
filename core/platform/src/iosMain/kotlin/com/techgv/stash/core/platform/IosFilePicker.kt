package com.techgv.stash.core.platform

import com.techgv.stash.core.model.PickedFile
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTType
import platform.darwin.NSObject
import platform.posix.FILE
import platform.posix.fclose
import platform.posix.ferror
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite
import kotlin.coroutines.resume

/**
 * `UIDocumentPickerViewController` over whatever is on top. Picking a file copies it into the app's temporary directory
 * (the picker downloads an iCloud file first), so it can be read again without the picker's access; iOS clears that
 * directory itself.
 */
@OptIn(ExperimentalForeignApi::class)
class IosFilePicker : FilePicker {
    // UIKit holds a picker's delegate weakly.
    private var delegate: PickerDelegate? = null

    override suspend fun open(mimeTypes: List<String>): PickedFile? {
        val types = mimeTypes.mapNotNull { UTType.typeWithMIMEType(it) }
        val url = pick { UIDocumentPickerViewController(forOpeningContentTypes = types, asCopy = true) } ?: return null
        return LocalFile(checkNotNull(url.path), url.lastPathComponent)
    }

    override suspend fun save(name: String, mimeType: String, write: suspend (sink: suspend (ByteArray) -> Unit) -> Unit): Boolean {
        val path = NSTemporaryDirectory() + name
        var saved = false
        try {
            val file = withContext(Dispatchers.IO) { fopen(path, "wb") } ?: error("no temporary file")
            try {
                write { bytes -> withContext(Dispatchers.IO) { file.write(bytes) } }
            } finally {
                // fclose writes the last buffered bytes, so its failure is a failed write.
                check(withContext(NonCancellable + Dispatchers.IO) { fclose(file) } == 0) { "could not finish the temporary file" }
            }
            // Not a copy: the picker moves the file to where the user chose.
            saved = pick { UIDocumentPickerViewController(forExportingURLs = listOf(NSURL.fileURLWithPath(path)), asCopy = false) } != null
            return saved
        } finally {
            if (!saved) NSFileManager.defaultManager.removeItemAtPath(path, null)
        }
    }

    /** The URL the user picked, or null when they cancelled or swiped the picker away. */
    private suspend fun pick(picker: () -> UIDocumentPickerViewController): NSURL? = withContext(Dispatchers.Main) {
        val presenter = checkNotNull(topViewController()) { "nothing on screen to present from" }
        suspendCancellableCoroutine { continuation ->
            val controller = picker()
            delegate = PickerDelegate { url ->
                delegate = null
                if (continuation.isActive) continuation.resume(url)
            }
            controller.delegate = delegate
            presenter.presentViewController(controller, animated = true, completion = null)
        }
    }

    private class PickerDelegate(private val onAnswer: (NSURL?) -> Unit) : NSObject(), UIDocumentPickerDelegateProtocol {
        override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) =
            onAnswer(didPickDocumentsAtURLs.firstOrNull() as? NSURL)

        override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) = onAnswer(null)
    }

    private class LocalFile(private val path: String, override val name: String?) : PickedFile {
        override suspend fun read(onBytes: suspend (ByteArray) -> Unit) {
            val file = withContext(Dispatchers.IO) { fopen(path, "rb") } ?: error("the file is gone")
            try {
                val buffer = ByteArray(READ_BYTES)
                while (true) {
                    val count = withContext(Dispatchers.IO) { file.read(buffer) }
                    if (count == 0) return
                    onBytes(buffer.copyOf(count))
                }
            } finally {
                fclose(file)
            }
        }
    }

    private companion object {
        const val READ_BYTES = 64 * 1024

        /** How many bytes were read into [buffer]; 0 at the end. */
        fun CPointer<FILE>.read(buffer: ByteArray): Int {
            val count = buffer.usePinned { fread(it.addressOf(0), 1.convert(), buffer.size.convert(), this) }.toInt()
            check(count > 0 || ferror(this) == 0) { "could not read the file" }
            return count
        }

        fun CPointer<FILE>.write(bytes: ByteArray) {
            if (bytes.isEmpty()) return
            val count = bytes.usePinned { fwrite(it.addressOf(0), 1.convert(), bytes.size.convert(), this) }.toInt()
            check(count == bytes.size) { "could not write the temporary file" }
        }
    }
}
