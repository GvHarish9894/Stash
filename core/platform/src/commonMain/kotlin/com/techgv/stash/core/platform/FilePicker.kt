package com.techgv.stash.core.platform

import com.techgv.stash.core.model.PickedFile

/**
 * The system's file dialogs: the Storage Access Framework on Android, `UIDocumentPickerViewController` on iOS. No
 * storage permission is involved: the app sees only the file the user picks. Safe to call from any thread, one dialog
 * at a time. Both functions throw when the dialog cannot be shown. A dialog that goes away without an answer counts as
 * cancelled.
 */
interface FilePicker {
    /** Lets the user pick a file of one of [mimeTypes] (`application/json`, `text/csv`, …). Null when they cancel. */
    suspend fun open(mimeTypes: List<String>): PickedFile?

    /**
     * Lets the user choose where to save a new file, suggesting [name], and fills it with what [write] sends to its
     * sink. Returns false when they cancel, and throws when the file could not be written; a partly written file is
     * deleted (on Android, if the storage provider can delete it).
     *
     * [write] runs after the choice on Android and before it on iOS, where the dialog hands over a finished file. Once
     * the user has chosen, the file is finished even if the caller is cancelled.
     */
    suspend fun save(name: String, mimeType: String, write: suspend (sink: suspend (ByteArray) -> Unit) -> Unit): Boolean
}
